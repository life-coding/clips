package metrics

import (
	"context"
	"sync"
	"testing"
	"time"
)

// TestRefreshConcurrent는 Run의 주기 계산과 Refresh가 겹쳐도 안전한지 본다(-race로 돌린다).
func TestRefreshConcurrent(t *testing.T) {
	r := New(1, []uint32{2101}, []string{"traffic_allow"}, func(uint32) string { return "" }, time.Millisecond)
	ctx, cancel := context.WithCancel(context.Background())
	var wg sync.WaitGroup
	wg.Add(1)
	go func() { defer wg.Done(); r.Run(ctx) }()
	for i := 0; i < 50; i++ {
		r.Parse.Events.Add(1)
		r.Parse.Observe(time.Duration(i) * time.Microsecond)
		r.Refresh()
	}
	cancel()
	wg.Wait()
	if len(r.Snapshot()) == 0 {
		t.Fatal("스냅샷이 없다")
	}
}
