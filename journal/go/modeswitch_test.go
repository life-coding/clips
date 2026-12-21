// 저장 위치 모드(performance ↔ durable)의 경계 상황: 모드를 바꿔 재시작, performance의 tmpfs 소실(전원 장애),
// 세그먼트를 넘기는 순간의 reader (C8 할 일 2·3, 측정 중 찾은 경쟁).
// 기준: spec/journal/segment-format.md §2.1(head는 primary에만, consumers는 primary + spill 사본), §8(head까지만 읽는다),
// §8.1(세대 파일), §9.1·§9.2(소비자 위치 사본, 지속 위치를 잃은 스트림 — C9), docs/poc/journal-mode-compare.md §4·§5.
//
// 고정하는 것:
//   - 설정만 바꿔 재시작해도(Without 테스트) 소비자는 사본(§9.1)에서 마지막 위치로 이어 가고, head를 잃었으므로 새
//     세대로 연다(§9.2). 잃는 것은 performance→durable에서 primary(tmpfs)에만 있던 꼬리뿐이다.
//   - 리포트가 적은 파일 이전 절차(migrateForTest)를 따르면 레코드·소비자 위치·세대를 하나도 잃지 않는다.
//   - tmpfs가 비면 꼬리·head를 잃지만 소비자는 마지막 위치부터 이어 읽고 중복이 없다(PowerLoss 테스트, C9 완료 기준).
//   - reader는 head가 공개하지 않은, 만드는 중인 세그먼트를 열지 않는다(ReaderWaits 테스트).
package journal

import (
	"context"
	"errors"
	"io"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/life-coding/clips/journal/go/format"
)

const (
	switchRecords  = 12000 // 세그먼트 5개 남짓. 일부는 spill되고 일부는 primary에 남는다
	switchConsumed = 5000  // 전환 전 store 소비자가 commit한 위치
)

// switchEnv는 전환 전(before)·후(after) 설정 한 쌍이다.
type switchEnv struct {
	env           *testEnv
	before, after Config
}

// newPerfToDurable: performance(primary=tmpfs 흉내, spill=디스크) → durable(root=옛 spill 자리).
// durable의 root를 옛 spill 자리로 잡는 것이 가장 자연스러운 설정이다 — 디스크에 이미 있는 세그먼트를 그대로 쓴다.
func newPerfToDurable(t *testing.T) switchEnv {
	env := newTestEnv(t)
	env.cfg.PrimaryMaxBytes = testSegmentBytes * 3 // spill을 일으켜 두 위치에 세그먼트가 걸치게 한다
	env.cfg.SpillMaxBytes = testSegmentBytes * 50
	after := env.cfg
	after.Mode, after.Root, after.SpillRoot = ModeDurable, env.spill, ""
	after.PrimaryMaxBytes = testSegmentBytes * 50
	return switchEnv{env: env, before: env.cfg, after: after}
}

// newDurableToPerf: durable(root=디스크) → performance(primary=새 tmpfs, spill=옛 durable root).
func newDurableToPerf(t *testing.T) switchEnv {
	env := newTestEnv(t)
	before := env.cfg
	before.Mode, before.SpillRoot = ModeDurable, ""
	before.PrimaryMaxBytes = testSegmentBytes * 50
	after := env.cfg
	after.Root, after.SpillRoot = env.root+"-tmpfs", env.root
	after.PrimaryMaxBytes = testSegmentBytes * 50
	after.SpillMaxBytes = testSegmentBytes * 50
	return switchEnv{env: env, before: before, after: after}
}

// fill은 before 설정으로 레코드를 쓰고, 보관(spill)을 한 번 돌리고, store 소비자를 switchConsumed까지 commit한 뒤
// 정상 종료한다. 돌려주는 값은 세대다.
func (s switchEnv) fill(t *testing.T) format.Generation {
	t.Helper()
	w, err := OpenWriter(s.before)
	if err != nil {
		t.Fatalf("전환 전 OpenWriter: %v", err)
	}
	writeRecords(t, w, switchRecords)
	if _, rerr := w.RunRetention(); rerr != nil {
		t.Fatalf("RunRetention: %v", rerr)
	}
	r, err := OpenReader(s.before, ReaderConfig{Consumer: format.ConsumerStore, Start: StartEarliest})
	if err != nil {
		t.Fatalf("전환 전 OpenReader: %v", err)
	}
	readRecords(t, r, switchConsumed)
	if err := r.Commit(); err != nil {
		t.Fatalf("reader Commit: %v", err)
	}
	if err := r.Close(); err != nil {
		t.Fatalf("reader Close: %v", err)
	}
	gen := w.generation
	if err := w.Close(); err != nil {
		t.Fatalf("writer Close: %v", err)
	}
	return gen
}

