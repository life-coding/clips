// Package runctl은 시나리오 실행 하나를 맡는다: 대상마다 부하 실행기(loadgen.Runner)를 띄우고,
// 단계 부하를 넘기고, 1초 표본을 모으고, 끝나면 실행 기록을 데이터 디렉터리에 남긴다.
//
// 성능 규칙(B3 §결정 7): 워커는 배치마다 원자 카운터만 더한다. 여기서는 1초에 한 번 그 값을
// 읽어 표본을 만든다. 화면·API는 표본만 읽으므로 데이터 경로에 이벤트 단위 작업이 없다.
//
// 이 파일의 타입은 spec/openapi/loadgen.yaml의 RunStatus·RunRecord 등과 같은 모양이다.
package runctl

import (
	"github.com/life-coding/clips/tools/internal/scenario"
	"github.com/life-coding/clips/tools/internal/verify"
)

// 실행 상태 (spec RunState).
const (
	StateIdle     = "idle"
	StateStarting = "starting"
	StateRunning  = "running"
	StateStopping = "stopping"
	StateFinished = "finished"
	StateError    = "error"
)

// 끝난 실행의 상태 (spec RunSummary.state).
const (
	EndFinished = "finished"
	EndStopped  = "stopped"
	EndError    = "error"
)

// 연결 상태 (spec ConnState).
const (
	ConnConnecting   = "connecting"
	ConnConnected    = "connected"
	ConnReconnecting = "reconnecting"
	ConnDown         = "down"
	ConnBackoff      = "backoff"
	ConnNA           = "n/a"
)

// RunStatus는 지금 실행의 실시간 상태다.
type RunStatus struct {
	State          string         `json:"state"`
	Seq            int64          `json:"seq"`
	RunID          *string        `json:"run_id"`
	ScenarioName   *string        `json:"scenario_name"`
	Seed           *uint64        `json:"seed"`
	StartedAt      *string        `json:"started_at"`
	ElapsedSeconds *float64       `json:"elapsed_seconds"`
	PlannedSeconds *int64         `json:"planned_seconds"`
	Step           *StepStatus    `json:"step"`
	TargetEPS      *int64         `json:"target_eps"`
	Totals         *RunCounters   `json:"totals,omitempty"`
	Targets        []TargetStatus `json:"targets,omitempty"`
	Modules        []ModuleStatus `json:"modules,omitempty"`
	Samples        []RunSample    `json:"samples,omitempty"`
	Counters       *CounterStatus `json:"counters,omitempty"`
	Error          *string        `json:"error"`
}

// CounterStatus는 카운터 줄 송신 누적이다(B6, spec CounterStatus). 이벤트 수치와 따로 센다.
type CounterStatus struct {
	Ticks          int64   `json:"ticks"`
	SentLines      int64   `json:"sent_lines"`
	SentBytes      int64   `json:"sent_bytes"`
	SendErrors     int64   `json:"send_errors"`
	AttacksStarted int64   `json:"attacks_started"`
	LastTickAt     *string `json:"last_tick_at"`
	Target         *string `json:"target"`
}

// StepStatus는 단계 부하의 지금 단계다.
type StepStatus struct {
	Index            int      `json:"index"`
	Count            int      `json:"count"`
	EPS              int64    `json:"eps"`
	Label            *string  `json:"label"`
	RemainingSeconds *float64 `json:"remaining_seconds"`
	Warmup           bool     `json:"warmup"`
}

// RunCounters는 실행 전체의 누적값이다.
type RunCounters struct {
	EPS          *float64 `json:"eps"`
	SentEvents   *int64   `json:"sent_events"`
	SentBytes    *int64   `json:"sent_bytes"`
	SendErrors   *int64   `json:"send_errors"`
	FailedEvents *int64   `json:"failed_events"`
	BehindEvents *int64   `json:"behind_events"`
}

