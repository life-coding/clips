// 보류 소비자, 잃은 구간 건너뛰기, 가득 참 정책 (C9 할 일 2·3·4).
// 기준: spec/journal/streams.md §3.1 조건 2·4, §3.2(G2), §3.4, §3.5
package journal

import (
	"errors"
	"os"
	"testing"
	"time"

	"github.com/life-coding/clips/journal/go/format"
)

// holdEnv는 강제 삭제가 끼어들지 않을 만큼 한도가 넉넉한 환경에 sealed 세그먼트 몇 개를 만든다.
// store는 끝까지 커밋하고 min_retention을 지나게 둔다 — 남은 삭제 조건은 보류(조건 4)뿐이다.
func holdEnv(t *testing.T, records int) (*testEnv, *StreamWriter, []SegmentView) {
	t.Helper()
	env := newTestEnv(t)
	env.cfg.PrimaryMaxBytes = testSegmentBytes * 100
	env.cfg.SpillMaxBytes = testSegmentBytes * 100
	w := env.openWriter(t)
	writeRecords(t, w, records)
	if err := w.Rotate(); err != nil {
		t.Fatalf("Rotate: %v", err)
	}
	store := env.openReader(t, format.ConsumerStore, StartEarliest)
	readRecords(t, store, records)
	if err := store.Commit(); err != nil {
		t.Fatalf("store Commit: %v", err)
	}
	env.clock.advance(2 * MinRetentionFor(format.StreamReceived))
	segs, err := ListSegments(env.cfg)
	if err != nil {
		t.Fatalf("ListSegments: %v", err)
	}
	return env, w, segs
}

// TestArchiveWithoutOffsetDoesNotBlockDeletion: 아직 없는 아카이브(offset 파일 없음)는 일반 삭제를 막지 않는다
// (streams.md §3.1 조건 2 예외, C9 할 일 4 / D7 할 일 3).
func TestArchiveWithoutOffsetDoesNotBlockDeletion(t *testing.T) {
	_, w, _ := holdEnv(t, 6000)
	report, err := w.RunRetention()
	if err != nil {
		t.Fatalf("RunRetention: %v", err)
	}
	if len(report.Deleted) == 0 {
		t.Fatal("store가 지나갔고 archive는 없는데 일반 삭제가 되지 않았다")
	}
	if len(report.ForceDeleted) != 0 {
		t.Errorf("강제 삭제 %d건. 일반 삭제여야 한다", len(report.ForceDeleted))
	}
}