// reopened는 after 설정으로 연 결과다.
type reopened struct {
	next          uint64
	generation    format.Generation
	consumerStart uint64
	earliest      uint64
}

func (s switchEnv) reopen(t *testing.T) reopened {
	t.Helper()
	w, err := OpenWriter(s.after)
	if err != nil {
		t.Fatalf("전환 뒤 OpenWriter: %v", err)
	}
	t.Cleanup(func() {
		if cerr := w.Close(); cerr != nil {
			t.Errorf("전환 뒤 writer Close: %v", cerr)
		}
	})
	r, err := OpenReader(s.after, ReaderConfig{Consumer: format.ConsumerStore, Start: StartEarliest})
	if err != nil {
		t.Fatalf("전환 뒤 OpenReader: %v", err)
	}
	t.Cleanup(func() {
		if cerr := r.Close(); cerr != nil {
			t.Errorf("전환 뒤 reader Close: %v", cerr)
		}
	})
	earliest, err := r.earliestOffset()
	if err != nil {
		t.Fatalf("earliestOffset: %v", err)
	}
	return reopened{next: w.NextOffset(), generation: w.generation, consumerStart: r.NextReadOffset(), earliest: earliest}
}

// TestModeSwitchWithoutMigration은 설정만 바꿔 재시작했을 때 생기는 일을 고정한다(C9 뒤: §9.1 사본·§9.2 새 세대).
func TestModeSwitchWithoutMigration(t *testing.T) {
	t.Run("performance→durable: primary의 꼬리만 잃고 소비자는 이어 간다, 새 세대", func(t *testing.T) {
		s := newPerfToDurable(t)
		gen := s.fill(t)
		primary, spill := s.env.segmentFiles(t)
		if primary == 0 || spill == 0 {
			t.Fatalf("두 위치에 걸쳐야 시험이 된다: primary=%d spill=%d", primary, spill)
		}
		got := s.reopen(t)
		if got.next >= switchRecords {
			t.Fatalf("next=%d. primary(tmpfs)의 꼬리가 보이면 writer가 전환을 처리하게 된 것이다 — 리포트 §5를 고친다", got.next)
		}
		// head를 잃었으므로(durable root = 옛 spill에는 head가 없다) 새 세대다 — 잃은 offset을 다시 써도 키가 겹치지 않는다.
		if got.generation == gen {
			t.Errorf("세대가 그대로다. head를 잃은 스트림은 새 세대로 열어야 한다(segment-format.md §9.2)")
		}
		// durable root의 consumers/는 옛 spill의 사본 자리다(§9.1). 그래서 처음부터가 아니라 커밋한 위치에서 이어 간다.
		if got.consumerStart != switchConsumed {
			t.Errorf("소비자 시작=%d, want %d(사본에서 이어 간다)", got.consumerStart, switchConsumed)
		}
		t.Logf("잃은 꼬리 %d건(offset %d~%d), 소비자는 %d부터 이어 간다", switchRecords-got.next, got.next, switchRecords-1, got.consumerStart)
	})

	t.Run("durable→performance: 레코드·소비자 위치가 남는다, 새 세대", func(t *testing.T) {
		s := newDurableToPerf(t)
		gen := s.fill(t)
		got := s.reopen(t)
		if got.next != switchRecords {
			t.Fatalf("next=%d. 레코드는 옛 디스크 자리(spill)에서 찾아야 한다", got.next)
		}
		if got.generation == gen {
			t.Errorf("세대가 그대로다. 새 primary에 head가 없으면 새 세대로 연다(segment-format.md §9.2)")
		}
		// 옛 durable root의 consumers/가 새 spill의 사본 자리다. writer가 되살린다(§9.2 3번).
		if got.consumerStart != switchConsumed {
			t.Errorf("소비자 시작=%d, want %d", got.consumerStart, switchConsumed)
		}
	})
}

