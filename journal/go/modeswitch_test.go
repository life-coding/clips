// 저장 위치 모드(performance ↔ durable)의 경계 상황: 모드를 바꿔 재시작, performance의 tmpfs 소실(전원 장애),
// 세그먼트를 넘기는 순간의 reader (C8 할 일 2·3, 측정 중 찾은 경쟁).
// 기준: spec/journal/segment-format.md §2.1(head·consumers는 primary에만), §8(head까지만 읽는다), §8.1(세대 파일),
// docs/poc/journal-mode-compare.md §4(전원 장애)·§5(전환 절차).
//
// 고정하는 것:
//   - 설정만 바꾸면 잃는 것이 있다(Without 테스트). 이 테스트가 깨지면 writer가 전환을 스스로
//     처리하게 된 것이니 리포트의 전환 절차도 고친다.
//   - 리포트가 적은 파일 이전 절차(migrateForTest)를 따르면 레코드·소비자 위치·세대를 하나도 잃지 않는다.
//   - tmpfs가 비면 꼬리·head·소비자 offset을 잃는다(PowerLoss 테스트).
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

// TestModeSwitchWithoutMigration은 설정만 바꿔 재시작했을 때 생기는 일을 고정한다.
func TestModeSwitchWithoutMigration(t *testing.T) {
	t.Run("performance→durable: primary에 남은 꼬리와 소비자 위치를 잃는다", func(t *testing.T) {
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
		// 같은 세대로 잃은 offset을 다시 쓴다 — 멱등 키 (stream, generation, offset)가 옛 레코드와 겹친다.
		if got.generation != gen {
			t.Errorf("세대가 바뀌었다. 리포트 §5의 '같은 세대로 offset을 다시 쓴다'를 고친다")
		}
		// 소비자 offset은 primary에만 있으므로(§2.1) 처음부터 다시 읽는다.
		if got.consumerStart != got.earliest || got.consumerStart >= switchConsumed {
			t.Errorf("소비자 시작=%d(earliest=%d). 처음부터 다시 읽을 것으로 봤다", got.consumerStart, got.earliest)
		}
		t.Logf("잃은 꼬리 %d건(offset %d~%d), 소비자 재처리 %d건", switchRecords-got.next, got.next, switchRecords-1, switchConsumed-got.consumerStart)
	})

	t.Run("durable→performance: 레코드는 남지만 소비자 위치를 잃어 처음부터 다시 읽는다", func(t *testing.T) {
		s := newDurableToPerf(t)
		gen := s.fill(t)
		got := s.reopen(t)
		if got.next != switchRecords || got.generation != gen {
			t.Fatalf("next=%d 세대 같음=%v. 레코드와 세대는 옛 디스크 자리(spill)에서 찾아야 한다", got.next, got.generation == gen)
		}
		if got.consumerStart != 0 {
			t.Errorf("소비자 시작=%d. 새 primary에 offset 파일이 없으니 0부터 다시 읽을 것으로 봤다", got.consumerStart)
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

// TestPerformancePowerLossEmptiesPrimary는 performance 모드에서 전원·OS 장애로 tmpfs(primary)가 비었을 때를 흉내 낸다
// (C8 할 일 2: 전원 차단은 재현하지 않고 잃는 범위를 계산한다 — 이 테스트는 그 계산의 바탕인 "무엇이 남는가"를 고정한다).
// 남는 것은 spill된 세그먼트와 세대뿐이다. head·소비자 offset·spill 전 꼬리는 잃는다(segment-format.md §2.1). 그래서:
//   - 꼬리(spill 전 레코드)를 잃는다 — ST-K3이 허용한 "메모리에 있던 분량"이다
//   - 같은 세대로 잃은 offset을 다시 쓴다, 소비자는 spill된 처음부터 다시 읽는다 — 리포트 §4의 결정 필요 사항
func TestPerformancePowerLossEmptiesPrimary(t *testing.T) {
	s := newPerfToDurable(t)
	gen := s.fill(t)
	if err := os.RemoveAll(s.before.Root); err != nil {
		t.Fatalf("primary 지우기: %v", err)
	}
	after := s.before
	after.PrimaryMaxBytes = testSegmentBytes * 50 // 다시 연 뒤 곧바로 spill이 돌지 않게
	s.after = after
	got := s.reopen(t)
	if got.next >= switchRecords {
		t.Fatalf("next=%d. 꼬리를 잃지 않았다면 리포트 §4의 계산을 고친다", got.next)
	}
	if got.generation != gen {
		t.Errorf("세대가 바뀌었다. 리포트 §4의 'offset 재사용'을 고친다")
	}
	if got.consumerStart != got.earliest {
		t.Errorf("소비자 시작=%d, earliest=%d. 처음부터 다시 읽을 것으로 봤다", got.consumerStart, got.earliest)
	}
	t.Logf("잃은 꼬리 %d건, 같은 세대로 offset %d부터 다시 쓴다, 소비자는 %d부터 다시 읽는다(이미 %d까지 저장)",
		switchRecords-got.next, got.next, got.consumerStart, switchConsumed)
}
