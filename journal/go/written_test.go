// written(쓰인 위치) 공개와 read_limit=written 읽기 (C9 할 일 1).
// 기준: spec/journal/segment-format.md §8.2 · spec/journal/streams.md §2.1 (S23, AL-D19)
package journal

import (
	"context"
	"errors"
	"os"
	"testing"
	"time"

	"github.com/life-coding/clips/journal/go/format"
)

// nextWithin은 Next를 상한 안에서 부른다.
func nextWithin(r *StreamReader, within time.Duration) (bool, error) {
	ctx, cancel := context.WithTimeout(context.Background(), within)
	defer cancel()
	return r.Next(ctx)
}

// TestWrittenVisibleWhileFsyncStalled는 C9 완료 기준이다: realtime이 written으로 읽을 때 fsync 지연과 무관하게 레코드를 본다.
//
// syncHook으로 fsync를 **막는다**(durable 모드에서 fsync가 1초~33초 멈춘 기록을 흉내). 그동안:
//   - head는 움직이지 않으므로 store(head)는 새 레코드를 못 본다.
//   - realtime(written)은 본다. commit이 fsync에 막혀 있어도 flushLoop가 덜 찬 블록을 내보내고 written을 공개한다.
func TestWrittenVisibleWhileFsyncStalled(t *testing.T) {
	gate := newSyncGate(t)
	env := slowSyncEnv(t)
	env.cfg.Mode, env.cfg.SpillRoot = ModeDurable, ""
	w := env.openWriter(t)
	t.Cleanup(gate.open) // writer Close보다 먼저 sync를 푼다

	realtime, err := OpenReader(env.cfg, ReaderConfig{Consumer: format.ConsumerRealtime, Start: StartEarliest})
	if err != nil {
		t.Fatalf("realtime OpenReader: %v", err)
	}
	t.Cleanup(func() { _ = realtime.Close() })
	store := env.openReader(t, format.ConsumerStore, StartEarliest)

	gate.blocking.Store(true)
	// 첫 묶음: group commit이 이것을 내보내고 fsync에서 막힌다.
	for i := 0; i < 5; i++ {
		if _, err := w.Append(makeRecord(i)); err != nil {
			t.Fatalf("Append: %v", err)
		}
	}
	waitUntil(t, "commit이 fsync에서 막힘", func() bool { return gate.entered.Load() > 0 })

	// 둘째 묶음: commit이 막혀 있는 동안 들어온 덜 찬 블록. flushLoop만 내보낼 수 있다.
	for i := 5; i < 10; i++ {
		if _, err := w.Append(makeRecord(i)); err != nil {
			t.Fatalf("Append: %v", err)
		}
	}
	for i := 0; i < 10; i++ {
		ok, err := nextWithin(realtime, 5*time.Second)
		if err != nil || !ok {
			t.Fatalf("realtime %d번째 Next = (%v, %v). fsync가 막혀도 written까지는 보여야 한다", i, ok, err)
		}
		if realtime.Offset() != uint64(i) {
			t.Fatalf("realtime offset=%d, want %d", realtime.Offset(), i)
		}
	}
	if head, _ := realtime.HeadNextOffset(); head != 0 {
		t.Fatalf("head=%d. fsync가 막혀 있는데 head가 움직였다 — 시험이 fsync를 막지 못했다", head)
	}
	if ok, err := nextWithin(store, 100*time.Millisecond); ok || !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("store Next = (%v, %v). head 모드는 지속되기 전 레코드를 보면 안 된다", ok, err)
	}

	gate.open()
	readRecords(t, store, 10)
}

// TestWrittenAheadOfHeadIsTentative는 written이 head보다 앞서 가리키는 구간의 블록이 검사를 통과하지 못할 때(장애 전 옛
// written이 사라진 블록을 가리킨다) 손상이 아니라 "아직 안 보임"으로 다루는지 본다(segment-format.md §8.2 쓰인 구간의 검증).
func TestWrittenAheadOfHeadIsTentative(t *testing.T) {
	env := newTestEnv(t)
	w := env.openWriter(t)
	writeRecords(t, w, 20)
	if err := w.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}
	lay := newLayout(env.cfg)
	head, _, err := (offsetStore{lay: lay}).readHead()
	if err != nil {
		t.Fatalf("readHead: %v", err)
	}
	// head 뒤 0으로 채운 영역(쓰이지 않은 자리)을 written이 가리키게 한다.
	ahead := head
	ahead.NextOffset += 50
	ahead.DataEnd += 4096
	writeWrittenForTest(t, lay, ahead)

	r, err := OpenReader(env.cfg, ReaderConfig{Consumer: format.ConsumerRealtime, Start: StartEarliest})
	if err != nil {
		t.Fatalf("OpenReader: %v", err)
	}
	t.Cleanup(func() { _ = r.Close() })
	readRecords(t, r, 20)
	ok, err := nextWithin(r, 150*time.Millisecond)
	if ok || !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("Next = (%v, %v). 아직 안 보이는 구간은 기다려야 한다(오류도 레코드도 아니다)", ok, err)
	}
	if r.SkippedRecords() != 0 {
		t.Errorf("건너뛴 레코드 %d건. 쓰인 구간의 검사 실패는 손상이 아니다", r.SkippedRecords())
	}

	// writer가 다시 열면 written을 복구된 head로 덮어쓰고(§6 8번) 새 레코드를 그 자리에 쓴다. reader는 그것을 읽는다.
	w2 := env.openWriter(t)
	writeRecords(t, w2, 5)
	got := readRecords(t, r, 5)
	if got[0] != head.NextOffset {
		t.Errorf("다시 연 뒤 첫 offset=%d, want %d", got[0], head.NextOffset)
	}
}

