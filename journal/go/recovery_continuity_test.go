package journal

import (
	"os"
	"testing"

	"github.com/life-coding/clips/journal/go/format"
)

// TestRecoveryCutsAtDiscontinuousFirstOffset은 복구 스캔이 블록 first_offset이 앞 블록의 끝과 이어지지 않으면 거기를 손상으로
// 보고 끊는지 본다(segment-format.md §6 3번). 꼬리를 잘라 이어 쓴 뒤 다시 죽으면 잘라낸 뒤의 옛 블록이 온전한 채로 다시 보일 수
// 있다. 그것을 받아들이면 offset이 겹치거나 빈다.
func TestRecoveryCutsAtDiscontinuousFirstOffset(t *testing.T) {
	env := newTestEnv(t)
	w, err := OpenWriter(env.cfg)
	if err != nil {
		t.Fatalf("OpenWriter: %v", err)
	}
	writeRecords(t, w, 4)
	writeRecords(t, w, 4)
	if err := w.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}
	lay := newLayout(env.cfg)
	segments, err := lay.listSegments()
	if err != nil {
		t.Fatalf("listSegments: %v", err)
	}
	index, err := readIndex(segments[0].indexPath, segments[0].baseOffset)
	if err != nil || len(index.entries) != 2 {
		t.Fatalf("색인 %v, %v", index, err)
	}
	// 두 번째 블록의 first_offset을 100으로 바꾼다. 헤더 CRC는 맞춘다 — 블록 자체는 온전해 보인다.
	rewriteBlockFirstOffset(t, segments[0].path, int64(index.entries[1].FilePos), 100)

	w = env.openWriter(t)
	if got := w.NextOffset(); got != 4 {
		t.Fatalf("복구된 next_offset %d, 기대 4(이어지지 않는 블록에서 끊는다)", got)
	}
	if env.warns.countContaining("손상") == 0 {
		t.Fatalf("손상 경고가 없다: %v", env.warns.warnings())
	}
}

// TestRecoveryRefusesBaseOffsetNotMatchingName은 세그먼트 헤더의 base_offset이 파일 이름과 다르면 writer가 열기를 거부하는지
// 본다(segment-format.md §6 3번). 이어 쓸 offset을 정할 수 없다.
func TestRecoveryRefusesBaseOffsetNotMatchingName(t *testing.T) {
	env := newTestEnv(t)
	w, err := OpenWriter(env.cfg)
	if err != nil {
		t.Fatalf("OpenWriter: %v", err)
	}
	writeRecords(t, w, 4)
	if err := w.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}
	lay := newLayout(env.cfg)
	segments, err := lay.listSegments()
	if err != nil {
		t.Fatalf("listSegments: %v", err)
	}
	if err := os.Rename(segments[0].path, lay.segmentPath(locationPrimary, 7)); err != nil {
		t.Fatalf("Rename: %v", err)
	}
	if err := os.Remove(segments[0].indexPath); err != nil {
		t.Fatalf("Remove: %v", err)
	}
	if w, err := OpenWriter(env.cfg); err == nil {
		_ = w.Close() //nolint:errcheck // 시험 실패 정리
		t.Fatal("base_offset이 파일 이름과 다른 세그먼트로 writer가 열렸다")
	}
}

func rewriteBlockFirstOffset(t *testing.T, path string, pos int64, first uint64) {
	t.Helper()
	file, err := openFile(path, os.O_RDWR, 0)
	if err != nil {
		t.Fatalf("열기: %v", err)
	}
	defer func() {
		if err := file.Close(); err != nil {
			t.Errorf("Close: %v", err)
		}
	}()
	buf := make([]byte, format.BlockHeaderLen)
	if _, err := readFullAt(file, buf, pos); err != nil {
		t.Fatalf("읽기: %v", err)
	}
	var header format.BlockHeader
	if err := header.Unmarshal(buf); err != nil {
		t.Fatalf("해석: %v", err)
	}
	header.FirstOffset = first
	if err := header.Marshal(buf); err != nil {
		t.Fatalf("인코딩: %v", err)
	}
	if _, err := file.WriteAt(buf, pos); err != nil {
		t.Fatalf("쓰기: %v", err)
	}
}