// TestHoldConsumerBlocksUntilAge: forward-*가 지나가지 않은 세그먼트는 hold_max_age까지 남고, 넘으면 보류 해제 경고와 함께
// 지워진다(streams.md §3.4).
func TestHoldConsumerBlocksUntilAge(t *testing.T) {
	env, w, segs := holdEnv(t, 6000)
	if err := SetConsumerOffset(env.cfg, "forward-1", 0); err != nil {
		t.Fatalf("SetConsumerOffset: %v", err)
	}
	report, err := w.RunRetention()
	if err != nil {
		t.Fatalf("RunRetention: %v", err)
	}
	if len(report.Deleted) != 0 {
		t.Fatalf("보류 소비자가 지나가지 않았는데 %d개를 지웠다", len(report.Deleted))
	}
	if report.HoldBytes <= 0 || report.HoldLimitBytes <= 0 {
		t.Errorf("보류 바이트·한도 = %d / %d", report.HoldBytes, report.HoldLimitBytes)
	}
	if ratio, ok := w.Metrics().HoldRatio(); !ok || ratio <= 0 {
		t.Errorf("HoldRatio = %v, %v", ratio, ok)
	}

	env.clock.advance(DefaultHoldMaxAge)
	report, err = w.RunRetention()
	if err != nil {
		t.Fatalf("RunRetention: %v", err)
	}
	sealed := len(segs) - 1 // 마지막은 쓰고 있는 세그먼트
	if len(report.Deleted) != sealed || len(report.HoldReleased) != sealed {
		t.Fatalf("hold_max_age 뒤 Deleted=%v HoldReleased=%v, want sealed %d개", report.Deleted, report.HoldReleased, sealed)
	}
	m := w.Metrics()
	if got := m.HoldReleasedTotal[HoldReleaseKey{Consumer: "forward-1", Reason: holdReasonMaxAge}]; got != uint64(sealed) {
		t.Errorf("hold.released_total{forward-1, hold_max_age}=%d, want %d", got, sealed)
	}
	if m.SegmentsDeletedBytesTotal == 0 {
		t.Error("지운 바이트 지표가 0이다")
	}
	if env.warns.countContaining("보류 해제") == 0 {
		t.Errorf("보류 해제 경고가 없다: %v", env.warns.warnings())
	}

	// 잃은 구간: forward-1은 다음 읽기에서 건너뛰고 알림을 받는다(§3.5).
	r, err := OpenReader(env.cfg, ReaderConfig{Consumer: "forward-1"})
	if err != nil {
		t.Fatalf("forward OpenReader(skip): %v", err)
	}
	t.Cleanup(func() { _ = r.Close() })
	_, err = nextWithin(r, time.Second)
	gap, ok := AsGap(err)
	if !ok || !errors.Is(err, ErrOffsetOutOfRange) {
		t.Fatalf("Next = %v. 잃은 구간 알림(ErrOffsetOutOfRange로도 보인다)을 받아야 한다", err)
	}
	last := segs[len(segs)-1].BaseOffset
	if gap.FromOffset != 0 || gap.ToOffset != last || gap.RecordCount != last || gap.Consumer != "forward-1" ||
		!gap.GenerationKnown || gap.Generation != w.Generation() {
		t.Errorf("잃은 구간 = %+v, want 0~%d", gap, last)
	}
}

// TestHoldConsumerReleasedByBytes: 보류 바이트가 hold_max_bytes를 넘으면 가장 오래된 것부터 한도 아래까지 지운다(§3.4).
func TestHoldConsumerReleasedByBytes(t *testing.T) {
	env, w, segs := holdEnv(t, 6000)
	sealed := len(segs) - 1
	if sealed < 3 {
		t.Fatalf("sealed 세그먼트 %d개. 3개 이상이어야 시험이 된다", sealed)
	}
	// 한도를 세그먼트 1.5개로: 남는 것은 1개여야 한다.
	cfg := env.cfg
	cfg.HoldMaxBytes = testSegmentBytes * 3 / 2
	if err := SetConsumerOffset(cfg, "forward-2", 0); err != nil {
		t.Fatalf("SetConsumerOffset: %v", err)
	}
	w2 := reopenWriter(t, w, cfg)
	report, err := w2.RunRetention()
	if err != nil {
		t.Fatalf("RunRetention: %v", err)
	}
	if len(report.Deleted) != sealed-1 {
		t.Fatalf("Deleted=%v, want 가장 오래된 %d개", report.Deleted, sealed-1)
	}
	if report.Deleted[0] != segs[0].BaseOffset {
		t.Errorf("처음 지운 것=%d, want 가장 오래된 %d", report.Deleted[0], segs[0].BaseOffset)
	}
	if report.HoldBytes > cfg.HoldMaxBytes {
		t.Errorf("보류 바이트 %d > 한도 %d", report.HoldBytes, cfg.HoldMaxBytes)
	}
	if got := w2.Metrics().HoldReleasedTotal[HoldReleaseKey{Consumer: "forward-2", Reason: holdReasonMaxBytes}]; got != uint64(sealed-1) {
		t.Errorf("hold.released_total{hold_max_bytes}=%d", got)
	}
}