// TestWrittenTornOrMissingFallsBackToHead는 written이 깨졌거나(찢어진 읽기) 없으면 head로 물러서는지 본다(§8.2).
func TestWrittenTornOrMissingFallsBackToHead(t *testing.T) {
	for _, tc := range []struct {
		name   string
		mangle func(t *testing.T, path string)
	}{
		{"CRC가 틀림", func(t *testing.T, path string) {
			raw, err := os.ReadFile(path) //nolint:gosec // 테스트 임시 디렉터리
			if err != nil {
				t.Fatal(err)
			}
			raw[20] ^= 0xff // next_offset 한 바이트
			if err := os.WriteFile(path, raw, 0o600); err != nil {
				t.Fatal(err)
			}
		}},
		{"없음", func(t *testing.T, path string) {
			if err := os.Remove(path); err != nil {
				t.Fatal(err)
			}
		}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			env := newTestEnv(t)
			w := env.openWriter(t)
			writeRecords(t, w, 30)
			if err := w.Close(); err != nil {
				t.Fatalf("Close: %v", err)
			}
			tc.mangle(t, newLayout(env.cfg).writtenPath())
			r, err := OpenReader(env.cfg, ReaderConfig{Consumer: format.ConsumerRealtime, Start: StartEarliest})
			if err != nil {
				t.Fatalf("OpenReader: %v", err)
			}
			t.Cleanup(func() { _ = r.Close() })
			readRecords(t, r, 30)
			if ok, err := nextWithin(r, 100*time.Millisecond); ok || !errors.Is(err, context.DeadlineExceeded) {
				t.Fatalf("Next = (%v, %v), want 기다림", ok, err)
			}
		})
	}
}

// TestWrittenResetOnOpen은 writer가 열 때 written을 복구된 head로 덮어쓰는지 본다(segment-format.md §6 8번).
func TestWrittenResetOnOpen(t *testing.T) {
	env := newTestEnv(t)
	w := env.openWriter(t)
	writeRecords(t, w, 10)
	if err := w.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}
	lay := newLayout(env.cfg)
	store := offsetStore{lay: lay}
	head, _, _ := store.readHead()
	stale := head
	stale.NextOffset += 1000
	writeWrittenForTest(t, lay, stale)

	env.openWriter(t)
	got, found, err := store.readWritten()
	if err != nil || !found {
		t.Fatalf("readWritten = %v, %v", found, err)
	}
	if got.NextOffset != head.NextOffset || got.DataEnd != head.DataEnd || got.SegmentBaseOffset != head.SegmentBaseOffset {
		t.Errorf("written=%+v, want head 위치 %+v", got, head)
	}
}

// TestReaderOptionsByConsumerName은 read_limit·on_out_of_range의 소비자별 기본값과 이름 검사를 본다(streams.md §2.1·§3.5).
func TestReaderOptionsByConsumerName(t *testing.T) {
	cases := []struct {
		consumer  string
		limit     ReadLimit
		oor       OutOfRange
		wantLimit ReadLimit
		wantOOR   OutOfRange
		wantErr   bool
	}{
		{consumer: "realtime", wantLimit: ReadLimitWritten, wantOOR: OutOfRangeSkip},
		{consumer: "realtime", limit: ReadLimitHead, oor: OutOfRangeError, wantLimit: ReadLimitHead, wantOOR: OutOfRangeError},
		{consumer: "forward-7", wantLimit: ReadLimitHead, wantOOR: OutOfRangeSkip},
		{consumer: "store", wantLimit: ReadLimitHead, wantOOR: OutOfRangeError},
		{consumer: "archive", wantLimit: ReadLimitHead, wantOOR: OutOfRangeError},
		{consumer: "store", limit: ReadLimitWritten, wantErr: true},
		{consumer: "forward-7", limit: ReadLimitWritten, wantErr: true},
		{consumer: "store", oor: OutOfRangeSkip, wantErr: true},
		{consumer: "archive", oor: OutOfRangeSkip, wantErr: true},
		{consumer: "store", limit: "fsync", wantErr: true},
	}
	for _, tc := range cases {
		limit, oor, err := resolveReaderOptions(ReaderConfig{Consumer: tc.consumer, ReadLimit: tc.limit, OnOutOfRange: tc.oor})
		if tc.wantErr {
			if err == nil {
				t.Errorf("%s(%q,%q): 거부해야 한다", tc.consumer, tc.limit, tc.oor)
			}
			continue
		}
		if err != nil || limit != tc.wantLimit || oor != tc.wantOOR {
			t.Errorf("%s(%q,%q) = %q, %q, %v; want %q, %q", tc.consumer, tc.limit, tc.oor, limit, oor, err, tc.wantLimit, tc.wantOOR)
		}
	}
	// OpenReader도 같은 검사를 한다.
	env := newTestEnv(t)
	env.openWriter(t)
	if _, err := OpenReader(env.cfg, ReaderConfig{Consumer: "store", ReadLimit: ReadLimitWritten}); err == nil {
		t.Error("OpenReader(store, written)를 거부해야 한다")
	}
}

// writeWrittenForTest는 written 파일을 직접 쓴다(장애 전 옛 값 흉내).
func writeWrittenForTest(t *testing.T, lay layout, h format.Head) {
	t.Helper()
	var buf [format.HeadLen]byte
	if err := h.MarshalWritten(buf[:]); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(lay.writtenPath(), buf[:], 0o600); err != nil {
		t.Fatal(err)
	}
}
