// Package metrics는 forwarder의 GET /internal/metrics 응답 모양(spec/openapi/ops-metrics.yaml ProcessMetrics의
// forwarding·consumers 묶음)과 지연 분위수 계산을 둔다. 모르는 값은 0이 아니라 null이다(ops-metrics.yaml Count·Rate).
package metrics

// ProcessName은 ops-metrics.yaml ProcessName이다. 제품명 접두어를 붙이지 않는다(ADR-0008).
const ProcessName = "forwarder"

// Process는 ProcessMetrics 중 forwarder가 아는 묶음만 담는다(모르는 묶음은 생략한다).
type Process struct {
	Process       string        `json:"process"`
	CollectedAt   string        `json:"collected_at"`
	StartedAt     *string       `json:"started_at"`
	WindowSeconds float64       `json:"window_seconds"`
	Consumers     []ConsumerLag `json:"consumers,omitempty"`
	Forwarding    *Forwarder    `json:"forwarding,omitempty"`
}

// ConsumerLag는 ops-metrics.yaml ConsumerLag다(규칙 소비자 forward-<rule_id> 행).
type ConsumerLag struct {
	Stream              string   `json:"stream"`
	Consumer            string   `json:"consumer"`
	Required            bool     `json:"required"`
	CommittedNextOffset *uint64  `json:"committed_next_offset"`
	HeadNextOffset      *uint64  `json:"head_next_offset"`
	LagRecords          *uint64  `json:"lag_records"`
	LagSeconds          *float64 `json:"lag_seconds"`
}

// Forwarder는 ForwarderMetrics다.
type Forwarder struct {
	AppliedRevision *uint64    `json:"applied_revision"`
	Rules           []RuleView `json:"rules"`
}

// RuleView는 ForwardRuleMetrics다. 규칙 이름·대상 주소는 담지 않는다(server가 규칙 표에서 붙인다).
type RuleView struct {
	RuleID                int64    `json:"rule_id"`
	State                 string   `json:"state"`
	SentRecordsTotal      *uint64  `json:"sent_records_total"`
	SentBytesTotal        *uint64  `json:"sent_bytes_total"`
	EPS                   *float64 `json:"eps"`
	BytesPerSec           *float64 `json:"bytes_per_sec"`
	LagRecords            *uint64  `json:"lag_records"`
	LagSeconds            *float64 `json:"lag_seconds"`
	HoldRatio             *float64 `json:"hold_ratio"`
	SendErrorsTotal       *uint64  `json:"send_errors_total"`
	LastError             *string  `json:"last_error"`
	LastErrorAt           *string  `json:"last_error_at"`
	DisconnectedSince     *string  `json:"disconnected_since"`
	TruncatedRecordsTotal *uint64  `json:"truncated_records_total"`
	SanitizedRecordsTotal *uint64  `json:"sanitized_records_total"`
	FilteredRecordsTotal  *uint64  `json:"filtered_records_total"`
	GapsTotal             *uint64  `json:"gaps_total"`
	Gaps                  []Gap    `json:"gaps"`
	E2ELatencyP95Ms       *float64 `json:"e2e_latency_p95_ms"`
}

// Gap은 JournalGap(잃은 구간)이다. Generation은 세대 ID를 소문자 16진수 32자로 쓴 것이고 모르면 nil(null)이다(S29).
type Gap struct {
	Generation *string `json:"generation"`
	FromOffset uint64  `json:"from_offset"`
	ToOffset   uint64  `json:"to_offset"`
	Records    uint64  `json:"records"`
	FromTime   *string `json:"from_time"`
	ToTime     *string `json:"to_time"`
	DetectedAt string  `json:"detected_at"`
}

// 규칙 상태 (ops-metrics.yaml ForwardRuleState).
const (
	StateSending      = "sending"
	StateCatchingUp   = "catching_up"
	StateReconnecting = "reconnecting"
	StatePaused       = "paused"
	StateError        = "error"
)
