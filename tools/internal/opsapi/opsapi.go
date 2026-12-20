// Package opsapi는 spec/openapi/ops-metrics.yaml의 부하 생성 제어 스키마를
// Go 타입으로 옮긴 것이다.
//
// **이 파일은 명세를 따라간다. 반대가 아니다.** 필드 이름·타입·열거값을 여기서
// 바꾸면 안 된다. 바꿔야 하면 구현을 멈추고 spec/ 단독 PR을 먼저 올린다
// (AGENTS.md §5.4). speccheck_test.go가 명세 파일과 대조한다.
//
// 모르는 값은 0이 아니라 null로 보낸다 (common.yaml §6). 그래서 선택 필드는
// 포인터이고 `omitempty`를 붙이지 않는다.
package opsapi

// Protocol은 ListenerProtocol이다.
type Protocol string

const (
	ProtocolUDP  Protocol = "udp"
	ProtocolTCP  Protocol = "tcp"
	ProtocolTLS  Protocol = "tls"
	ProtocolHTTP Protocol = "http"
)

// Protocols는 ListenerProtocol의 열거값 전부다.
var Protocols = []Protocol{ProtocolUDP, ProtocolTCP, ProtocolTLS, ProtocolHTTP}

// State는 LoadgenState.state다.
type State string

const (
	StateStopped     State = "stopped"
	StateRunning     State = "running"
	StateFinishing   State = "finishing"
	StateError       State = "error"
	StateUnavailable State = "unavailable"
)

// States는 LoadgenState.state의 열거값 전부다.
var States = []State{StateStopped, StateRunning, StateFinishing, StateError, StateUnavailable}

// Action은 LoadgenCommand.action이다.
type Action string

const (
	ActionStart  Action = "start"
	ActionUpdate Action = "update"
	ActionStop   Action = "stop"
)

// Actions는 LoadgenCommand.action의 열거값 전부다.
var Actions = []Action{ActionStart, ActionUpdate, ActionStop}

// Module은 LoadgenModule이다.
//
// ModuleID는 명세가 integer로 못박았다. log-schema.json의 moduleId가 숫자가
// 아닌 모듈(Aips_Event의 logId는 "event")은 이 API로 지정할 수 없다. 코드 사전의
// 주인은 흐름 A이므로 loggen이 값을 만들어내지 않는다 (B1 결과 절의 미결정 항목).
type Module struct {
	ModuleID   uint32  `json:"module_id"`
	DeviceType *uint32 `json:"device_type"`
	Weight     float64 `json:"weight"`
}

// Target은 LoadgenTarget이다.
type Target struct {
	Protocol Protocol `json:"protocol"`
	Host     string   `json:"host"`
	Port     int      `json:"port"`
}

// Command는 LoadgenCommand다. PUT /api/v1/ops/loadgen의 본문이다.
type Command struct {
	Action          Action   `json:"action"`
	TargetEPS       *int64   `json:"target_eps"`
	Modules         []Module `json:"modules"`
	Target          *Target  `json:"target"`
	DurationSeconds *int64   `json:"duration_seconds"`
}

// LoadgenState는 LoadgenState다. GET과 PUT의 응답이다.
type LoadgenState struct {
	State                State    `json:"state"`
	TargetEPS            *int64   `json:"target_eps"`
	ActualEPS            *float64 `json:"actual_eps"`
	Modules              []Module `json:"modules"`
	Target               *Target  `json:"target"`
	GeneratedEventsTotal *int64   `json:"generated_events_total"`
	GeneratedBytesTotal  *int64   `json:"generated_bytes_total"`
	SendErrorsTotal      *int64   `json:"send_errors_total"`
	StartedAt            *string  `json:"started_at"`
	ElapsedSeconds       *float64 `json:"elapsed_seconds"`
	DurationSeconds      *int64   `json:"duration_seconds"`
	Error                *string  `json:"error"`
}

// Problem은 common.yaml의 Problem(RFC 9457)이다.
type Problem struct {
	Type      string         `json:"type"`
	Title     string         `json:"title"`
	Status    int            `json:"status"`
	Detail    string         `json:"detail,omitempty"`
	RequestID string         `json:"request_id,omitempty"`
	Errors    []*ProblemItem `json:"errors,omitempty"`
}

// ProblemItem은 common.yaml의 ProblemItem이다.
type ProblemItem struct {
	Reason  string `json:"reason"`
	Pointer string `json:"pointer,omitempty"`
	Field   string `json:"field,omitempty"`
}

// 문제 유형 URN. 등록부는 spec/openapi/common.yaml info.description §1이다.
//
// 422에는 등록된 공통 유형이 없다. 새 URN을 여기서 만들지 않고 RFC 9457의
// about:blank(= status만으로 판단한다)를 쓴다. Problem.type의 default와 같다.
const (
	ProblemBadRequest = "urn:problem:common.bad-request"
	ProblemBlank      = "about:blank"
)
