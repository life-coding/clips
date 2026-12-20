// Package recv는 로그를 받아 건수·EPS·유실·지연을 센다. logsink가 쓴다.
//
// **여기로 들어오는 입력은 신뢰할 수 없다** (docs/coding-rules.md §3.1).
// 프레임 길이에 상한을 두고, 길이를 확인한 뒤에만 슬라이싱하고, 깨진 프레임은
// 그 건만 거절하고 센다. 받은 내용을 로그에 그대로 쓰지 않는다.
//
// 관련 문서: docs/architecture.md §4.1(수신 방식), docs/plan/tasks/B1.md §logsink.
package recv

import (
	"bytes"
	"sync/atomic"
	"time"

	"github.com/life-coding/clips/tools/internal/gen"
	"github.com/life-coding/clips/tools/internal/metrics"
)

// MaxFrameBytes는 프레임 하나의 상한이다.
//
// Syslog 메시지는 보통 2KB 아래다. 1MB면 어떤 장비 로그도 들어가고, 공격자가
// 길이 선언만으로 메모리를 늘리는 것을 막는다.
const MaxFrameBytes = 1 << 20

// MaxDatagramBytes는 UDP 읽기 버퍼다. IPv4 데이터그램 최대 크기다.
const MaxDatagramBytes = 65535

// Counter는 수신 측 측정값이다. 모든 메서드는 스레드 안전하다.
type Counter struct {
	frames  atomic.Int64
	bytes   atomic.Int64
	malform atomic.Int64 // 프레이밍을 해석할 수 없던 프레임
	probed  atomic.Int64 // 시험용 꼬리표가 있던 프레임
	maxSeq  atomic.Int64 // 본 순번 중 가장 큰 값. -1이면 아직 없다
	rejects atomic.Int64 // 길이 상한을 넘어 버린 프레임
	latency *metrics.Histogram
	rate    metrics.Rate
}

// NewCounter는 빈 카운터를 만든다.
func NewCounter() *Counter {
	c := &Counter{latency: metrics.NewHistogram()}
	c.maxSeq.Store(-1)
	return c
}

// Observe는 받은 프레임 하나를 센다.
//
// frame은 프레이밍을 벗긴 메시지 본문이다. 호출이 끝나면 호출자가 버퍼를
// 다시 쓸 수 있다 — 여기서 보관하지 않는다. now는 수신 시각이다.
func (c *Counter) Observe(frame []byte, now time.Time) {
	c.frames.Add(1)
	c.bytes.Add(int64(len(frame)))

	seq, sentAt, ok := parseProbe(frame)
	if !ok {
		return
	}
	c.probed.Add(1)
	c.latency.Observe(now.Sub(sentAt))
	for {
		cur := c.maxSeq.Load()
		if cur >= seq {
			break
		}
		if c.maxSeq.CompareAndSwap(cur, seq) {
			break
		}
	}
}

// AddMalformed는 프레이밍을 해석할 수 없던 프레임을 센다.
func (c *Counter) AddMalformed() { c.malform.Add(1) }

// AddRejected는 길이 상한을 넘어 버린 프레임을 센다.
func (c *Counter) AddRejected() { c.rejects.Add(1) }

// SampleRate는 EPS 표본을 넣는다. 감시 goroutine이 주기적으로 부른다.
func (c *Counter) SampleRate(now time.Time) { c.rate.Sample(c.frames.Load(), now) }

// Stats는 수신 측정 요약이다.
//
// LossValid가 false면 유실을 **알 수 없다**는 뜻이다(시험용 꼬리표 없이 보낸
// 경우). 0으로 읽으면 안 된다 (spec/openapi/common.yaml §6).
type Stats struct {
	Frames    int64
	Bytes     int64
	Malformed int64
	Rejected  int64

	EPS      float64
	EPSValid bool

	Probed    int64
	MaxSeq    int64
	Lost      int64
	LossRatio float64
	LossValid bool

	Latency metrics.Summary
}

// Snapshot은 현재 측정값을 돌려준다.
func (c *Counter) Snapshot() Stats {
	s := Stats{
		Frames:    c.frames.Load(),
		Bytes:     c.bytes.Load(),
		Malformed: c.malform.Load(),
		Rejected:  c.rejects.Load(),
		Probed:    c.probed.Load(),
		MaxSeq:    c.maxSeq.Load(),
		Latency:   c.latency.Snapshot(),
	}
	s.EPS, s.EPSValid = c.rate.PerSecond()
	if s.MaxSeq >= 0 && s.Probed > 0 {
		// 순번은 0부터이므로 보낸 건수는 maxSeq+1이다. 중복·순서 뒤바뀜은
		// 구분하지 않는다 — UDP에서 둘을 가르려면 순번 집합을 들고 있어야 하고
		// 그 메모리가 측정 자체를 왜곡한다.
		sent := s.MaxSeq + 1
		s.Lost = sent - s.Probed
		if s.Lost < 0 {
			s.Lost = 0 // 중복 수신
		}
		s.LossRatio = float64(s.Lost) / float64(sent)
		s.LossValid = true
	}
	return s
}

// probeMarkerBytes는 꼬리표 찾기에 쓰는 바이트다. 프레임마다 문자열을
// []byte로 바꾸지 않기 위해 한 번만 만든다.
var probeMarkerBytes = []byte(gen.ProbeMarker)

// parseProbe는 시험용 꼬리표에서 순번과 보낸 시각을 읽는다.
//
// 꼬리표는 " #clipsgen seq=<순번> ts=<epoch 마이크로초>"다 (gen.ProbeMarker).
// 꼬리표가 없거나 모양이 다르면 세 번째 값이 false다. **외부 입력이므로
// 자르기 전에 길이를 모두 확인한다** (docs/coding-rules.md §3.1).
//
// 할당하지 않는다. 초당 수십만 프레임을 받는 경로이고, 바이트열을 문자열로
// 바꾸면 프레임마다 두 번씩 할당이 생긴다.
func parseProbe(frame []byte) (int64, time.Time, bool) {
	i := bytes.LastIndex(frame, probeMarkerBytes)
	if i < 0 {
		return 0, time.Time{}, false
	}
	rest := frame[i+len(probeMarkerBytes):]

	seq, rest, ok := cutUint(rest, "seq=")
	if !ok {
		return 0, time.Time{}, false
	}
	us, _, ok := cutUint(rest, "ts=")
	if !ok {
		return 0, time.Time{}, false
	}
	return seq, time.UnixMicro(us), true
}

// maxProbeDigits는 꼬리표 숫자의 자릿수 상한이다. epoch 마이크로초가 16자리,
// int64 최대가 19자리이므로 19를 넘으면 형식 위반이다.
const maxProbeDigits = 19

// cutUint는 "<이름><10진수>"를 읽고 그 뒤 공백 다음을 남은 부분으로 돌려준다.
func cutUint(b []byte, name string) (int64, []byte, bool) {
	if len(b) < len(name) || string(b[:len(name)]) != name {
		return 0, nil, false
	}
	b = b[len(name):]
	value := int64(0)
	digits := 0
	for digits < len(b) {
		c := b[digits]
		if c < '0' || c > '9' {
			break
		}
		digits++
		if digits > maxProbeDigits {
			return 0, nil, false
		}
		value = value*10 + int64(c-'0')
		if value < 0 {
			return 0, nil, false // 오버플로
		}
	}
	if digits == 0 {
		return 0, nil, false
	}
	rest := b[digits:]
	if len(rest) > 0 && rest[0] == ' ' {
		rest = rest[1:]
	}
	return value, rest, true
}
