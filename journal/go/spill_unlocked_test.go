package journal

import (
	"os"
	"sync"
	"testing"
	"time"

	"github.com/life-coding/clips/journal/go/format"
)

// TestAppendIsNotBlockedWhileSpillCopies는 주기 보관이 세그먼트를 디스크로 복사·fdatasync하는 동안 Append·Commit이 막히지
// 않는지 본다. 세그먼트(기본 256MiB) 복사는 HDD에서 수 초가 걸리고, 그동안 append가 막히면 UDP 수신 큐가 넘친다.
func TestAppendIsNotBlockedWhileSpillCopies(t *testing.T) {
	env := newTestEnv(t)
	// 세그먼트 파일 3개 = 75% > spill 상한 70%. 세그먼트를 만들 때는 자리가 있어(ensureSpace가 보관을 부르지 않는다) 주기
	// 보관만 spill한다.
	env.cfg.PrimaryMaxBytes = testSegmentBytes * 4
	env.cfg.SpillMaxBytes = testSegmentBytes * 50

	entered := make(chan uint64, 4)
	release := make(chan struct{})
	spillCopyHook = func(base uint64) {
		entered <- base
		<-release
	}
	t.Cleanup(func() { spillCopyHook = nil })

	w := env.openWriter(t)
	for i := 0; i < 2; i++ {
		writeRecords(t, w, 10)
		if err := w.Rotate(); err != nil {
			t.Fatalf("Rotate: %v", err)
		}
	}
	writeRecords(t, w, 10)

	type result struct {
		report RetentionReport
		err    error
	}
	done := make(chan result, 1)
	go func() {
		report, err := w.RunRetention()
		done <- result{report, err}
	}()
	select {
	case base := <-entered:
		if base != 0 {
			t.Fatalf("가장 오래된 세그먼트부터 옮겨야 한다: base %d", base)
		}
	case <-time.After(10 * time.Second):
		t.Fatal("spill이 시작되지 않았다")
	}

	appended := make(chan error, 1)
	go func() {
		for i := 0; i < 5; i++ {
			if _, err := w.Append(makeRecord(i)); err != nil {
				appended <- err
				return
			}
		}
		appended <- w.Commit()
	}()
	select {
	case err := <-appended:
		if err != nil {
			t.Fatalf("spill 중 Append·Commit: %v", err)
		}
	case <-time.After(3 * time.Second):
		close(release)
		t.Fatal("spill이 복사하는 동안 Append·Commit이 막혔다")
	}
	close(release)
	res := <-done
	if res.err != nil {
		t.Fatalf("RunRetention: %v", res.err)
	}
	if len(res.report.Spilled) == 0 {
		t.Fatalf("spill이 일어나지 않았다: %+v", res.report)
	}

	r := env.openReader(t, format.ConsumerStore, StartEarliest)
	got := readRecords(t, r, 35)
	for i, off := range got {
		if off != uint64(i) {
			t.Fatalf("%d번째 offset %d", i, off)
		}
	}
}

// TestSpillDiscardsCopyOfSegmentDeletedMeanwhile는 주기 보관이 mu 밖에서 복사하는 사이 그 세그먼트가 지워지면(append 경로의
// 강제 삭제 등) 복사본을 spill에 공개하지 않는지 본다. 공개하면 지운 세그먼트가 되살아나 스트림 중간에 구멍이 생긴다.
func TestSpillDiscardsCopyOfSegmentDeletedMeanwhile(t *testing.T) {
	env := newTestEnv(t)
	env.cfg.PrimaryMaxBytes = testSegmentBytes * 4
	env.cfg.SpillMaxBytes = testSegmentBytes * 50

	entered := make(chan uint64, 4)
	release := make(chan struct{})
	var once sync.Once
	spillCopyHook = func(base uint64) {
		once.Do(func() {
			entered <- base
			<-release
		})
	}
	t.Cleanup(func() { spillCopyHook = nil })

	w := env.openWriter(t)
	for i := 0; i < 2; i++ {
		writeRecords(t, w, 10)
		if err := w.Rotate(); err != nil {
			t.Fatalf("Rotate: %v", err)
		}
	}
	writeRecords(t, w, 10)

	done := make(chan RetentionReport, 1)
	go func() {
		report, err := w.RunRetention()
		if err != nil {
			t.Errorf("RunRetention: %v", err)
		}
		done <- report
	}()
	base := <-entered

	w.mu.Lock()
	candidates, err := w.sealedCandidatesLocked()
	if err != nil || len(candidates) == 0 || candidates[0].summary.baseOffset != base {
		w.mu.Unlock()
		t.Fatalf("후보 %v, %v", candidates, err)
	}
	if _, err := w.deleteSegmentLocked(candidates[0]); err != nil {
		w.mu.Unlock()
		t.Fatalf("deleteSegmentLocked: %v", err)
	}
	w.mu.Unlock()
	close(release)

	report := <-done
	for _, b := range report.Spilled {
		if b == base {
			t.Fatalf("지운 세그먼트 %d를 spill했다고 보고했다: %v", base, report.Spilled)
		}
	}
	lay := newLayout(env.cfg)
	for _, loc := range []location{locationPrimary, locationSpill} {
		for _, path := range []string{lay.segmentPath(loc, base), lay.indexPath(loc, base), lay.segmentPath(loc, base) + ".tmp"} {
			if _, err := os.Stat(path); err == nil {
				t.Fatalf("지운 세그먼트의 파일이 남았다: %s", path)
			}
		}
	}
}
