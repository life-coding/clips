// MigrateMode(모드 전환 때 시작 시 자동 이전, 작업 C10)를 고정한다.
// 기준: docs/poc/journal-mode-compare.md §5.3·§6.2, spec/journal/segment-format.md §2.1·§8·§9.1.
//
//   - 두 방향(performance → durable, durable → performance) 모두 옮긴 뒤 레코드 유실 0·중복 0, 소비자 위치·세대 보존.
//   - 옮기다 실패하면 새 자리에 만든 것만 치우고 옛 자리는 그대로다. 옛 모드 설정으로 열면 전과 같다. 원인을 없애면 다시 옮긴다.
//   - 옛 자리에 writer가 떠 있으면 건드리지 않는다. 커밋 뒤 멈춘 이전은 다음 시작이 정리를 이어 한다.
//
// 환경과 채우기는 modeswitch_test.go의 switchEnv를 쓴다(레코드 12000건, store가 5000까지 커밋).
package journal

import (
	"bytes"
	"errors"
	"os"
	"path/filepath"
	"testing"

	"github.com/life-coding/clips/journal/go/format"
)

// migrateCases는 두 방향이다. performance → durable은 옛 tmpfs 자리를 previous_root로 알려 준다(durable 설정에는 그 자리가
// 없다). durable → performance는 비워 둔다 — 새 spill_root가 옛 root다(§5.3).
func migrateCases() []struct {
	name string
	make func(*testing.T) switchEnv
} {
	return []struct {
		name string
		make func(*testing.T) switchEnv
	}{
		{"performance→durable", func(t *testing.T) switchEnv {
			s := newPerfToDurable(t)
			s.after.PreviousRoot = s.before.Root
			return s
		}},
		{"durable→performance", newDurableToPerf},
	}
}

func TestMigrateModeBothDirections(t *testing.T) {
	for _, tc := range migrateCases() {
		t.Run(tc.name, func(t *testing.T) {
			s := tc.make(t)
			gen := s.fill(t)
			srcHead := newLayout(s.before).headPath()

			cfg, rep, err := MigrateMode(s.after)
			if err != nil {
				t.Fatalf("MigrateMode: %v", err)
			}
			if rep.Outcome != MigrationMoved || rep.Err != nil || rep.CleanupErr != nil {
				t.Fatalf("결과 = %+v, want moved", rep)
			}
			if cfg.Mode != s.after.Mode || cfg.Root != s.after.Root {
				t.Fatalf("열 설정 = %s %s, want 새 설정 %s %s", cfg.Mode, cfg.Root, s.after.Mode, s.after.Root)
			}
			if rep.Consumers == 0 {
				t.Error("소비자 위치를 하나도 옮기지 않았다")
			}
			if _, err := os.Stat(srcHead); !errors.Is(err, os.ErrNotExist) {
				t.Errorf("옛 head가 남았다(%v). 다음 시작이 다시 옮기려 한다", err)
			}
			if s.before.Mode == ModePerformance {
				// 옛 tmpfs의 세그먼트는 옮긴 뒤 지운다(메모리를 돌려준다).
				if primary, _ := (&testEnv{cfg: s.before}).segmentFiles(t); primary != 0 {
					t.Errorf("옛 tmpfs에 세그먼트 %d개가 남았다", primary)
				}
				if rep.Segments == 0 || rep.Bytes == 0 {
					t.Errorf("세그먼트를 옮겼어야 한다: %+v", rep)
				}
			}

			// 다시 불러도 할 일이 없다(옛 head가 없다).
			if _, again, err := MigrateMode(s.after); err != nil || again.Outcome != MigrationNone {
				t.Fatalf("두 번째 MigrateMode = %+v, %v. want none", again, err)
			}

			verifyResume(t, cfg, gen)
		})
	}
}

