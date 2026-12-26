package journal

import (
	"errors"
	"sync/atomic"
	"testing"

	"github.com/life-coding/clips/journal/go/format"
)

// failingSpace는 fail이 켜지면 사용량을 읽지 못하는 공간 원천이다. 블록 내보내기를 원하는 순간에 실패시키려고 쓴다.
type failingSpace struct {
	inner spaceSource
	fail  atomic.Bool
}

var errTestSpace = errors.New("시험: 공간을 읽을 수 없다")

func (s *failingSpace) usage() (int64, int64, error) {
	if s.fail.Load() {
		return 0, 0, errTestSpace
	}
	return s.inner.usage()
}

func (s *failingSpace) describe() string { return "시험 공간" }

// TestAppendReturnsOffsetWhenTrailingFlushFails는 레코드를 블록에 넣은 **뒤** 이어진 블록 내보내기가 실패해도 Append가 그
// 레코드의 offset을 성공으로 돌려주는지 본다. 레코드는 블록 버퍼에 남아 다음 내보내기에 들어가므로, 오류를 돌려주면 호출자가
// 다시 넣어 같은 레코드가 두 offset으로 두 번 저장된다(Writer.Append 계약: 오류면 offset을 받지 않은 것이다).
// 실패는 다음 호출(append·commit)이 다시 내보내다 보고한다.
func TestAppendReturnsOffsetWhenTrailingFlushFails(t *testing.T) {
	env := newTestEnv(t)
	env.cfg.Compression = format.CompressionNone
	w := env.openWriter(t)
	space := &failingSpace{inner: w.primarySpace}
	w.mu.Lock()
	w.primarySpace = space
	w.mu.Unlock()

	// 프레임 8192바이트 × 8 = 64KiB(목표 블록 크기). 8번째 레코드가 블록을 정확히 채워 넣은 뒤 내보내기를 부른다.
	rec := make([]byte, 8192-format.RecordFrameLen)
	perBlock := testBlockBytes / 8192
	for i := 0; i < perBlock-1; i++ {
		if _, err := w.AppendRaw(rec, int64(i)); err != nil {
			t.Fatalf("AppendRaw(%d): %v", i, err)
		}
	}
	space.fail.Store(true)
	off, err := w.AppendRaw(rec, int64(perBlock-1))
	if err != nil {
		t.Fatalf("넣은 뒤의 내보내기 실패를 오류로 돌려줬다: %v (호출자가 다시 넣으면 중복된다)", err)
	}
	if off != uint64(perBlock-1) || w.NextOffset() != uint64(perBlock) {
		t.Fatalf("offset %d, NextOffset %d, 기대 %d·%d", off, w.NextOffset(), perBlock-1, perBlock)
	}
	// 다음 append는 먼저 내보내기를 다시 하다 실패한다. 이때는 offset을 주지 않는다.
	if _, err := w.AppendRaw(rec, 99); !errors.Is(err, errTestSpace) {
		t.Fatalf("다음 AppendRaw 오류 = %v, 기대 공간 오류", err)
	}
	if err := w.Commit(); !errors.Is(err, errTestSpace) {
		t.Fatalf("Commit 오류 = %v, 기대 공간 오류", err)
	}
	if w.NextOffset() != uint64(perBlock) {
		t.Fatalf("실패한 append가 offset을 받았다: NextOffset %d", w.NextOffset())
	}

	space.fail.Store(false)
	if err := w.Commit(); err != nil {
		t.Fatalf("Commit: %v", err)
	}
	r := env.openReader(t, format.ConsumerStore, StartEarliest)
	got := readRecords(t, r, perBlock)
	for i, o := range got {
		if o != uint64(i) {
			t.Fatalf("읽은 offset %v", got)
		}
	}
	if head := readHeadForTest(t, env); head.NextOffset != uint64(perBlock) {
		t.Fatalf("head next_offset %d, 기대 %d", head.NextOffset, perBlock)
	}
}
