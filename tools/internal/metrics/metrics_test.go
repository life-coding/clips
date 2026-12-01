package metrics

import (
	"sync"
	"testing"
	"time"
)

func TestCountersConcurrent(t *testing.T) {
	var c Counters
	const workers, perWorker = 8, 1000
	var wg sync.WaitGroup
	for i := 0; i < workers; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for j := 0; j < perWorker; j++ {
				c.Add(1, 10)
				c.AddSendError()
			}
		}()
	}
	wg.Wait()
	if got := c.Events(); got != workers*perWorker {
		t.Errorf("건수가 %d다. %d를 기대했다", got, workers*perWorker)
	}
	if got := c.Bytes(); got != workers*perWorker*10 {
		t.Errorf("바이트가 %d다", got)
	}
	if got := c.SendErrors(); got != workers*perWorker {
		t.Errorf("실패가 %d다", got)
	}
	c.Reset()
	if c.Events() != 0 || c.Bytes() != 0 || c.SendErrors() != 0 {
		t.Error("Reset이 카운터를 비우지 않았다")
	}
}

// TestRateNeedsMinWindow는 너무 짧은 간격의 표본을 무시하는지 본다.
// 시계 해상도와 스케줄링 지터가 값에 그대로 섞이면 EPS가 튄다.
func TestRateNeedsMinWindow(t *testing.T) {
	var r Rate
	start := time.Now()
	r.Sample(0, start)
	r.Sample(100, start.Add(MinRateWindow/2))
	if _, ok := r.PerSecond(); ok {
		t.Error("최소 간격보다 짧은 표본이 반영됐다")
	}
	r.Sample(100, start.Add(2*time.Second))
	v, ok := r.PerSecond()
	if !ok {
		t.Fatal("EPS를 알 수 있어야 한다")
	}
	if v < 49 || v > 51 {
		t.Errorf("EPS가 %v다. 50 근처를 기대했다", v)
	}
}

// TestRateHandlesCounterReset은 카운터가 되돌아갈 때(새 실행) 기준점을
// 다시 잡는지 본다. 그러지 않으면 음수 EPS가 나온다.
func TestRateHandlesCounterReset(t *testing.T) {
	var r Rate
	start := time.Now()
	r.Sample(0, start)
	r.Sample(1000, start.Add(time.Second))
	if _, ok := r.PerSecond(); !ok {
		t.Fatal("EPS를 알 수 있어야 한다")
	}
	r.Sample(0, start.Add(2*time.Second)) // 새 실행
	if _, ok := r.PerSecond(); ok {
		t.Error("카운터가 되돌아간 뒤에는 EPS를 모르는 상태여야 한다")
	}
}

func TestRateReset(t *testing.T) {
	var r Rate
	start := time.Now()
	r.Sample(0, start)
	r.Sample(100, start.Add(time.Second))
	r.Reset()
	if _, ok := r.PerSecond(); ok {
		t.Error("Reset 뒤에는 EPS를 모르는 상태여야 한다")
	}
}

func TestHistogramQuantiles(t *testing.T) {
	h := NewHistogram()
	// 1ms가 90건, 100ms가 10건. p50은 1ms 근처, p99는 100ms 근처여야 한다.
	for i := 0; i < 90; i++ {
		h.Observe(time.Millisecond)
	}
	for i := 0; i < 10; i++ {
		h.Observe(100 * time.Millisecond)
	}
	s := h.Snapshot()
	if s.Count != 100 {
		t.Fatalf("표본이 %d개다", s.Count)
	}
	if s.P50 < 900*time.Microsecond || s.P50 > 1100*time.Microsecond {
		t.Errorf("p50이 %v다. 1ms 근처를 기대했다", s.P50)
	}
	if s.P99 < 90*time.Millisecond || s.P99 > 110*time.Millisecond {
		t.Errorf("p99가 %v다. 100ms 근처를 기대했다", s.P99)
	}
	if s.Min != time.Millisecond {
		t.Errorf("최소가 %v다", s.Min)
	}
	if s.Max != 100*time.Millisecond {
		t.Errorf("최대가 %v다", s.Max)
	}
}

// TestHistogramResolution은 구간 분해능이 6% 안쪽인지 본다.
// 주석에 적은 보장을 실제로 지키는지 확인한다.
func TestHistogramResolution(t *testing.T) {
	for _, d := range []time.Duration{
		100 * time.Microsecond, time.Millisecond, 50 * time.Millisecond,
		time.Second, 10 * time.Second,
	} {
		h := NewHistogram()
		for i := 0; i < 100; i++ {
			h.Observe(d)
		}
		got := h.Snapshot().P50
		ratio := float64(got) / float64(d)
		if ratio < 1.0 || ratio > 1.07 {
			t.Errorf("%v의 p50이 %v다 (비율 %.3f). 1.00~1.07을 기대했다", d, got, ratio)
		}
	}
}

func TestHistogramEmpty(t *testing.T) {
	h := NewHistogram()
	s := h.Snapshot()
	if s.Count != 0 {
		t.Errorf("빈 히스토그램의 표본이 %d개다", s.Count)
	}
}

// TestHistogramIgnoresNegative는 시계가 어긋난 표본을 버리는지 본다.
// loggen과 logsink가 다른 머신에 있으면 음수 지연이 나올 수 있다.
func TestHistogramIgnoresNegative(t *testing.T) {
	h := NewHistogram()
	h.Observe(-time.Second)
	if h.Count() != 0 {
		t.Error("음수 지연이 들어갔다")
	}
}

func TestHistogramConcurrent(t *testing.T) {
	h := NewHistogram()
	var wg sync.WaitGroup
	for i := 0; i < 8; i++ {
		wg.Add(1)
		go func(n int) {
			defer wg.Done()
			for j := 0; j < 500; j++ {
				h.Observe(time.Duration(n+1) * time.Millisecond)
			}
		}(i)
	}
	wg.Wait()
	if got := h.Snapshot().Count; got != 4000 {
		t.Errorf("표본이 %d개다. 4000을 기대했다", got)
	}
}

func TestBucketIndexMonotonic(t *testing.T) {
	prev := -1
	for _, us := range []int64{0, 1, 15, 16, 31, 32, 1000, 1 << 20, 1 << 30} {
		got := bucketIndex(us)
		if got < prev {
			t.Errorf("%d의 구간이 %d로 줄었다 (앞은 %d)", us, got, prev)
		}
		if got < 0 || got >= bucketCount {
			t.Fatalf("%d의 구간이 %d다. 0~%d이어야 한다", us, got, bucketCount-1)
		}
		prev = got
	}
}

func TestSortedKeys(t *testing.T) {
	got := SortedKeys(map[string]int{"b": 1, "a": 2, "c": 3})
	want := []string{"a", "b", "c"}
	for i := range want {
		if got[i] != want[i] {
			t.Errorf("%v가 나왔다. %v를 기대했다", got, want)
			return
		}
	}
}
