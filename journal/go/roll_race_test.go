package journal

import (
	"testing"

	"github.com/life-coding/clips/journal/go/format"
)

// TestReaderFollowsRollItMissedInHead는 reader가 보지 못한 사이에 writer가 이 세그먼트에 블록을
// 더 쓰고 seal한 뒤 다음 세그먼트로 head를 옮겨도 reader가 남은 레코드를 읽고 넘어가는지 본다.
//
// I1 D1 측정에서 고부하로 세그먼트가 몇 초마다 넘어가자 store 소비자가 2만 건에서 조용히 멈췄다:
// reader는 마지막으로 본 data_end 자리에서 꼬리를 찾았는데 거기는 꼬리가 아니라 블록이었고,
// head는 다시는 그 세그먼트를 가리키지 않았다.
func TestReaderFollowsRollItMissedInHead(t *testing.T) {
	env := newTestEnv(t)
	w := env.openWriter(t)
	r := env.openReader(t, format.ConsumerStore, StartEarliest)

	writeRecords(t, w, 5)
	readRecords(t, r, 5) // reader는 세그먼트 0의 data_end에 닿아 있다

	// reader가 head를 보지 않는 동안: 블록 추가 → seal → 다음 세그먼트에 쓰기.
	writeRecords(t, w, 5)
	if err := w.Rotate(); err != nil {
		t.Fatalf("Rotate: %v", err)
	}
	writeRecords(t, w, 5)

	got := readRecords(t, r, 10)
	for i, off := range got {
		if off != uint64(5+i) {
			t.Fatalf("%d번째 offset %d, 기대 %d", i, off, 5+i)
		}
	}
	if n := env.warns.countContaining("꼬리를 찾을 수 없다"); n != 0 {
		t.Fatalf("꼬리 못 찾음 경고 %d건", n)
	}
}
