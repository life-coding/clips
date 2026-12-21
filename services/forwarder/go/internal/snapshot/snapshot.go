// Package snapshot은 전송 설정 스냅샷(spec/openapi/forwarding.yaml ForwardingSnapshot)의 모양·상한·무결성을 본다.
//
// 스냅샷은 server가 PostgreSQL에서 만들어 GET /internal/forwarding/snapshot으로 준다(forwarding.md §4.9, FW-D7).
// 여기서는 **스냅샷 전체**의 검증만 한다(본문 크기, digest, 켜진 규칙 상한, 규칙 번호 중복). 규칙 하나하나의 검증(범위 IR,
// TLS 자료)은 적용하는 쪽(app)이 규칙별로 해서 실패한 규칙만 앞 판을 유지한다(§4.9 "적용").
package snapshot

import (
	"encoding/json"
	"fmt"
	"strconv"
)

// 실패 분류 (ForwardingApplyReport.reason).
const (
	ReasonDigestMismatch = "digest_mismatch"
	ReasonTooLarge       = "snapshot_too_large"
	ReasonInvalid        = "invalid_snapshot"
	ReasonInternal       = "internal"
)

// 상한 (forwarding.yaml "상한"과 각 스키마의 maxItems).
const (
	// DefaultMaxBytes는 스냅샷 본문 상한이다(forwarding.yaml "상한": 16 MiB).
	DefaultMaxBytes = 16 << 20

	maxRules         = 256
	maxDevices       = 10000
	maxDeviceTypes   = 2000
	maxLogTypeFields = 65536
)

// Snapshot은 ForwardingSnapshot이다.
//
// 모르는 칸은 **무시한다**(DisallowUnknownFields를 쓰지 않는다). forwarding.yaml은 같은 메이저 버전에서 칸 추가를
// 허용하고 "server와 forwarder가 따로 올라갈 수 있다"고 한다 — 새 server의 칸 하나로 옛 forwarder가 설정을 통째로
// 거절하면 전송이 멈춘다. 무결성은 digest가 본문 전체(모르는 칸 포함)를 덮으므로 약해지지 않는다.
type Snapshot struct {
	Revision        uint64          `json:"revision"`
	CreatedAt       string          `json:"created_at"`
	MaxEnabledRules int             `json:"max_enabled_rules"`
	Rules           []Rule          `json:"rules"`
	Devices         []Device        `json:"devices"`
	DeviceTypes     []DeviceType    `json:"device_types"`
	LogTypeFields   []LogTypeField  `json:"log_type_fields"`
	Digest          string          `json:"digest"`
	Raw             json.RawMessage `json:"-"`
}

// Rule은 SnapshotForwardRule이다. server가 기본값을 모두 채웠다.
type Rule struct {
	RuleID          int64           `json:"rule_id"`
	TenantID        uint32          `json:"tenant_id"`
	Name            string          `json:"name"`
	Enabled         bool            `json:"enabled"`
	Stream          string          `json:"stream"`
	Dest            Dest            `json:"dest"`
	Scope           json.RawMessage `json:"scope"`
	Format          Format          `json:"format"`
	Framing         *string         `json:"framing"`
	MaxMessageBytes int             `json:"max_message_bytes"`
	CatchupMaxEPS   int64           `json:"catchup_max_eps"`
}

// Dest는 대상이다.
type Dest struct {
	Host     string `json:"host"`
	Port     int    `json:"port"`
	Protocol string `json:"protocol"`
	TLS      *TLS   `json:"tls"`
}

// TLS는 TLS 자료다. ClientKeyPEM은 **비밀**이다 — 로그·오류·지표·보고에 넣지 않는다(FW-N9). String은 가린다.
type TLS struct {
	CAPEM         *string `json:"ca_pem"`
	ClientCertPEM *string `json:"client_cert_pem"`
	ClientKeyPEM  *string `json:"client_key_pem"`
	ServerName    string  `json:"server_name"`
}

// String은 비밀 값을 가린 모양이다. %v로 찍혀도 키가 새지 않게 한다(docs/coding-rules.md §3.4).
func (t TLS) String() string {
	return fmt.Sprintf("TLS{ca:%t cert:%t key:%t server_name:%q}",
		t.CAPEM != nil, t.ClientCertPEM != nil, t.ClientKeyPEM != nil, t.ServerName)
}

// Format은 ForwardFormat이다.
type Format struct {
	Kind   string        `json:"kind"`
	Syslog *SyslogFormat `json:"syslog"`
	JSON   *JSONFormat   `json:"json"`
}

// SyslogFormat은 syslog 감싸기 옵션이다.
type SyslogFormat struct {
	RFC      string `json:"rfc"`
	Facility *int   `json:"facility"`
}

// JSONFormat은 정규화 JSON 옵션이다.
type JSONFormat struct {
	IncludeRaw bool `json:"include_raw"`
}

