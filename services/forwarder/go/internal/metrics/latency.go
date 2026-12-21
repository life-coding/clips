package metrics

import "sync/atomic"

// latencyBoundsMs는 수신 → 송신 지연 분위수용 버킷 경계(ms)다. FW-N6 목표 5초 근처를 촘촘히 둔다.
// 정확한 값보다 "목표를 지키나"를 보는 지표라 버킷 경계로 반올림한 값을 낸다.
var latencyBoundsMs = [...]float64{1, 2, 5, 10, 20, 50, 100, 200, 500, 1000, 2000, 3000, 4000, 5000, 7500,
	10000, 20000, 30000, 60000, 120000, 300000, 600000, 1800000, 3600000}

// Latency는 지연 막대그래프다. Observe는 여러 고루틴에서 불러도 안전하고 할당하지 않는다.
type Latency struct {
	buckets [len(latencyBoundsMs) + 1]atomic.Uint64
	prev    [len(latencyBoundsMs) + 1]uint64 // P95Window만 쓴다(수집 고루틴 하나)
}

// Observe는 지연 하나(ms)를 센다. 음수(장비·수신 시계 차이)는 0으로 본다.
func (l *Latency) Observe(ms float64) {
	i := 0
	for i < len(latencyBoundsMs) && ms > latencyBoundsMs[i] {
		i++
	}
	l.buckets[i].Add(1)
}

// P95Window는 지난 호출 뒤로 센 것의 p95(ms, 버킷 위 경계)다. 센 것이 없으면 nil.
// 동시성: 수집 고루틴 하나에서만 부른다.
func (l *Latency) P95Window() *float64 {
	var delta [len(latencyBoundsMs) + 1]uint64
	var total uint64
	for i := range l.buckets {
		cur := l.buckets[i].Load()
		delta[i] = cur - l.prev[i]
		l.prev[i] = cur
		total += delta[i]
	}
	if total == 0 {
		return nil
	}
	want := (total*95 + 99) / 100
	var seen uint64
	for i, d := range delta {
		seen += d
		if seen >= want {
			v := latencyBoundsMs[len(latencyBoundsMs)-1]
			if i < len(latencyBoundsMs) {
				v = latencyBoundsMs[i]
			}
			return &v
		}
	}
	return nil
}