// HTTPStatus는 HTTP 응답에서 읽은 값이다.
type HTTPStatus struct {
	Accepted         *int64           `json:"accepted"`
	Rejected         *int64           `json:"rejected"`
	RejectedByReason map[string]int64 `json:"rejected_by_reason,omitempty"`
	Backpressure     *int64           `json:"backpressure"`
	LatencyP50MS     *float64         `json:"latency_p50_ms"`
	LatencyP99MS     *float64         `json:"latency_p99_ms"`
}

// TargetStatus는 대상 하나의 상태다.
type TargetStatus struct {
	Name               string      `json:"name"`
	Protocol           string      `json:"protocol"`
	Address            string      `json:"address"`
	ConnState          string      `json:"conn_state"`
	Connections        *int64      `json:"connections"`
	EPS                *float64    `json:"eps"`
	SentEvents         *int64      `json:"sent_events"`
	SentBytes          *int64      `json:"sent_bytes"`
	SendErrors         *int64      `json:"send_errors"`
	Reconnects         *int64      `json:"reconnects"`
	TruncatedFrames    *int64      `json:"truncated_frames"`
	SlowWrites         *int64      `json:"slow_writes"`
	RetryBufferBytes   *int64      `json:"retry_buffer_bytes"`
	RetryBufferDropped *int64      `json:"retry_buffer_dropped"`
	BacklogEvents      *int64      `json:"backlog_events"`
	HTTP               *HTTPStatus `json:"http"`
}

// ModuleStatus는 템플릿 하나의 보낸 수다.
type ModuleStatus struct {
	Template   string   `json:"template"`
	ModuleID   *int64   `json:"module_id"`
	SentEvents *int64   `json:"sent_events"`
	EPS        *float64 `json:"eps"`
}

// RunSample은 1초 표본이다.
type RunSample struct {
	Seq         int64      `json:"seq"`
	T           string     `json:"t"`
	EPS         *float64   `json:"eps"`
	TargetEPS   *int64     `json:"target_eps"`
	Errors      *int64     `json:"errors"`
	Reconnects  *int64     `json:"reconnects"`
	ByTargetEPS []*float64 `json:"by_target_eps,omitempty"`
}

// RunSummary는 실행 이력의 한 줄이다.
type RunSummary struct {
	RunID        string   `json:"run_id"`
	ScenarioName string   `json:"scenario_name"`
	State        string   `json:"state"`
	StartedAt    string   `json:"started_at"`
	EndedAt      *string  `json:"ended_at"`
	SentEvents   *int64   `json:"sent_events"`
	AvgEPS       *float64 `json:"avg_eps"`
	SendErrors   *int64   `json:"send_errors"`
	Verdict      *string  `json:"verdict"`
}

// StepResult는 단계 하나의 결과다.
type StepResult struct {
	Index           int      `json:"index"`
	Label           *string  `json:"label"`
	EPS             int64    `json:"eps"`
	DurationSeconds int      `json:"duration_seconds"`
	AvgEPS          *float64 `json:"avg_eps"`
	MinEPS          *float64 `json:"min_eps"`
	SentEvents      *int64   `json:"sent_events"`
	SendErrors      *int64   `json:"send_errors"`
	Reconnects      *int64   `json:"reconnects"`
}

// RateChange는 실행 중 목표 EPS를 바꾼 기록이다.
type RateChange struct {
	At  string `json:"at"`
	EPS int64  `json:"eps"`
}

// RunRecord는 끝난 실행의 전체 결과다. 데이터 디렉터리 runs/<id>.json에 그대로 남는다.
type RunRecord struct {
	Summary     RunSummary         `json:"summary"`
	Scenario    *scenario.Scenario `json:"scenario"`
	Seed        uint64             `json:"seed"`
	ToolVersion string             `json:"tool_version"`
	Totals      RunCounters        `json:"totals"`
	Targets     []TargetStatus     `json:"targets"`
	Modules     []ModuleStatus     `json:"modules"`
	Steps       []StepResult       `json:"steps,omitempty"`
	RateChanges []RateChange       `json:"rate_changes,omitempty"`
	Samples     []RunSample        `json:"samples,omitempty"`
	Counters    *CounterStatus     `json:"counters,omitempty"`
	Stored      *verify.Result     `json:"stored"`
	Error       *string            `json:"error"`
}