// TestModeSwitchWithMigration은 리포트 §5의 이전 절차를 따르면 잃는 것이 없음을 본다.
func TestModeSwitchWithMigration(t *testing.T) {
	cases := []struct {
		name string
		make func(*testing.T) switchEnv
	}{
		{"performance→durable", newPerfToDurable},
		{"durable→performance", newDurableToPerf},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			s := tc.make(t)
			gen := s.fill(t)
			migrateForTest(t, s.before, s.after)
			got := s.reopen(t)
			if got.next != switchRecords {
				t.Errorf("next=%d, want %d", got.next, switchRecords)
			}
			if got.generation != gen {
				t.Error("세대가 바뀌었다 — 소비자 멱등 키가 달라져 재전송이 중복이 된다")
			}
			if got.consumerStart != switchConsumed {
				t.Errorf("소비자 시작=%d, want %d", got.consumerStart, switchConsumed)
			}
			if got.earliest != 0 {
				t.Errorf("earliest=%d, want 0 — 세그먼트를 잃었다", got.earliest)
			}
		})
	}
}

// migrateForTest는 리포트 §5의 절차를 그대로 한다(ingest를 멈춘 뒤 운영자가 하는 일).
//
//	performance→durable: <primary>/<stream>/ 의 segments/* 를 <spill>/<stream>/segments/ 로,
//	                     head·consumers/·generation 을 <spill>/<stream>/ 로 옮긴다. durable root = 옛 spill_root.
//	durable→performance: <root>/<stream>/ 의 head·consumers/ 를 새 primary <tmpfs>/<stream>/ 로 옮긴다.
//	                     spill_root = 옛 durable root. 세그먼트는 그대로 둔다(spill 자리에서 읽힌다).
func migrateForTest(t *testing.T, before, after Config) {
	t.Helper()
	from := newLayout(before)
	to := newLayout(after)
	if before.Mode == ModePerformance {
		moveDirEntries(t, from.segmentsDir(locationPrimary), to.segmentsDir(locationPrimary))
		moveFile(t, from.headPath(), to.headPath())
		moveDirEntries(t, from.consumersDir(), to.consumersDir())
		// 세대 파일은 performance에서 두 자리에 있다. 디스크 쪽(spill)이 이미 durable root 안에 있으므로 옮길 것이 없다.
		return
	}
	moveFile(t, from.headPath(), to.headPath())
	moveDirEntries(t, from.consumersDir(), to.consumersDir())
}

func moveDirEntries(t *testing.T, src, dst string) {
	t.Helper()
	entries, err := os.ReadDir(src)
	if err != nil {
		t.Fatalf("ReadDir(%s): %v", src, err)
	}
	if err := os.MkdirAll(dst, 0o750); err != nil {
		t.Fatalf("MkdirAll(%s): %v", dst, err)
	}
	for _, e := range entries {
		moveFile(t, filepath.Join(src, e.Name()), filepath.Join(dst, e.Name()))
	}
}

// moveFile은 복사 뒤 지운다. tmpfs → 디스크는 파일시스템이 달라 rename이 안 된다(운영에서도 mv가 복사한다).
func moveFile(t *testing.T, src, dst string) {
	t.Helper()
	if err := os.MkdirAll(filepath.Dir(dst), 0o750); err != nil {
		t.Fatalf("MkdirAll: %v", err)
	}
	in, err := os.Open(src) //nolint:gosec // 테스트 임시 디렉터리 안의 경로다
	if err != nil {
		t.Fatalf("Open(%s): %v", src, err)
	}
	out, err := os.Create(dst) //nolint:gosec // 같음
	if err != nil {
		_ = in.Close()
		t.Fatalf("Create(%s): %v", dst, err)
	}
	_, cerr := io.Copy(out, in)
	if err := errors.Join(cerr, out.Close(), in.Close()); err != nil {
		t.Fatalf("복사 %s → %s: %v", src, dst, err)
	}
	if err := os.Remove(src); err != nil {
		t.Fatalf("Remove(%s): %v", src, err)
	}
}