// verifyResume은 새 설정으로 열어 세대·소비자 위치를 보고, 새 레코드를 더 쓴 뒤 store가 커밋 위치부터 끝까지
// 빠짐·중복 없이 읽는지 본다. 옛 레코드(offset < switchRecords)는 내용까지 맞춘다.
func verifyResume(t *testing.T, cfg Config, gen format.Generation) {
	t.Helper()
	w, err := OpenWriter(cfg)
	if err != nil {
		t.Fatalf("옮긴 뒤 OpenWriter: %v", err)
	}
	t.Cleanup(func() {
		if cerr := w.Close(); cerr != nil {
			t.Errorf("writer Close: %v", cerr)
		}
	})
	if w.Generation() != gen {
		t.Fatal("세대가 바뀌었다 — 멱등 키가 달라져 다시 읽은 것이 중복이 된다")
	}
	if w.NextOffset() != switchRecords {
		t.Fatalf("next=%d, want %d(레코드를 잃었다)", w.NextOffset(), switchRecords)
	}
	const more = 300
	writeRecords(t, w, more)

	r, err := OpenReader(cfg, ReaderConfig{Consumer: format.ConsumerStore, Start: StartEarliest})
	if err != nil {
		t.Fatalf("옮긴 뒤 OpenReader: %v", err)
	}
	t.Cleanup(func() {
		if cerr := r.Close(); cerr != nil {
			t.Errorf("reader Close: %v", cerr)
		}
	})
	if r.NextReadOffset() != switchConsumed {
		t.Fatalf("소비자 시작=%d, want %d", r.NextReadOffset(), switchConsumed)
	}
	want := switchRecords + more - switchConsumed
	got := readRecords(t, r, want)
	for i, o := range got {
		if o != switchConsumed+uint64(i) {
			t.Fatalf("%d번째 offset=%d, want %d(빠짐·중복 없이 이어 읽는다)", i, o, switchConsumed+uint64(i))
		}
	}
	// 마지막에 읽은 것이 옛 레코드의 끝이 아니므로 옛 레코드 하나를 다시 찾아 내용을 맞춘다.
	if err = r.SeekToOffset(switchRecords - 1); err != nil {
		t.Fatalf("SeekToOffset: %v", err)
	}
	readRecords(t, r, 1)
	rec, err := r.Record()
	if err != nil {
		t.Fatalf("Record: %v", err)
	}
	if want := makeRecord(switchRecords - 1).EventTimeUs; rec.EventTimeUs != want {
		t.Fatalf("옛 마지막 레코드 event_time=%d, want %d(내용이 바뀌었다)", rec.EventTimeUs, want)
	}
}

