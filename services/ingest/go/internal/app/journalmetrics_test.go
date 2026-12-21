// Journal 보류 해제 지표의 계약 모양 테스트 (ops-metrics.yaml JournalStream.hold_released, S29 — 작업 H33).
package app

import (
	"fmt"
	"testing"

	journal "github.com/life-coding/clips/journal/go"
)

// TestHoldReleasesSortedAndCapped는 소비자·이유 순으로 정렬하고 계약 상한(256)에서 자르는지 본다.
func TestHoldReleasesSortedAndCapped(t *testing.T) {
	got := holdReleases(map[journal.HoldReleaseKey]uint64{
		{Consumer: "forward-2", Reason: "hold_max_bytes"}: 1,
		{Consumer: "forward-1", Reason: "hold_max_bytes"}: 2,
		{Consumer: "forward-1", Reason: "hold_max_age"}:   3,
	})
	want := []string{"forward-1/hold_max_age=3", "forward-1/hold_max_bytes=2", "forward-2/hold_max_bytes=1"}
	if len(got) != len(want) {
		t.Fatalf("got %+v", got)
	}
	for i, r := range got {
		if s := fmt.Sprintf("%s/%s=%d", r.Consumer, r.Reason, r.Total); s != want[i] {
			t.Errorf("[%d] = %s, 기대 %s", i, s, want[i])
		}
	}

	many := make(map[journal.HoldReleaseKey]uint64, maxHoldReleases+10)
	for i := range maxHoldReleases + 10 {
		many[journal.HoldReleaseKey{Consumer: fmt.Sprintf("forward-%03d", i), Reason: "forced"}] = 1
	}
	if n := len(holdReleases(many)); n != maxHoldReleases {
		t.Errorf("상한 %d을 넘었다: %d", maxHoldReleases, n)
	}
	if got := holdReleases(nil); got == nil || len(got) != 0 {
		t.Errorf("없으면 빈 배열이어야 한다: %v", got)
	}
}