// TestReaderWaitsForSegmentBeingCreated는 writer가 세그먼트를 넘기는 중(새 파일은 있지만 헤더를 아직 안 썼다)에
// reader가 그 파일을 열어 손상으로 멈추지 않는지 본다. C8 측정에서 tmpfs·1만 eps일 때 store 소비자가
// "헤더 읽기 실패: unexpected EOF"로 멈춘 경쟁을 결정적으로 재현한다: 다 읽은 sealed 세그먼트 뒤에
// 길이 0인 다음 세그먼트 파일(생성 직후·사전 할당 전 상태)과 0으로 채운 파일(사전 할당 뒤·헤더 전 상태)을 둔다.
func TestReaderWaitsForSegmentBeingCreated(t *testing.T) {
	for _, tc := range []struct {
		name string
		size int64
	}{{"생성 직후(길이 0)", 0}, {"사전 할당 뒤 헤더 전(0으로 채움)", testSegmentBytes}} {
		t.Run(tc.name, func(t *testing.T) {
			env := newTestEnv(t)
			w := env.openWriter(t)
			const n = 100
			writeRecords(t, w, n)
			// 세그먼트를 닫고 writer를 닫는다. Rotate가 만든 다음 세그먼트(base n)를 "만드는 중" 상태로 되돌린다.
			if err := w.Rotate(); err != nil {
				t.Fatalf("Rotate: %v", err)
			}
			if err := w.Close(); err != nil {
				t.Fatalf("Close: %v", err)
			}
			next := newLayout(env.cfg).segmentPath(locationPrimary, n)
			if err := os.Truncate(next, 0); err != nil {
				t.Fatalf("Truncate: %v", err)
			}
			if err := os.Truncate(next, tc.size); err != nil {
				t.Fatalf("Truncate: %v", err)
			}

			r := env.openReader(t, format.ConsumerStore, StartEarliest)
			readRecords(t, r, n)
			ctx, cancel := context.WithTimeout(context.Background(), 200*time.Millisecond)
			defer cancel()
			ok, err := r.Next(ctx)
			if ok || !errors.Is(err, context.DeadlineExceeded) {
				t.Fatalf("Next = (%v, %v). head가 공개하지 않은 세그먼트는 열지 말고 기다려야 한다", ok, err)
			}
		})
	}
}

// TestPerformancePowerLossResumesFromCopy는 performance 모드에서 전원·OS 장애로 tmpfs(primary)가 비었을 때를 흉내 낸다
// (C9 완료 기준: "tmpfs를 지운 뒤 재기동 → 마지막 위치부터 이어 읽고 중복 0"). 남는 것은 spill된 세그먼트·세대·소비자 위치
// 사본(segment-format.md §9.1)이다. 그래서:
//   - 꼬리(spill 전 레코드)는 잃는다 — ST-K3이 허용한 "메모리에 있던 분량"이다
//   - writer보다 먼저 뜬 reader는 시작 위치를 정하지 않는다(ErrNotReady, §9.2)
//   - writer는 새 세대로 열고 사본을 되살린다 → store는 커밋한 5000부터 이어 읽고, 이미 저장한 (세대, offset)을 다시 받지 않는다
//   - 잃은 꼬리의 offset은 새 레코드에 다시 붙지만 세대가 달라 멱등 키가 겹치지 않는다
func TestPerformancePowerLossResumesFromCopy(t *testing.T) {
	s := newPerfToDurable(t)
	oldGen := s.fill(t)
	if err := os.RemoveAll(s.before.Root); err != nil {
		t.Fatalf("primary 지우기: %v", err)
	}
	cfg := s.before
	cfg.PrimaryMaxBytes = testSegmentBytes * 50 // 다시 연 뒤 곧바로 spill이 돌지 않게

	// 재부팅 뒤 소비자가 writer보다 먼저 뜬 경우: 시작 위치를 정하면 사본을 덮는다.
	if _, err := OpenReader(cfg, ReaderConfig{Consumer: format.ConsumerStore}); !errors.Is(err, ErrNotReady) {
		t.Fatalf("writer 복구 전 OpenReader = %v, want ErrNotReady", err)
	}

	w, err := OpenWriter(cfg)
	if err != nil {
		t.Fatalf("다시 연 OpenWriter: %v", err)
	}
	t.Cleanup(func() {
		if cerr := w.Close(); cerr != nil {
			t.Errorf("writer Close: %v", cerr)
		}
	})
	newGen := w.Generation()
	if newGen == oldGen {
		t.Fatal("세대가 그대로다. head를 잃은 스트림은 새 세대로 열어야 한다(segment-format.md §9.2)")
	}
	recovered := w.NextOffset()
	if recovered >= switchRecords {
		t.Fatalf("next=%d. 꼬리를 잃지 않았다면 리포트 §4의 계산을 고친다", recovered)
	}
	// 다시 연 뒤 새 레코드 100건. 잃은 꼬리의 offset(recovered~)에 붙는다.
	const more = 100
	writeRecords(t, w, more)

	r, err := OpenReader(cfg, ReaderConfig{Consumer: format.ConsumerStore})
	if err != nil {
		t.Fatalf("다시 연 OpenReader: %v", err)
	}
	t.Cleanup(func() {
		if cerr := r.Close(); cerr != nil {
			t.Errorf("reader Close: %v", cerr)
		}
	})
	gen, err := r.Generation()
	if err != nil || gen != newGen {
		t.Fatalf("reader 세대 = %v, %v. writer의 새 세대를 읽어야 한다", gen, err)
	}
	if r.NextReadOffset() != switchConsumed {
		t.Fatalf("소비자 시작=%d, want %d(마지막으로 커밋한 위치)", r.NextReadOffset(), switchConsumed)
	}

	// 장애 전에 저장한 키: (옛 세대, 0~4999). 장애 뒤 받은 키가 그것과 겹치면 중복이다.
	type key struct {
		gen    format.Generation
		offset uint64
	}
	seen := make(map[key]bool, switchConsumed+int(recovered)+more)
	for o := uint64(0); o < switchConsumed; o++ {
		seen[key{oldGen, o}] = true
	}
	want := recovered + more - switchConsumed
	got := readRecords(t, r, int(want))
	dup := 0
	for i, o := range got {
		if o != switchConsumed+uint64(i) {
			t.Fatalf("%d번째 offset=%d, want %d(빠짐 없이 이어 읽는다)", i, o, switchConsumed+uint64(i))
		}
		k := key{gen, o}
		if seen[k] {
			dup++
		}
		seen[k] = true
	}
	if dup != 0 {
		t.Errorf("중복 %d건", dup)
	}
	t.Logf("잃은 꼬리 %d건, 새 세대로 offset %d부터 다시 쓴다, 소비자는 %d부터 이어 읽었다(%d건, 중복 0)",
		switchRecords-recovered, recovered, switchConsumed, len(got))
}