// TestMigrateModeFailureKeepsOldLocation은 옮기는 중(세그먼트를 복사한 뒤 소비자 위치에서) 실패하면 새 자리에 만든 파일만
// 치우고 옛 자리를 그대로 두며, 옛 모드 설정을 돌려주는지 본다. 실패 원인은 새 자리 consumers/store.offset 자리에 둔
// 디렉터리다(rename이 거절한다) — OS와 권한에 기대지 않는 결정적인 실패다.
func TestMigrateModeFailureKeepsOldLocation(t *testing.T) {
	for _, tc := range migrateCases() {
		t.Run(tc.name, func(t *testing.T) {
			s := tc.make(t)
			gen := s.fill(t)
			old := newLayout(s.before)
			oldHead, err := os.ReadFile(old.headPath())
			if err != nil {
				t.Fatalf("옛 head: %v", err)
			}
			beforeFiles := treeFiles(t, filepath.Dir(s.after.Root))

			dstLay := newLayout(s.after)
			obstacle := dstLay.offsetPath(format.ConsumerStore)
			if err = os.RemoveAll(obstacle); err != nil {
				t.Fatal(err)
			}
			if err = os.MkdirAll(filepath.Join(obstacle, "x"), 0o750); err != nil {
				t.Fatal(err)
			}

			cfg, rep, err := MigrateMode(s.after)
			if err != nil {
				t.Fatalf("MigrateMode: %v", err)
			}
			if rep.Outcome != MigrationFailed || rep.Err == nil {
				t.Fatalf("결과 = %+v, want failed", rep)
			}
			if cfg.Mode != s.before.Mode || !samePath(cfg.Root, s.before.Root) {
				t.Fatalf("열 설정 = %s %s, want 옛 설정 %s %s", cfg.Mode, cfg.Root, s.before.Mode, s.before.Root)
			}
			if s.before.Mode == ModePerformance && !samePath(cfg.SpillRoot, s.before.SpillRoot) {
				t.Fatalf("옛 spill_root = %s, want %s", cfg.SpillRoot, s.before.SpillRoot)
			}
			// 옛 자리는 그대로다.
			if got, rerr := os.ReadFile(old.headPath()); rerr != nil || !bytes.Equal(got, oldHead) {
				t.Fatalf("옛 head가 바뀌었다(%v)", rerr)
			}
			if _, serr := os.Stat(dstLay.headPath()); !errors.Is(serr, os.ErrNotExist) {
				t.Fatalf("새 head가 생겼다(%v) — 커밋하지 않은 이전이 보이면 안 된다", serr)
			}
			// 새로 만든 복사본은 치웠다: 세그먼트 파일 목록이 실패 전과 같다(방해물·디렉터리·잠금 파일은 빼고 본다).
			afterFiles := treeFiles(t, filepath.Dir(s.after.Root))
			for f := range afterFiles {
				if filepath.Ext(f) == ".seg" && !beforeFiles[f] {
					t.Errorf("실패 뒤 새 세그먼트 복사본이 남았다: %s", f)
				}
			}
			for f := range beforeFiles {
				if !afterFiles[f] && f != relTo(t, filepath.Dir(s.after.Root), obstacle) {
					t.Errorf("실패 뒤 원래 있던 파일이 사라졌다: %s", f)
				}
			}

			// 옛 모드 설정으로 열면 전과 같다.
			w, err := OpenWriter(cfg)
			if err != nil {
				t.Fatalf("옛 설정 OpenWriter: %v", err)
			}
			if w.NextOffset() != switchRecords || w.Generation() != gen {
				t.Errorf("옛 설정으로 next=%d gen 같음=%v, want %d·같음", w.NextOffset(), w.Generation() == gen, switchRecords)
			}
			r, err := OpenReader(cfg, ReaderConfig{Consumer: format.ConsumerStore})
			if err != nil {
				t.Fatalf("옛 설정 OpenReader: %v", err)
			}
			if r.NextReadOffset() != switchConsumed {
				t.Errorf("옛 설정 소비자 시작=%d, want %d", r.NextReadOffset(), switchConsumed)
			}
			if err = errors.Join(r.Close(), w.Close()); err != nil {
				t.Fatalf("닫기: %v", err)
			}

			// 원인을 없애고 다시 시작하면 옮긴다.
			if err = os.RemoveAll(obstacle); err != nil {
				t.Fatal(err)
			}
			cfg, rep, err = MigrateMode(s.after)
			if err != nil || rep.Outcome != MigrationMoved {
				t.Fatalf("다시 = %+v, %v. want moved", rep, err)
			}
			verifyResume(t, cfg, gen)
		})
	}
}

// TestMigrateModeSkipsLockedSource는 옛 자리에 writer가 떠 있으면(다른 ingest가 아직 돈다) 건드리지 않는지 본다.
func TestMigrateModeSkipsLockedSource(t *testing.T) {
	s := newDurableToPerf(t)
	s.fill(t)
	w, err := OpenWriter(s.before)
	if err != nil {
		t.Fatalf("옛 writer: %v", err)
	}
	t.Cleanup(func() { _ = w.Close() })
	cfg, rep, err := MigrateMode(s.after)
	if err != nil {
		t.Fatalf("MigrateMode: %v", err)
	}
	if rep.Outcome != MigrationFailed || !errors.Is(rep.Err, ErrLocked) {
		t.Fatalf("결과 = %+v, want failed(ErrLocked)", rep)
	}
	if cfg.Mode != ModeDurable {
		t.Fatalf("열 설정 = %s, want 옛 모드 durable", cfg.Mode)
	}
	if _, err := os.Stat(newLayout(s.after).headPath()); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("새 head가 생겼다(%v)", err)
	}
}

