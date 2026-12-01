// Package metrics는 도구들이 함께 쓰는 측정값 그릇이다.
//
// "모른다"와 0을 섞지 않는다 (spec/openapi/common.yaml §6). 그래서 값을 꺼내는
// 함수는 (값, 유효 여부)를 함께 돌려준다.
package metrics

import (
	"math/bits"
	"sort"
	"sync"
	"sync/atomic"
	"time"
)

// Counters는 전송 경로의 누적 카운터다.
//
// 워커 여러 개가 동시에 더한다. 모든 메서드는 스레드 안전하다.
type Counters struct {
	events     atomic.Int64
	bytes      atomic.Int64
	sendErrors atomic.Int64
}

// Add는 배치 하나의 결과를 더한다.
func (c *Counters) Add(events int, bytes int64) {
	c.events.Add(int64(events))
	c.bytes.Add(bytes)
}

// AddSendError는 전송 실패 한 건을 센다.
func (c *Counters) AddSendError() { c.sendErrors.Add(1) }

func (c *Counters) Events() int64     { return c.events.Load() }
func (c *Counters) Bytes() int64      { return c.bytes.Load() }
func (c *Counters) SendErrors() int64 { return c.sendErrors.Load() }

// Reset은 카운터를 0으로 되돌린다. 실행을 새로 시작할 때만 부른다.
func (c *Counters) Reset() {
	c.events.Store(0)
	c.bytes.Store(0)
	c.sendErrors.Store(0)
}

// Rate는 누적 카운터의 최근 변화율(초당)을 센다.
//
// 표본이 두 개 모이기 전에는 유효하지 않다 — 그때 0을 돌려주면 화면이 "부하가
// 없다"고 잘못 보여준다 (spec/openapi/ops-metrics.yaml §지표 수집 상태).
// 모든 메서드는 스레드 안전하다.
type Rate struct {
	mu        sync.Mutex
	lastAt    time.Time
	lastTotal int64
	perSecond float64
	valid     bool
}

// MinRateWindow는 변화율을 계산할 최소 간격이다. 더 짧으면 시계 해상도와
// 스케줄링 지터가 값에 그대로 섞인다.
const MinRateWindow = 500 * time.Millisecond

// Sample은 누적값 하나를 넣는다. 감시 goroutine이 주기적으로 부른다.
func (r *Rate) Sample(total int64, now time.Time) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.lastAt.IsZero() {
		r.lastAt, r.lastTotal = now, total
		return
	}
	elapsed := now.Sub(r.lastAt)
	if elapsed < MinRateWindow {
		return
	}
	delta := total - r.lastTotal
	if delta < 0 {
		// 카운터가 되돌아갔다 = 실행이 새로 시작됐다. 기준점을 다시 잡는다.
		r.lastAt, r.lastTotal, r.valid = now, total, false
		return
	}
	r.perSecond = float64(delta) / elapsed.Seconds()
	r.lastAt, r.lastTotal, r.valid = now, total, true
}

// PerSecond는 최근 변화율을 돌려준다. 두 번째 값이 false면 아직 모른다.
func (r *Rate) PerSecond() (float64, bool) {
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.perSecond, r.valid
}

// Reset은 기준점을 지운다.
func (r *Rate) Reset() {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.lastAt, r.lastTotal, r.perSecond, r.valid = time.Time{}, 0, 0, false
}

// 히스토그램 모양. 지수 구간(bucketGroups)마다 선형으로 쪼갠다(bucketsPerGroup).
//
// 값마다 슬라이스를 늘리는 저수지 표본 대신 고정 크기 히스토그램을 쓰는 이유:
// 초당 수십만 건을 받는 logsink에서 표본 배열이 메모리를 먹고 정렬 비용이
// 커진다. 분해능은 구간당 1/16 = 약 6%이고, p99를 비교하는 데 충분하다.
const (
	bucketGroups    = 40 // 2^40 마이크로초 = 약 12일. 넘을 일이 없다
	bucketsPerGroup = 16
	bucketCount     = bucketGroups * bucketsPerGroup
)

// Histogram은 마이크로초 단위 지연 분포다. 스레드 안전하다.
type Histogram struct {
	buckets [bucketCount]atomic.Int64
	count   atomic.Int64
	sum     atomic.Int64
	min     atomic.Int64
	max     atomic.Int64
}