// Device는 장비 이름 표의 한 줄이다.
type Device struct {
	ID       uint64  `json:"id"`
	TenantID uint32  `json:"tenant_id"`
	Name     string  `json:"name"`
	SourceIP *string `json:"source_ip"`
}

// DeviceType은 장비 유형 코드 → 이름이다.
type DeviceType struct {
	Code uint32 `json:"code"`
	Name string `json:"name"`
}

// LogTypeField는 사용자 등록 로그 유형의 필드 번호 → 이름·OCSF 경로다.
type LogTypeField struct {
	FieldID  uint32  `json:"field_id"`
	Name     string  `json:"name"`
	OCSFPath *string `json:"ocsf_path"`
}

// Failure는 스냅샷 전체를 적용하지 못한 이유다. Detail은 사람이 읽는 한 줄이고 비밀 값·원본을 담지 않는다.
type Failure struct {
	Reason string
	Detail string
}

func (f *Failure) Error() string { return f.Reason + ": " + f.Detail }

func fail(reason, format string, args ...any) *Failure {
	return &Failure{Reason: reason, Detail: fmt.Sprintf(format, args...)}
}

// Decode는 본문을 읽고 모양·상한·무결성을 본다. 실패여도 리비전을 읽었으면 스냅샷을 함께 돌려준다(보고에 리비전을 적으려고).
// 호출자는 f == nil일 때만 스냅샷을 쓴다.
func Decode(body []byte, maxBytes int64) (*Snapshot, *Failure) {
	if int64(len(body)) > maxBytes {
		return nil, fail(ReasonTooLarge, "본문 %d바이트가 상한 %d를 넘는다", len(body), maxBytes)
	}
	var s Snapshot
	if err := json.Unmarshal(body, &s); err != nil {
		peek := &Snapshot{}
		var top map[string]json.RawMessage
		if json.Unmarshal(body, &top) == nil {
			_ = json.Unmarshal(top["revision"], &peek.Revision) //nolint:errcheck // 보고용. 못 읽으면 0
		}
		return peek, fail(ReasonInvalid, "스냅샷 모양이 맞지 않다: %v", err)
	}
	digest, err := Digest(body)
	if err != nil {
		return &s, fail(ReasonInvalid, "digest를 계산할 수 없다: %v", err)
	}
	if digest != s.Digest {
		return &s, fail(ReasonDigestMismatch, "다시 계산한 digest가 다르다")
	}
	if f := s.validate(); f != nil {
		return &s, f
	}
	s.Raw = body
	return &s, nil
}

// validate는 스냅샷 전체에 걸린 상한과 불변식을 본다(규칙 하나의 검증은 app이 한다).
func (s *Snapshot) validate() *Failure {
	switch {
	case len(s.Rules) > maxRules:
		return fail(ReasonInvalid, "rules %d개가 상한 %d를 넘는다", len(s.Rules), maxRules)
	case len(s.Devices) > maxDevices:
		return fail(ReasonInvalid, "devices %d대가 상한 %d를 넘는다", len(s.Devices), maxDevices)
	case len(s.DeviceTypes) > maxDeviceTypes:
		return fail(ReasonInvalid, "device_types %d개가 상한 %d를 넘는다", len(s.DeviceTypes), maxDeviceTypes)
	case len(s.LogTypeFields) > maxLogTypeFields:
		return fail(ReasonInvalid, "log_type_fields %d개가 상한 %d를 넘는다", len(s.LogTypeFields), maxLogTypeFields)
	case s.MaxEnabledRules < 1:
		return fail(ReasonInvalid, "max_enabled_rules가 1보다 작다")
	}
	seen := make(map[int64]bool, len(s.Rules))
	enabled := 0
	for i := range s.Rules {
		r := &s.Rules[i]
		if r.RuleID < 1 {
			return fail(ReasonInvalid, "rules[%d].rule_id가 1보다 작다", i)
		}
		if seen[r.RuleID] {
			// 소비자 이름 forward-<rule_id>가 겹치면 offset 파일 하나를 두 규칙이 나눠 쓴다(streams.md §2).
			return fail(ReasonInvalid, "rule_id %d가 두 번 나온다", r.RuleID)
		}
		seen[r.RuleID] = true
		if r.Enabled {
			enabled++
		}
	}
	if enabled > s.MaxEnabledRules {
		// FW-D4: forwarder는 스냅샷 검증 때 다시 본다. 넘으면 적용하지 않는다(forwarding.yaml max_enabled_rules).
		return fail(ReasonInvalid, "켜진 규칙 %d개가 상한 %d를 넘는다", enabled, s.MaxEnabledRules)
	}
	return nil
}

// ConsumerName은 규칙의 Journal 소비자 이름이다(forwarding.md §4.1: forward-<ruleId>).
// ruleID는 숫자라 소비자 문자 규칙([a-z0-9][a-z0-9_-]{0,63})을 늘 지키고 경로 조작이 될 수 없다.
func ConsumerName(ruleID int64) string { return "forward-" + strconv.FormatInt(ruleID, 10) }