// TestHoldConsumerPassedDeletesNormally: 보류 소비자가 지나가면 보류 해제 없이 지운다.
func TestHoldConsumerPassedDeletesNormally(t *testing.T) {
	env, w, segs := holdEnv(t, 6000)
	if err := SetConsumerOffset(env.cfg, "forward-3", segs[len(segs)-1].BaseOffset); err != nil {
		t.Fatalf("SetConsumerOffset: %v", err)
	}
	report, err := w.RunRetention()
	if err != nil {
		t.Fatalf("RunRetention: %v", err)
	}
	if len(report.Deleted) != len(segs)-1 || len(report.HoldReleased) != 0 {
		t.Fatalf("Deleted=%v HoldReleased=%v", report.Deleted, report.HoldReleased)
	}
}

// TestForceDeleteIgnoresHoldAndCountsUnstored: 가득 차면(G2) 수신은 계속하고 오래된 것부터 지운다. 저장 끝난 것이 먼저
// 지워지고, 미저장분을 지운 레코드 수·바이트를 지표로 남기며, 보류는 무시한다(이유 forced).
func TestForceDeleteIgnoresHoldAndCountsUnstored(t *testing.T) {
	env := newTestEnv(t)
	env.cfg.PrimaryMaxBytes = testSegmentBytes * 3
	env.cfg.SpillMaxBytes = testSegmentBytes * 2
	w := env.openWriter(t)
	if err := SetConsumerOffset(env.cfg, "forward-9", 0); err != nil {
		t.Fatalf("SetConsumerOffset: %v", err)
	}
	// store가 첫 2,000건까지만 저장했다.
	const stored = 2000
	writeRecords(t, w, stored)
	store := env.openReader(t, format.ConsumerStore, StartEarliest)
	readRecords(t, store, stored)
	if err := store.Commit(); err != nil {
		t.Fatalf("Commit: %v", err)
	}
	// 수신은 멈추지 않는다: 한도를 몇 배 넘게 써도 Append가 실패하지 않는다.
	writeRecords(t, w, 15000)
	if _, err := w.RunRetention(); err != nil {
		t.Fatalf("RunRetention: %v", err)
	}
	m := w.Metrics()
	if m.SegmentsForceDeletedTotal == 0 || m.SegmentsForceDeletedBytesTotal == 0 {
		t.Fatalf("강제 삭제가 없다: %+v", m)
	}
	earliest, err := EarliestOffset(env.cfg)
	if err != nil {
		t.Fatalf("EarliestOffset: %v", err)
	}
	// 미저장 유실 = 지운 구간 중 store가 지나가지 않은 것 = earliest − stored.
	if earliest <= stored || m.ForceDeletedUnconsumedRecordsTotal != earliest-stored {
		t.Errorf("미저장 유실 %d건, want earliest(%d) − stored(%d)", m.ForceDeletedUnconsumedRecordsTotal, earliest, stored)
	}
	if m.HoldReleasedTotal[HoldReleaseKey{Consumer: "forward-9", Reason: holdReasonForced}] == 0 {
		t.Errorf("보류 해제(forced) 지표가 없다: %v", m.HoldReleasedTotal)
	}
}

