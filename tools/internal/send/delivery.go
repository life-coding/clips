// HTTP 수집 응답에서 읽은 전달 결과를 모으는 곳.
//
// Syslog 전송은 "보냈다"만 알 수 있지만 HTTP 수집 API는 줄마다 결과를 돌려준다
// (spec/openapi/ingest.yaml IngestResult). 그 결과를 버리지 않고 보고서에 낸다.
package send

import (
	"sort"
	"sync"
	"sync/atomic"
	"time"

	"github.com/life-coding/clips/tools/internal/ingestapi"
)

// Delivery는 HTTP 전송 결과의 누적값이다.
//
// 워커마다 Sink가 따로 있지만 Delivery 하나를 함께 쓴다. 모든 메서드는
// **스레드 안전하다.** 영 값을 바로 쓸 수 있다.
type Delivery struct {
	accepted         atomic.Int64
	rejected         atomic.Int64
	oversizeDropped  atomic.Int64
	retryBufDropped  atomic.Int64
	notRetried       atomic.Int64
	retries          atomic.Int64
	unsentAtClose    atomic.Int64
	badResponses     atomic.Int64
	backpressureHits atomic.Int64

	// pendingBytes는 Sink들의 재시도 버퍼에 지금 쌓인 바이트 합이다(현재값, B3).
	pendingBytes atomic.Int64
	// latency는 요청 왕복 시간의 고정 구간 히스토그램이다(누적, B3). 요청 하나에 수천 줄이라
	// 비용은 무시할 만하다.
	latency [len(LatencyBoundsMS) + 1]atomic.Int64

	mu      sync.Mutex
	reasons map[string]int64
}

// maxReasonKinds는 사유 종류 수의 상한이다. 사유 문자열은 **대상이 정한다** —
// 신뢰할 수 없는 값으로 맵을 무한히 키우지 않는다 (docs/coding-rules.md §3.1).
// 명세의 rejections maxItems(64)와 같게 둔다.
const maxReasonKinds = ingestapi.MaxRejections

// maxReasonBytes는 사유 문자열 하나의 상한이다.
const maxReasonBytes = 64

// reasonOther는 종류 상한을 넘었거나 모양이 이상한 사유를 모으는 이름이다.
const reasonOther = "other"

// DeliveryStats는 Delivery의 한 시점 값이다.
type DeliveryStats struct {
	// Accepted는 대상이 받았다고 답한 줄 수다(Journal append, 저장 아님).
	Accepted int64 `json:"accepted_total"`
	// Rejected는 봉투 오류로 거절된 줄 수다. 다시 보내지 않는다.
	Rejected int64 `json:"rejected_total"`
	// RejectedByReason은 사유별 거절 수다.
	RejectedByReason map[string]int64 `json:"rejected_by_reason"`
	// OversizeDropped는 줄 길이 상한을 넘어 **보내지 않고** 버린 줄 수다.
	OversizeDropped int64 `json:"oversize_dropped_total"`
	// RetryBufferDropped는 재시도 대기 버퍼가 차서 버린 줄 수다.
	RetryBufferDropped int64 `json:"retry_buffer_dropped_total"`
	// NotRetried는 400·413·415 등 다시 보내면 안 되는 응답으로 버린 줄 수다.
	NotRetried int64 `json:"not_retried_total"`
	// Retries는 같은 줄을 다시 보낸 요청 수다(429·503·부분 처리·연결 실패 뒤).
	Retries int64 `json:"retries_total"`
	// Backpressure는 429·503·unprocessed_from_line을 받은 횟수다.
	Backpressure int64 `json:"backpressure_total"`
	// UnsentAtClose는 종료할 때까지 보내지 못한 줄 수다.
	UnsentAtClose int64 `json:"unsent_at_close_total"`
	// BadResponses는 200인데 본문을 IngestResult로 읽지 못한 응답 수다.
	BadResponses int64 `json:"bad_responses_total"`
}

// Snapshot은 현재 값을 돌려준다. 맵은 새로 만든 복사본이다.
func (d *Delivery) Snapshot() DeliveryStats {
	s := DeliveryStats{
		Accepted:           d.accepted.Load(),
		Rejected:           d.rejected.Load(),
		OversizeDropped:    d.oversizeDropped.Load(),
		RetryBufferDropped: d.retryBufDropped.Load(),
		NotRetried:         d.notRetried.Load(),
		Retries:            d.retries.Load(),
		Backpressure:       d.backpressureHits.Load(),
		UnsentAtClose:      d.unsentAtClose.Load(),
		BadResponses:       d.badResponses.Load(),
		RejectedByReason:   map[string]int64{},
	}
	d.mu.Lock()
	for k, v := range d.reasons {
		s.RejectedByReason[k] = v
	}
	d.mu.Unlock()
	return s
}

// Reset은 모두 0으로 되돌린다. 실행을 새로 시작할 때만 부른다.
func (d *Delivery) Reset() {
	for _, c := range []*atomic.Int64{
		&d.accepted, &d.rejected, &d.oversizeDropped, &d.retryBufDropped,
		&d.notRetried, &d.retries, &d.unsentAtClose, &d.badResponses, &d.backpressureHits,
	} {
		c.Store(0)
	}
	d.pendingBytes.Store(0)
	for i := range d.latency {
		d.latency[i].Store(0)
	}
	d.mu.Lock()
	d.reasons = nil
	d.mu.Unlock()
}