// TestMigrateModeResumesAfterCommit은 새 head를 쓴(커밋) 뒤 옛 head를 지운 것이 지속되기 전에 멈춘 경우다. 두 자리의 head가
// 같으면 다음 시작이 정리만 이어 한다.
func TestMigrateModeResumesAfterCommit(t *testing.T) {
	s := migrateCases()[0].make(t)
	gen := s.fill(t)
	srcHead := newLayout(s.before).headPath()
	headBytes, err := os.ReadFile(srcHead)
	if err != nil {
		t.Fatal(err)
	}
	if _, rep, merr := MigrateMode(s.after); merr != nil || rep.Outcome != MigrationMoved {
		t.Fatalf("MigrateMode = %+v, %v", rep, merr)
	}
	// 옛 head 삭제가 지속되지 않았다(전원 장애).
	if err = os.WriteFile(srcHead, headBytes, 0o600); err != nil {
		t.Fatal(err)
	}
	cfg, rep, err := MigrateMode(s.after)
	if err != nil || rep.Outcome != MigrationMoved || !rep.Resumed {
		t.Fatalf("이어 하기 = %+v, %v. want moved·resumed", rep, err)
	}
	if _, err := os.Stat(srcHead); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("옛 head가 남았다(%v)", err)
	}
	verifyResume(t, cfg, gen)
}

// TestMigrateModeNothingToDo는 모드를 바꾸지 않은 평소 시작(performance, spill에 head 없음)과 처음 시작이 none인지 본다.
func TestMigrateModeNothingToDo(t *testing.T) {
	env := newTestEnv(t)
	cfg, rep, err := MigrateMode(env.cfg)
	if err != nil || rep.Outcome != MigrationNone || cfg.Root != env.cfg.Root {
		t.Fatalf("처음 시작 = %+v, %v", rep, err)
	}
	w := env.openWriter(t)
	writeRecords(t, w, 10)
	if err := w.Close(); err != nil {
		t.Fatal(err)
	}
	if _, rep, err := MigrateMode(env.cfg); err != nil || rep.Outcome != MigrationNone {
		t.Fatalf("평소 시작 = %+v, %v", rep, err)
	}
}

// treeFiles는 root 아래 파일(디렉터리 빼고, writer.lock·임시 파일 빼고)의 상대 경로 집합이다.
func treeFiles(t *testing.T, root string) map[string]bool {
	t.Helper()
	out := map[string]bool{}
	err := filepath.WalkDir(root, func(path string, d os.DirEntry, err error) error {
		if err != nil {
			return err
		}
		if d.IsDir() || d.Name() == writerLockFileName || filepath.Ext(path) == ".tmp" {
			return nil
		}
		out[relTo(t, root, path)] = true
		return nil
	})
	if err != nil {
		t.Fatalf("WalkDir(%s): %v", root, err)
	}
	return out
}

func relTo(t *testing.T, root, path string) string {
	t.Helper()
	rel, err := filepath.Rel(root, path)
	if err != nil {
		t.Fatal(err)
	}
	return filepath.ToSlash(rel)
}

// TestDefaultModeAndPreviousRootKey는 기본 모드가 performance이고(결정 2026-12-22, 리포트 §6.2) previous_root 키를
// 받는지 본다. 기본값을 바꾸면 journal/README.md 설정 키 표와 services/ingest/go/ingest.example.json을 함께 고친다.
func TestDefaultModeAndPreviousRootKey(t *testing.T) {
	cfg, err := LoadConfig(format.StreamReceived, map[string]string{
		KeyRoot: "/dev/shm/journal", KeySpillRoot: "/var/lib/journal", KeyPreviousRoot: " /var/lib/old ",
		KeyPreviousSpillRoot: "/var/lib/old-spill",
	})
	if err != nil {
		t.Fatalf("LoadConfig: %v", err)
	}
	if cfg.Mode != ModePerformance {
		t.Errorf("기본 모드 = %q, want performance", cfg.Mode)
	}
	if cfg.PreviousRoot != "/var/lib/old" {
		t.Errorf("PreviousRoot = %q", cfg.PreviousRoot)
	}
	if cfg.PreviousSpillRoot != "/var/lib/old-spill" {
		t.Errorf("PreviousSpillRoot = %q", cfg.PreviousSpillRoot)
	}
	// spill_root 없이 기본 모드면 거절한다 — 운영자가 디스크 자리를 정해야 한다.
	if _, err := LoadConfig(format.StreamReceived, map[string]string{KeyRoot: "/dev/shm/journal"}); err == nil {
		t.Error("기본(performance) 모드에서 spill_root 없이 통과했다")
	}
}