// TestConsumerCopyFollowsCommit은 performance 모드 커밋이 spill에 사본을 남기고(segment-format.md §9.1), realtime(written)은
// 남기지 않으며, DeleteConsumerOffset이 둘 다 지우는지 본다.
func TestConsumerCopyFollowsCommit(t *testing.T) {
	env := newTestEnv(t)
	w := env.openWriter(t)
	writeRecords(t, w, 50)
	lay := newLayout(env.cfg)
	readCopy := func(name string) (format.ConsumerOffset, bool) {
		t.Helper()
		raw, err := os.ReadFile(lay.offsetCopyPath(name)) //nolint:gosec // 테스트 임시 디렉터리
		if errors.Is(err, os.ErrNotExist) {
			return format.ConsumerOffset{}, false
		}
		if err != nil {
			t.Fatalf("사본 읽기: %v", err)
		}
		var o format.ConsumerOffset
		if err := o.Unmarshal(raw); err != nil {
			t.Fatalf("사본 해석: %v", err)
		}
		return o, true
	}

	r := env.openReader(t, format.ConsumerStore, StartEarliest)
	readRecords(t, r, 30)
	if err := r.Commit(); err != nil {
		t.Fatalf("Commit: %v", err)
	}
	if o, ok := readCopy(format.ConsumerStore); !ok || o.CommittedNextOffset != 30 {
		t.Fatalf("store 사본 = %+v, %v. want 30", o, ok)
	}

	rt, err := OpenReader(env.cfg, ReaderConfig{Consumer: format.ConsumerRealtime, Start: StartEarliest})
	if err != nil {
		t.Fatalf("realtime OpenReader: %v", err)
	}
	t.Cleanup(func() { _ = rt.Close() })
	readRecords(t, rt, 10)
	if err := rt.Commit(); err != nil {
		t.Fatalf("realtime Commit: %v", err)
	}
	if _, ok := readCopy(format.ConsumerRealtime); ok {
		t.Error("realtime(read_limit=written)은 사본을 쓰지 않는다(segment-format.md §9.1)")
	}

	if err := DeleteConsumerOffset(env.cfg, format.ConsumerStore); err != nil {
		t.Fatalf("DeleteConsumerOffset: %v", err)
	}
	if _, ok := readCopy(format.ConsumerStore); ok {
		t.Error("사본이 남았다. 지우지 않으면 §9.2가 그 소비자를 되살린다")
	}
	if _, found, _ := ReadConsumerOffset(env.cfg, format.ConsumerStore); found {
		t.Error("원본이 남았다")
	}
}
