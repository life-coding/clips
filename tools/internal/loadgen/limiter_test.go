package loadgen

import (
	"context"
	"testing"
	"time"
)

// 타이머가 늦게 깨어 일정보다 50ms 뒤처진 상황: 버스트 0은 그 빚을 용서하고(목표 미달),
// 자동 버스트는 빚을 남겨 다음 배치를 기다리지 않고 보내 따라잡는다.
func TestLimiterBurstModes(t *testing.T) {
	const lag = 50 * time.Millisecond
	run := func(burst int64) time.Duration {
		var l limiter
		l.setRate(1000, burst) // 이벤트당 1ms
		l.next = time.Now().Add(-lag)
		start := time.Now()
		if err := l.reserve(context.Background(), 10); err != nil {
			t.Fatal(err)
		}
		// 예약 뒤 next가 지금보다 얼마나 앞(+)인지: 빚을 용서하면 +10ms, 남기면 약 -40ms
		return l.next.Sub(start)
	}
	if got := run(0); got < 9*time.Millisecond {
		t.Fatalf("버스트 0: 빚을 용서해야 한다(옛 동작), next-지금=%v", got)
	}
	if got := run(BurstAuto); got > -30*time.Millisecond {
		t.Fatalf("자동 버스트: 50ms 빚을 남겨야 한다, next-지금=%v", got)
	}
	var l limiter
	l.setRate(1000, BurstAuto)
	if l.burst != autoBurstWindow {
		t.Fatalf("자동 버스트 폭 %v", l.burst)
	}
}
