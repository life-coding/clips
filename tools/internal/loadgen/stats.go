// 실행 상태를 밖으로 내보내는 부분. 제어 API 응답과 CLI 요약이 같은 값을 쓴다.
package loadgen

import (
	"time"

	"github.com/life-coding/clips/tools/internal/opsapi"
	"github.com/life-coding/clips/tools/internal/send"
)

// Stats는 실행 하나의 현재 상태다.
//
// ActualEPSValid가 false면 ActualEPS는 **값을 모른다**는 뜻이다. 0으로 읽으면
// 안 된다 (spec/openapi/common.yaml §6).
type Stats struct {
	State opsapi.State

	// TargetEPS는 목표 EPS다. Configured가 false면 **아직 설정이 없다**는
	// 뜻이고 값을 읽으면 안 된다. Unlimited가 true면 속도 제한이 없다.
	TargetEPS int64
	Unlimited bool
	// Configured는 한 번이라도 Start를 지났는지다. 그 전에는 목표 EPS가
	// 0인 것(= 보내지 않는다)과 모르는 것을 구분해야 한다
	// (spec/openapi/common.yaml §6).
	Configured bool

	ActualEPS      float64
	ActualEPSValid bool

	Events     int64
	Bytes      int64
	SendErrors int64

	// HTTP는 HTTP 수집 응답에서 읽은 결과다. 대상이 HTTP가 아니면 nil이다.
	HTTP *send.DeliveryStats
	// Stream은 TCP·TLS 전송의 기다림·재연결·실패 수다. 대상이 TCP·TLS가 아니면 nil이다.
	Stream *send.StreamStats

	StartedAt time.Time
	Elapsed   time.Duration
	Duration  time.Duration
	Error     string

	Modules []opsapi.Module
	Target  *opsapi.Target
}

// Snapshot은 현재 상태를 돌려준다. 스레드 안전하다.
func (r *Runner) Snapshot() Stats {
	r.mu.Lock()
	state, cfg, runErr, started, stopAt := r.state, r.cfg, r.runErr, r.started, r.stopAt
	r.mu.Unlock()

	s := Stats{
		State:      state,
		TargetEPS:  cfg.TargetEPS,
		Unlimited:  cfg.Unlimited,
		Configured: !started.IsZero(),
		Events:     r.counters.Events(),
		Bytes:      r.counters.Bytes(),
		SendErrors: r.counters.SendErrors(),
		StartedAt:  started,
		Duration:   cfg.Duration,
		Error:      runErr,
		Modules:    cfg.APIModules,
		Target:     apiTarget(cfg.Target),
	}
	if cfg.Target.Kind == send.KindHTTP {
		d := r.delivery.Snapshot()
		s.HTTP = &d
	}
	if cfg.Target.Kind == send.KindTCP || cfg.Target.Kind == send.KindTLS {
		st := r.stream.Snapshot()
		s.Stream = &st
	}
	s.ActualEPS, s.ActualEPSValid = r.rate.PerSecond()
	if !started.IsZero() {
		end := stopAt
		if end.IsZero() {
			end = time.Now()
		}
		s.Elapsed = end.Sub(started)
	}
	// 멈춘 뒤에는 "최근 변화율"이 의미가 없다. 전체 평균을 쓴다.
	if state == opsapi.StateStopped && s.Elapsed > 0 {
		s.ActualEPS = float64(s.Events) / s.Elapsed.Seconds()
		s.ActualEPSValid = true
	}
	return s
}

// apiTarget은 전송 설정을 제어 API의 LoadgenTarget으로 바꾼다.
//
// 파일 출력은 LoadgenTarget으로 표현할 수 없다(protocol 열거에 없다).
// 그때는 nil이고, 명세가 target에 null을 허용한다.
func apiTarget(cfg send.Config) *opsapi.Target {
	var proto opsapi.Protocol
	switch cfg.Kind {
	case send.KindUDP:
		proto = opsapi.ProtocolUDP
	case send.KindTCP:
		proto = opsapi.ProtocolTCP
	case send.KindTLS:
		proto = opsapi.ProtocolTLS
	case send.KindHTTP:
		proto = opsapi.ProtocolHTTP
	default:
		return nil
	}
	return &opsapi.Target{Protocol: proto, Host: cfg.Host, Port: cfg.Port}
}

// LoadgenState는 상태를 spec/openapi/ops-metrics.yaml의 LoadgenState로 바꾼다.
//
// 모르는 값은 null로 둔다. 특히 멈춰 있을 때 actual_eps는 null이다.
func (s Stats) LoadgenState() opsapi.LoadgenState {
	out := opsapi.LoadgenState{
		State:                s.State,
		TargetEPS:            opsapi.Int64(s.TargetEPS),
		GeneratedEventsTotal: opsapi.Int64(s.Events),
		GeneratedBytesTotal:  opsapi.Int64(s.Bytes),
		SendErrorsTotal:      opsapi.Int64(s.SendErrors),
		Modules:              s.Modules,
		Target:               s.Target,
	}
	if s.Modules == nil {
		// 명세의 modules는 배열이다. null보다 빈 배열이 읽기 쉽다.
		out.Modules = []opsapi.Module{}
	}
	if s.Unlimited || !s.Configured {
		// 제한 없음은 명세에 없는 상태다. 목표를 "모른다"로 둔다
		// (0으로 두면 "보내지 않는다"로 읽힌다). 한 번도 시작하지 않았을
		// 때도 같다 — 아직 설정이 없다.
		out.TargetEPS = nil
	}
	if s.ActualEPSValid {
		out.ActualEPS = opsapi.Float64(s.ActualEPS)
	}
	if !s.StartedAt.IsZero() {
		out.StartedAt = opsapi.Str(s.StartedAt.UTC().Format(timestampLayout))
		out.ElapsedSeconds = opsapi.Float64(s.Elapsed.Seconds())
	}
	if s.Duration > 0 {
		out.DurationSeconds = opsapi.Int64(int64(s.Duration.Seconds()))
	}
	if s.Error != "" {
		out.Error = opsapi.Str(truncate(s.Error, maxErrorLength))
	}
	return out
}

// timestampLayout은 RFC 3339 UTC다 (spec/openapi/common.yaml §3).
const timestampLayout = "2006-01-02T15:04:05Z"

// maxErrorLength는 LoadgenState.error의 maxLength다
// (spec/openapi/ops-metrics.yaml).
const maxErrorLength = 512

func truncate(s string, max int) string {
	if len(s) <= max {
		return s
	}
	return s[:max]
}
