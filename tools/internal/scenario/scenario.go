// Package scenario는 시나리오 파일(화면과 `loggen run --scenario`가 함께 쓰는 형식)의 모델·읽기·
// 점검이다. 모양의 원본은 spec/openapi/loadgen.yaml의 Scenario 스키마다.
//
// 관련 문서: docs/plan/tasks/B3.md §결정 5.
package scenario

import (
	"bytes"
	"encoding/json"
	"fmt"
	"io"

	"github.com/life-coding/clips/tools/internal/tmpl"
)

// FormatVersion은 이 패키지가 읽는 시나리오 형식 버전이다.
const FormatVersion = 1

// 상한 (spec Limits).
const (
	MaxTargets   = 16
	MaxMix       = 64
	MaxSteps     = 64
	MaxEPS       = 10_000_000
	MaxFileBytes = 1 << 20
	MaxWorkers   = 64
	MaxTemplates = 64
)

// Scenario는 시나리오 하나다.
type Scenario struct {
	FormatVersion int             `json:"format_version"`
	ID            string          `json:"id,omitempty"`
	Name          string          `json:"name"`
	Description   string          `json:"description,omitempty"`
	Seed          *uint64         `json:"seed,omitempty"`
	Targets       []TargetEntry   `json:"targets"`
	Mix           []MixEntry      `json:"mix"`
	Rate          RatePlan        `json:"rate"`
	Stop          *StopCondition  `json:"stop,omitempty"`
	TimeRange     *TimeRange      `json:"time_range,omitempty"`
	Counters      *CounterPlan    `json:"counters,omitempty"`
	Options       *RunOptions     `json:"options,omitempty"`
	Verify        *VerifySpec     `json:"verify,omitempty"`
	Templates     []tmpl.Template `json:"templates,omitempty"`
	UpdatedAt     *string         `json:"updated_at,omitempty"`
}

// Target은 보낼 대상이다 (spec Target).
type Target struct {
	ID         string      `json:"id,omitempty"`
	Name       string      `json:"name"`
	Protocol   string      `json:"protocol"`
	Host       string      `json:"host"`
	Port       int         `json:"port"`
	SourceIP   *string     `json:"source_ip,omitempty"`
	TCPFraming string      `json:"tcp_framing,omitempty"`
	TLS        *TargetTLS  `json:"tls,omitempty"`
	HTTP       *TargetHTTP `json:"http,omitempty"`
	Workers    int         `json:"workers,omitempty"`
	Weight     float64     `json:"weight,omitempty"`
}

// TargetTLS는 TLS 대상의 검증 설정이다. 검증을 끄는 옵션은 없다(docs/coding-rules.md §3.6).
type TargetTLS struct {
	CAFile     string `json:"ca_file,omitempty"`
	ServerName string `json:"server_name,omitempty"`
}

// TargetHTTP는 HTTP 수집 대상 설정이다.
type TargetHTTP struct {
	Path            string `json:"path,omitempty"`
	Gzip            bool   `json:"gzip,omitempty"`
	MaxRequestBytes int    `json:"max_request_bytes,omitempty"`
	MaxLines        int    `json:"max_lines,omitempty"`
}

// 프로토콜 (spec TargetProtocol).
const (
	ProtoUDP   = "udp"
	ProtoTCP   = "tcp"
	ProtoTLS   = "tls"
	ProtoHTTP  = "http"
	ProtoHTTPS = "https"
)

// TargetRef는 저장한 대상의 ID와 비율이다.
type TargetRef struct {
	TargetID string  `json:"target_id"`
	Weight   float64 `json:"weight,omitempty"`
}

// TargetEntry는 저장한 대상 참조 또는 대상 정의다(spec oneOf). 둘 중 하나만 채워진다.
type TargetEntry struct {
	Ref *TargetRef
	Def *Target
}

// UnmarshalJSON은 target_id가 있으면 참조, 아니면 정의로 읽는다. 둘 다 모르는 키는 거절한다.
func (e *TargetEntry) UnmarshalJSON(data []byte) error {
	var probe map[string]json.RawMessage
	if err := json.Unmarshal(data, &probe); err != nil {
		return err
	}
	*e = TargetEntry{}
	if _, ok := probe["target_id"]; ok {
		e.Ref = &TargetRef{}
		return strictDecode(data, e.Ref)
	}
	e.Def = &Target{}
	return strictDecode(data, e.Def)
}

// MarshalJSON은 채워진 쪽을 쓴다.
func (e TargetEntry) MarshalJSON() ([]byte, error) {
	if e.Ref != nil {
		return json.Marshal(e.Ref)
	}
	return json.Marshal(e.Def)
}