// NewHistogram은 빈 히스토그램을 만든다.
func NewHistogram() *Histogram {
	h := &Histogram{}
	h.min.Store(-1)
	return h
}

// Observe는 지연 한 건을 넣는다. 음수는 버린다(시계가 어긋난 표본이다).
func (h *Histogram) Observe(d time.Duration) {
	us := d.Microseconds()
	if us < 0 {
		return
	}
	h.buckets[bucketIndex(us)].Add(1)
	h.count.Add(1)
	h.sum.Add(us)
	for {
		cur := h.min.Load()
		if cur >= 0 && cur <= us {
			break
		}
		if h.min.CompareAndSwap(cur, us) {
			break
		}
	}
	for {
		cur := h.max.Load()
		if cur >= us {
			break
		}
		if h.max.CompareAndSwap(cur, us) {
			break
		}
	}
}

// bucketIndex는 값을 구간 번호로 바꾼다.
//
// 상위 비트 위치로 지수 구간을 고르고, 그 아래 4비트로 구간 안을 16등분한다.
func bucketIndex(us int64) int {
	if us < bucketsPerGroup {
		return int(us)
	}
	group := bits.Len64(uint64(us)) - 1 // 최상위 비트 위치
	if group >= bucketGroups {
		return bucketCount - 1
	}
	shift := uint(group - 4)
	sub := int((uint64(us) >> shift) & (bucketsPerGroup - 1))
	return group*bucketsPerGroup + sub
}

// bucketUpperBound는 구간의 상한(마이크로초, 포함)이다. 분위수는 이 값으로 답한다.
//
// 구간 (group, sub)에 들어가는 값의 범위는 [(16+sub)<<shift, (17+sub)<<shift)다.
// 상한은 그 끝에서 1을 뺀 값이다 — 여기서 (16+sub)를 쓰면 구간 하한보다 작은
// 값이 나와 분위수가 실제보다 작게 보고된다.
func bucketUpperBound(i int) int64 {
	if i < bucketsPerGroup {
		return int64(i)
	}
	group := i / bucketsPerGroup
	sub := i % bucketsPerGroup
	shift := uint(group - 4)
	return (int64(bucketsPerGroup+sub+1) << shift) - 1
}

// Count는 넣은 표본 수다.
func (h *Histogram) Count() int64 { return h.count.Load() }

// Summary는 표본 요약이다. 값이 없으면 Count가 0이고 나머지는 의미가 없다.
type Summary struct {
	Count int64
	Mean  time.Duration
	Min   time.Duration
	Max   time.Duration
	P50   time.Duration
	P95   time.Duration
	P99   time.Duration
}

// Snapshot은 현재까지의 요약을 돌려준다.
//
// 읽는 동안에도 Observe가 들어올 수 있다. 구간을 하나씩 읽으므로 분위수가
// 미세하게 어긋날 수 있지만, 락을 걸어 생성 경로를 멈추는 것보다 낫다.
func (h *Histogram) Snapshot() Summary {
	var s Summary
	s.Count = h.count.Load()
	if s.Count == 0 {
		return s
	}
	counts := make([]int64, bucketCount)
	total := int64(0)
	for i := range counts {
		counts[i] = h.buckets[i].Load()
		total += counts[i]
	}
	if total == 0 {
		return Summary{}
	}
	s.Count = total
	s.Mean = time.Duration(h.sum.Load()/total) * time.Microsecond
	if min := h.min.Load(); min >= 0 {
		s.Min = time.Duration(min) * time.Microsecond
	}
	s.Max = time.Duration(h.max.Load()) * time.Microsecond
	s.P50 = quantile(counts, total, 0.50)
	s.P95 = quantile(counts, total, 0.95)
	s.P99 = quantile(counts, total, 0.99)
	return s
}

func quantile(counts []int64, total int64, q float64) time.Duration {
	want := int64(float64(total) * q)
	seen := int64(0)
	for i, c := range counts {
		seen += c
		if seen > want {
			return time.Duration(bucketUpperBound(i)) * time.Microsecond
		}
	}
	return time.Duration(bucketUpperBound(len(counts)-1)) * time.Microsecond
}

// SortedKeys는 맵 키를 정렬해 돌려준다. 리포트 출력 순서를 고정하기 위한 것이다.
func SortedKeys[V any](m map[string]V) []string {
	keys := make([]string, 0, len(m))
	for k := range m {
		keys = append(keys, k)
	}
	sort.Strings(keys)
	return keys
}
