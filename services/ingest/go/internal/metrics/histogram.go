package metrics

import (
	"math/bits"
	"sync/atomic"
	"time"
)

// histogramBuckets는 마이크로초 기준 2의 거듭제곱 칸 수다. 마지막 칸은 2^39µs(약 6일) 이상.
const histogramBuckets = 40

// histogram은 잠금 없는 지연 분포다. 데이터 경로는 observe만 부르고(원자 덧셈 하나),
// 분위수는 Run이 직전 스냅샷과의 차이로 계산한다. 칸 경계가 2배씩이라 p99는 실제 값의
// 2배 안쪽 상한이다 — 단계 지연의 크기를 보는 용도이고 정밀 측정은 I1이 한다.
type histogram struct {
	counts [histogramBuckets]atomic.Uint64
	prev   [histogramBuckets]uint64
}

func (h *histogram) observe(d time.Duration) {
	us := d.Microseconds()
	if us < 1 {
		us = 1
	}
	b := bits.Len64(uint64(us)) - 1
	if b >= histogramBuckets {
		b = histogramBuckets - 1
	}
	h.counts[b].Add(1)
}

// windowP99ms는 직전 호출 이후 기록된 값의 p99(칸 상한, ms)다. 기록이 없으면 nil.
// Run 고루틴에서만 부른다.
func (h *histogram) windowP99ms() *float64 {
	var delta [histogramBuckets]uint64
	var total uint64
	for i := range h.counts {
		c := h.counts[i].Load()
		delta[i] = c - h.prev[i]
		h.prev[i] = c
		total += delta[i]
	}
	if total == 0 {
		return nil
	}
	target := (total*99 + 99) / 100
	var seen uint64
	for i, c := range delta {
		seen += c
		if seen >= target {
			upperUS := float64(uint64(1) << (i + 1))
			return f64p(upperUS / 1000)
		}
	}
	return nil
}