// newPerfToDurableElsewhere는 performance → durable에서 새 root를 옛 spill_root가 아닌 곳(disk2)으로 잡은 경우다.
// 옛 spill에는 spill된 세그먼트(소비자가 아직 읽지 않은 구간 포함)가 있다.
func newPerfToDurableElsewhere(t *testing.T) switchEnv {
	s := newPerfToDurable(t)
	s.after.Root = filepath.Join(filepath.Dir(s.before.Root), "disk2")
	s.after.PreviousRoot = s.before.Root
	return s
}

// TestMigrateModeUnknownOldSpill: 새 root가 옛 spill_root가 아니고 previous_spill_root가 없거나 틀리면, 옛 spill의 세그먼트가
// 새 자리에서 닿지 않으므로 옮기지 않고 ErrOldSpillUnknown으로 시작을 멈춘다. 옛 자리(tmpfs·spill)는 그대로다.
func TestMigrateModeUnknownOldSpill(t *testing.T) {
	for _, tc := range []struct{ name, prevSpill string }{
		{"previous_spill_root 없음", ""},
		{"previous_spill_root가 틀림", "wrong"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			s := newPerfToDurableElsewhere(t)
			if tc.prevSpill != "" {
				s.after.PreviousSpillRoot = filepath.Join(filepath.Dir(s.before.Root), tc.prevSpill)
			}
			s.fill(t)
			old := newLayout(s.before)
			oldHead, err := os.ReadFile(old.headPath())
			if err != nil {
				t.Fatal(err)
			}
			beforeFiles := treeFiles(t, s.before.SpillRoot)
			primaryBefore, spillBefore := (&testEnv{cfg: s.before}).segmentFiles(t)
			if spillBefore == 0 {
				t.Fatal("옛 spill에 세그먼트가 있어야 시험이 된다")
			}

			_, rep, err := MigrateMode(s.after)
			if !errors.Is(err, ErrOldSpillUnknown) || rep.Outcome != MigrationFailed {
				t.Fatalf("MigrateMode = %+v, %v. want failed·ErrOldSpillUnknown", rep, err)
			}
			for _, want := range []string{KeyPreviousSpillRoot, KeySpillRoot} {
				if !bytes.Contains([]byte(err.Error()), []byte(want)) {
					t.Errorf("오류가 맞출 설정(%s)을 말하지 않는다: %v", want, err)
				}
			}
			if got, rerr := os.ReadFile(old.headPath()); rerr != nil || !bytes.Equal(got, oldHead) {
				t.Fatalf("옛 head가 바뀌었다(%v)", rerr)
			}
			if _, serr := os.Stat(newLayout(s.after).headPath()); !errors.Is(serr, os.ErrNotExist) {
				t.Fatalf("새 head가 생겼다(%v)", serr)
			}
			if p, sp := (&testEnv{cfg: s.before}).segmentFiles(t); p != primaryBefore || sp != spillBefore {
				t.Fatalf("옛 세그먼트 수가 바뀌었다: primary %d→%d, spill %d→%d", primaryBefore, p, spillBefore, sp)
			}
			afterFiles := treeFiles(t, s.before.SpillRoot)
			for f := range beforeFiles {
				if !afterFiles[f] {
					t.Errorf("옛 spill의 파일이 사라졌다: %s", f)
				}
			}
			if entries, _ := os.ReadDir(newLayout(s.after).segmentsDir(locationPrimary)); len(entries) != 0 {
				t.Errorf("새 자리에 세그먼트 복사본이 남았다: %d개", len(entries))
			}
		})
	}
}

// TestMigrateModeWithPreviousSpillRoot: previous_spill_root를 적으면 옛 spill과 옛 tmpfs의 세그먼트를 모두 새 root로 옮긴다.
func TestMigrateModeWithPreviousSpillRoot(t *testing.T) {
	s := newPerfToDurableElsewhere(t)
	s.after.PreviousSpillRoot = s.before.SpillRoot
	gen := s.fill(t)
	cfg, rep, err := MigrateMode(s.after)
	if err != nil || rep.Outcome != MigrationMoved || rep.CleanupErr != nil {
		t.Fatalf("MigrateMode = %+v, %v. want moved", rep, err)
	}
	if p, sp := (&testEnv{cfg: s.before}).segmentFiles(t); p != 0 || sp != 0 {
		t.Errorf("옛 자리에 세그먼트가 남았다: tmpfs %d, spill %d", p, sp)
	}
	verifyResume(t, cfg, gen)
}