// addResult는 200 응답 하나를 더한다.
//
// rejected는 응답의 rejected를 쓴다(명세상 rejections[].count의 합이다). 사유는
// 이름을 다듬어 센다 — 대상이 보낸 문자열이므로 길이·문자를 제한한다.
func (d *Delivery) addResult(r *ingestapi.Result) {
	d.accepted.Add(r.Accepted)
	d.rejected.Add(r.Rejected)
	if len(r.Rejections) == 0 {
		return
	}
	d.mu.Lock()
	defer d.mu.Unlock()
	if d.reasons == nil {
		d.reasons = make(map[string]int64)
	}
	for _, rej := range r.Rejections {
		if rej.Count <= 0 {
			continue
		}
		key := sanitizeReason(rej.Reason)
		if _, seen := d.reasons[key]; !seen && len(d.reasons) >= maxReasonKinds {
			key = reasonOther
		}
		d.reasons[key] += rej.Count
	}
}

// sanitizeReason은 사유를 [a-z0-9_]만 남긴 짧은 이름으로 받는다.
// 모양이 다르면 reasonOther다. 보고서·로그에 그대로 찍히기 때문이다
// (docs/coding-rules.md §3.2 로그 위조).
func sanitizeReason(s string) string {
	if s == "" || len(s) > maxReasonBytes {
		return reasonOther
	}
	for i := 0; i < len(s); i++ {
		c := s[i]
		if (c < 'a' || c > 'z') && (c < '0' || c > '9') && c != '_' {
			return reasonOther
		}
	}
	return s
}

// SortedReasons는 사유 이름을 정렬해 돌려준다. 출력 순서를 고정하려는 것이다.
func (s DeliveryStats) SortedReasons() []string {
	keys := make([]string, 0, len(s.RejectedByReason))
	for k := range s.RejectedByReason {
		keys = append(keys, k)
	}
	sort.Strings(keys)
	return keys
}

// Sub는 s에서 base를 뺀 값이다. 준비 구간(warmup)을 빼고 측정 구간만 보고할 때 쓴다.
func (s DeliveryStats) Sub(base DeliveryStats) DeliveryStats {
	out := DeliveryStats{
		Accepted:           s.Accepted - base.Accepted,
		Rejected:           s.Rejected - base.Rejected,
		OversizeDropped:    s.OversizeDropped - base.OversizeDropped,
		RetryBufferDropped: s.RetryBufferDropped - base.RetryBufferDropped,
		NotRetried:         s.NotRetried - base.NotRetried,
		Retries:            s.Retries - base.Retries,
		Backpressure:       s.Backpressure - base.Backpressure,
		UnsentAtClose:      s.UnsentAtClose - base.UnsentAtClose,
		BadResponses:       s.BadResponses - base.BadResponses,
		RejectedByReason:   map[string]int64{},
	}
	for k, v := range s.RejectedByReason {
		if d := v - base.RejectedByReason[k]; d != 0 {
			out.RejectedByReason[k] = d
		}
	}
	return out
}

// LatencyBoundsMS는 요청 왕복 히스토그램 구간의 위 경계(밀리초)다. 마지막 칸은 그보다 큰 값이다.
var LatencyBoundsMS = [...]float64{1, 2, 5, 10, 20, 50, 100, 200, 500, 1000, 2000, 5000, 10000}

// LatencyBuckets는 히스토그램 칸의 누적 수다. 두 시점의 차로 구간 분위수를 낸다.
type LatencyBuckets [len(LatencyBoundsMS) + 1]int64

func (d *Delivery) observeLatency(elapsed time.Duration) {
	ms := float64(elapsed) / float64(time.Millisecond)
	i := 0
	for i < len(LatencyBoundsMS) && ms > LatencyBoundsMS[i] {
		i++
	}
	d.latency[i].Add(1)
}

// Latency는 히스토그램의 현재 누적 수다. 스레드 안전하다.
func (d *Delivery) Latency() LatencyBuckets {
	var out LatencyBuckets
	for i := range d.latency {
		out[i] = d.latency[i].Load()
	}
	return out
}

// PendingBytes는 재시도 버퍼에 지금 쌓인 바이트다.
func (d *Delivery) PendingBytes() int64 { return d.pendingBytes.Load() }

// Quantile은 칸 수 b(두 시점의 차)에서 분위수 q의 **구간 위 경계**를 돌려준다(밀리초).
// 표본이 없으면 ok가 false다. 마지막 칸이면 마지막 경계를 넘는다는 뜻으로 그 경계를 준다.
func (b LatencyBuckets) Quantile(q float64) (float64, bool) {
	var total int64
	for _, n := range b {
		total += n
	}
	if total == 0 {
		return 0, false
	}
	target := int64(q * float64(total))
	if target < 1 {
		target = 1
	}
	var acc int64
	for i, n := range b {
		acc += n
		if acc >= target {
			if i < len(LatencyBoundsMS) {
				return LatencyBoundsMS[i], true
			}
			return LatencyBoundsMS[len(LatencyBoundsMS)-1], true
		}
	}
	return LatencyBoundsMS[len(LatencyBoundsMS)-1], true
}

// Sub는 b − base다.
func (b LatencyBuckets) Sub(base LatencyBuckets) LatencyBuckets {
	var out LatencyBuckets
	for i := range b {
		out[i] = b[i] - base[i]
	}
	return out
}
