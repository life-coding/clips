// TCP·TLS 전송의 기다림·재연결·실패 누적값.
//
// Syslog TCP에는 응답이 없어서(RFC 6587) "대상이 받았다"를 알 수 없다. 대신 보내는
// 쪽에서 본 사실 — 수신이 밀려 기다린 횟수, 다시 연결한 횟수, 끝내 보내지 못한 건수 —
// 을 남겨, 저장 건수가 목표와 다를 때 원인을 가를 수 있게 한다.
package send

import "sync/atomic"

// StreamCounters는 TCP·TLS Sink들이 함께 쓰는 누적값이다.
//
// 모든 메서드는 **스레드 안전하다.** 영 값을 바로 쓸 수 있다.
type StreamCounters struct {
	slowWrites      atomic.Int64
	retries         atomic.Int64
	reconnects      atomic.Int64
	truncatedFrames atomic.Int64
	failedEvents    atomic.Int64

	// open은 지금 열려 있는 연결 수다(누적이 아닌 현재값). 대상별 연결 상태를 보이려고 둔다(B3).
	open atomic.Int64
}

// Open은 지금 열려 있는 연결 수다. 스레드 안전하다.
func (c *StreamCounters) Open() int64 { return c.open.Load() }

// StreamStats는 StreamCounters의 한 시점 값이다.
type StreamStats struct {
	// SlowWrites는 수신이 밀려 쓰기 한 번이 Config.Timeout(기본 5초)보다 오래 걸린
	// 횟수다. 고치기 전에는 이 경우 배치 뒷부분을 버렸다. 지금은 진척이 있는 동안
	// 기다리므로 잃지 않는다 — 수신 쪽 backpressure가 있었다는 표시로만 읽는다.
	SlowWrites int64 `json:"slow_writes_total"`
	// Retries는 연결이 끊긴 뒤(또는 진척 없이 StallTimeout이 지나) 다시 연결을
	// 시도한 횟수다. 실패한 시도도 센다.
	Retries int64 `json:"retries_total"`
	// Reconnects는 다시 연결에 성공한 횟수다. 성공하면 남은 프레임만 이어 보낸다.
	Reconnects int64 `json:"reconnects_total"`
	// TruncatedFrames는 앞부분만 나간 채 연결을 닫은 프레임 수다. 수신 쪽에는
	// 잘린 프레임 1건이 들어간다 — ingest-go는 저장하지 않고 truncated로 센다. 재연결에
	// 성공했다면 그 프레임은 새 연결에서 처음부터 다시 보냈으므로 건수는 잃지 않는다.
	TruncatedFrames int64 `json:"truncated_frames_total"`
	// FailedEvents는 재연결 횟수·배치 대기 시간 상한을 넘겨 **끝내 보내지 못한**
	// 이벤트 수다(배치가 아니라 건 단위). 정지(시간 만료·Ctrl+C)로 못 보낸 것은 세지 않는다.
	FailedEvents int64 `json:"failed_events_total"`
}

// Snapshot은 현재 값을 돌려준다.
func (c *StreamCounters) Snapshot() StreamStats {
	return StreamStats{
		SlowWrites:      c.slowWrites.Load(),
		Retries:         c.retries.Load(),
		Reconnects:      c.reconnects.Load(),
		TruncatedFrames: c.truncatedFrames.Load(),
		FailedEvents:    c.failedEvents.Load(),
	}
}

// Reset은 모두 0으로 되돌린다. 실행을 새로 시작할 때만 부른다.
func (c *StreamCounters) Reset() {
	for _, v := range []*atomic.Int64{&c.slowWrites, &c.retries, &c.reconnects, &c.truncatedFrames, &c.failedEvents} {
		v.Store(0)
	}
}

// Sub는 s에서 base를 뺀 값이다. 준비 구간(warmup)을 빼고 측정 구간만 보고할 때 쓴다.
func (s StreamStats) Sub(base StreamStats) StreamStats {
	return StreamStats{
		SlowWrites:      s.SlowWrites - base.SlowWrites,
		Retries:         s.Retries - base.Retries,
		Reconnects:      s.Reconnects - base.Reconnects,
		TruncatedFrames: s.TruncatedFrames - base.TruncatedFrames,
		FailedEvents:    s.FailedEvents - base.FailedEvents,
	}
}