// TestSkipGapWhileReading: 읽는 도중 다음 세그먼트가 지워졌으면(realtime) 건너뛰고 잃은 구간을 한 번 알린다(§3.5 "읽는 도중").
// store(error)는 지금처럼 ErrOffsetOutOfRange로 멈춘다.
func TestSkipGapWhileReading(t *testing.T) {
	env := newTestEnv(t)
	env.cfg.PrimaryMaxBytes = testSegmentBytes * 100
	w := env.openWriter(t)
	writeRecords(t, w, 12000)
	segs, err := ListSegments(env.cfg)
	if err != nil || len(segs) < 4 {
		t.Fatalf("ListSegments = %d개, %v", len(segs), err)
	}
	first, second, third := segs[0].BaseOffset, segs[1].BaseOffset, segs[2].BaseOffset

	rt, err := OpenReader(env.cfg, ReaderConfig{Consumer: format.ConsumerRealtime, Start: StartEarliest})
	if err != nil {
		t.Fatalf("realtime OpenReader: %v", err)
	}
	t.Cleanup(func() { _ = rt.Close() })
	readRecords(t, rt, int(second-first)) // 첫 세그먼트를 끝까지 읽었다
	if err = rt.Commit(); err != nil {
		t.Fatalf("Commit: %v", err)
	}
	// 두 번째 세그먼트를 지운다(강제 삭제 흉내). 첫 세그먼트는 접두사 규칙상 먼저 지워져야 하므로 함께 지운다.
	for _, s := range segs[:2] {
		removeSegmentForTest(t, env, s)
	}

	_, err = nextWithin(rt, time.Second)
	gap, ok := AsGap(err)
	if !ok {
		t.Fatalf("Next = %v, want 잃은 구간", err)
	}
	if gap.FromOffset != second || gap.ToOffset != third || gap.RecordCount != third-second {
		t.Errorf("잃은 구간 %d~%d(%d건), want %d~%d", gap.FromOffset, gap.ToOffset, gap.RecordCount, second, third)
	}
	if gap.FromTimeUS == 0 || gap.ToTimeUS <= gap.FromTimeUS {
		t.Errorf("시각 from=%d to=%d. from은 커밋한 last_event_time, to는 다시 읽는 세그먼트의 첫 블록 시각이다", gap.FromTimeUS, gap.ToTimeUS)
	}
	ok, err = nextWithin(rt, time.Second)
	if !ok || err != nil || rt.Offset() != third {
		t.Fatalf("건너뛴 뒤 Next = (%v, %v) offset=%d, want %d", ok, err, rt.Offset(), third)
	}
	// reader는 스스로 커밋하지 않는다.
	if off, _, _ := ReadConsumerOffset(env.cfg, format.ConsumerRealtime); off.CommittedNextOffset != second {
		t.Errorf("커밋 위치=%d. reader가 건너뛴 위치를 스스로 커밋했다", off.CommittedNextOffset)
	}

	// store(error)는 건너뛰지 않는다.
	if err = SetConsumerOffsetUnchecked(env.cfg, format.ConsumerStore, second); err != nil {
		t.Fatalf("store offset: %v", err)
	}
	_, err = OpenReader(env.cfg, ReaderConfig{Consumer: format.ConsumerStore})
	if !errors.Is(err, ErrOffsetOutOfRange) {
		t.Fatalf("store OpenReader = %v, want ErrOffsetOutOfRange", err)
	}
	if _, isGap := AsGap(err); isGap {
		t.Error("store는 잃은 구간 알림이 아니라 오류여야 한다")
	}
}

// removeSegmentForTest는 세그먼트 .seg·.idx를 두 위치에서 지운다(강제 삭제 흉내).
func removeSegmentForTest(t *testing.T, env *testEnv, s SegmentView) {
	t.Helper()
	lay := newLayout(env.cfg)
	for _, loc := range []location{locationPrimary, locationSpill} {
		for _, p := range []string{lay.segmentPath(loc, s.BaseOffset), lay.indexPath(loc, s.BaseOffset)} {
			if err := os.Remove(p); err != nil && !errors.Is(err, os.ErrNotExist) {
				t.Fatalf("Remove(%s): %v", p, err)
			}
		}
	}
}

// SetConsumerOffsetUnchecked는 범위 검사 없이 offset 파일을 쓴다(범위 밖 상태를 만드는 테스트 전용).
func SetConsumerOffsetUnchecked(cfg Config, consumer string, offset uint64) error {
	cfg, err := cfg.prepared()
	if err != nil {
		return err
	}
	return (offsetStore{lay: newLayout(cfg)}).writeConsumer(consumer, format.ConsumerOffset{CommittedNextOffset: offset})
}

// reopenWriter는 old를 닫고 cfg로 다시 연다(한도만 바꿔 보려는 테스트용).
func reopenWriter(t *testing.T, old *StreamWriter, cfg Config) *StreamWriter {
	t.Helper()
	// env.openWriter가 등록한 Cleanup보다 먼저 닫는다. 두 번 닫아도 안전하다.
	if err := old.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}
	w, err := OpenWriter(cfg)
	if err != nil {
		t.Fatalf("OpenWriter: %v", err)
	}
	t.Cleanup(func() { _ = w.Close() })
	return w
}