// MixEntry는 템플릿 하나와 비율, 이 시나리오에서만 바꾸는 생성기다.
type MixEntry struct {
	Template  string                    `json:"template"`
	Weight    float64                   `json:"weight"`
	Overrides map[string]tmpl.Generator `json:"overrides,omitempty"`
}

// 속도 모드 (spec RatePlan).
const (
	RateConstant  = "constant"
	RateSteps     = "steps"
	RateUnlimited = "unlimited"
)

// RatePlan은 속도 계획이다. Mode에 맞는 칸만 쓴다(Validate가 다른 모드의 칸을 거절한다).
type RatePlan struct {
	Mode          string `json:"mode"`
	EPS           int64  `json:"eps,omitempty"`
	Burst         *int64 `json:"burst,omitempty"`
	Steps         []Step `json:"steps,omitempty"`
	WarmupSeconds int    `json:"warmup_seconds,omitempty"`
}

// Step은 단계 부하의 한 단계다.
type Step struct {
	EPS             int64  `json:"eps"`
	DurationSeconds int    `json:"duration_seconds"`
	Label           string `json:"label,omitempty"`
}

// StopCondition은 끝 조건이다. 먼저 닿는 쪽에서 멈춘다.
type StopCondition struct {
	DurationSeconds *int64 `json:"duration_seconds,omitempty"`
	Count           *int64 `json:"count,omitempty"`
}

// TimeRange는 과거 구간 채우기 구간이다(RFC 3339).
type TimeRange struct {
	Start string `json:"start"`
	End   string `json:"end"`
}

// RunOptions는 실행 옵션이다.
type RunOptions struct {
	BatchSize      int     `json:"batch_size,omitempty"`
	ProbeTrailer   bool    `json:"probe_trailer,omitempty"`
	HeaderOverride *string `json:"header_override,omitempty"`
}

// VerifySpec은 저장 건수 대조 설정이다 (spec VerifySpec).
type VerifySpec struct {
	Enabled      bool         `json:"enabled,omitempty"`
	Query        *VerifyQuery `json:"query,omitempty"`
	DeviceIDs    []int64      `json:"device_ids,omitempty"`
	TimeField    string       `json:"time_field,omitempty"`
	GraceSeconds *int         `json:"grace_seconds,omitempty"`
	ByModule     *bool        `json:"by_module,omitempty"`
}

// VerifyQuery는 질의 server 설정이다. Token은 요청 본문에서만 받고 저장·기록하지 않는다.
type VerifyQuery struct {
	BaseURL   *string `json:"base_url,omitempty"`
	Engine    *string `json:"engine,omitempty"`
	Token     *string `json:"token,omitempty"`
	TLSCAFile *string `json:"tls_ca_file,omitempty"`
}

// Grace는 grace_seconds(기본 30초)다.
func (v *VerifySpec) Grace() int {
	if v == nil || v.GraceSeconds == nil {
		return 30
	}
	return *v.GraceSeconds
}

// WithoutSecrets는 질의 토큰을 뺀 복사본이다. 저장·이력·내보내기 전에 부른다.
func (s *Scenario) WithoutSecrets() *Scenario {
	c := *s
	if s.Verify != nil {
		v := *s.Verify
		if v.Query != nil {
			q := *v.Query
			q.Token = nil
			v.Query = &q
		}
		c.Verify = &v
	}
	return &c
}

// Read는 시나리오 JSON을 엄격하게 읽는다(모르는 필드 거절, 1 MiB 상한).
func Read(r io.Reader) (*Scenario, error) {
	raw, err := io.ReadAll(io.LimitReader(r, MaxFileBytes+1))
	if err != nil {
		return nil, fmt.Errorf("시나리오 읽기: %w", err)
	}
	if len(raw) > MaxFileBytes {
		return nil, fmt.Errorf("시나리오가 %d바이트 상한을 넘는다", MaxFileBytes)
	}
	var s Scenario
	if err := strictDecode(raw, &s); err != nil {
		return nil, fmt.Errorf("시나리오: %w", err)
	}
	return &s, nil
}

func strictDecode(data []byte, v any) error {
	dec := json.NewDecoder(bytes.NewReader(data))
	dec.DisallowUnknownFields()
	if err := dec.Decode(v); err != nil {
		return err
	}
	if dec.More() {
		return fmt.Errorf("JSON 값 뒤에 다른 내용이 있다")
	}
	return nil
}
