// Package tmpl은 로그 템플릿(줄 형식 + 필드별 생성기)의 모델과, 그것을 **할당 없는
// 생성 계획**으로 바꾸는 컴파일러다.
//
// 모양의 원본은 spec/openapi/loadgen.yaml의 Template·Generator 스키마다. 웹 화면과
// `loggen run --scenario`가 같은 JSON을 쓴다. 이 파일은 그 JSON을 Go 값으로 옮긴 것이다.
//
// 관련 문서: docs/plan/tasks/B3.md §결정 4, AGENTS.md §5.6(이벤트마다 할당·정규식 없음).
package tmpl

import (
	"bytes"
	"encoding/json"
	"fmt"
)

// 템플릿 ID의 두 출처. 내장은 log-schema.json에서 시작 때 만들고 읽기 전용이다.
const (
	SourceBuiltin = "builtin"
	SourceUser    = "user"

	BuiltinPrefix = "builtin:"
	UserPrefix    = "user:"
)

// 줄 형식 종류 (spec LineFormat.kind).
const (
	FormatCSV  = "csv"
	FormatLEEF = "leef"
	FormatKV   = "kv"
	FormatJSON = "json"
)

// Syslog 헤더 종류 (spec SyslogHeader.kind).
const (
	HeaderNone    = "none"
	HeaderRFC5424 = "rfc5424"
	HeaderRFC3164 = "rfc3164"
)

// Template은 로그 한 종류의 모양과 필드별 생성기다. spec의 Template과 같다.
type Template struct {
	ID          string        `json:"id"`
	Name        string        `json:"name"`
	Description string        `json:"description,omitempty"`
	BasedOn     *string       `json:"based_on,omitempty"`
	DeviceType  *string       `json:"device_type,omitempty"`
	ModuleID    *int64        `json:"module_id,omitempty"`
	Format      LineFormat    `json:"format"`
	Header      *SyslogHeader `json:"header,omitempty"`
	Fields      []Field       `json:"fields"`
	UpdatedAt   *string       `json:"updated_at,omitempty"`
}

// Source는 ID 접두어로 출처를 돌려준다.
func (t *Template) Source() string {
	if len(t.ID) >= len(BuiltinPrefix) && t.ID[:len(BuiltinPrefix)] == BuiltinPrefix {
		return SourceBuiltin
	}
	return SourceUser
}

// HeaderKind는 헤더가 없을 때 none을 돌려준다.
func (t *Template) HeaderKind() string {
	if t.Header == nil || t.Header.Kind == "" {
		return HeaderNone
	}
	return t.Header.Kind
}

// LineFormat은 줄 형식이다 (spec LineFormat).
type LineFormat struct {
	Kind        string      `json:"kind"`
	Delimiter   string      `json:"delimiter,omitempty"`
	Quote       string      `json:"quote,omitempty"`
	KVSeparator string      `json:"kv_separator,omitempty"`
	LEEF        *LEEFHeader `json:"leef,omitempty"`
	OmitEmpty   bool        `json:"omit_empty,omitempty"`
}

// LEEFHeader는 LEEF 머리 값이다.
type LEEFHeader struct {
	Version        string  `json:"version,omitempty"`
	Vendor         string  `json:"vendor,omitempty"`
	Product        string  `json:"product,omitempty"`
	ProductVersion string  `json:"product_version,omitempty"`
	EventID        string  `json:"event_id,omitempty"`
	EventIDField   *string `json:"event_id_field,omitempty"`
}

// SyslogHeader는 Syslog 헤더 설정이다 (spec SyslogHeader).
type SyslogHeader struct {
	Kind          string  `json:"kind"`
	Facility      *int    `json:"facility,omitempty"`
	Severity      *int    `json:"severity,omitempty"`
	Hostname      string  `json:"hostname,omitempty"`
	HostnameField *string `json:"hostname_field,omitempty"`
	AppName       string  `json:"app_name,omitempty"`
	MsgID         string  `json:"msgid,omitempty"`
}

// Field는 필드 하나다.
type Field struct {
	Name      string    `json:"name"`
	ValueType string    `json:"value_type,omitempty"`
	Generator Generator `json:"generator"`
}

// 필드 값 표시 (JSON에서 따옴표를 붙일지).
const (
	ValueString  = "string"
	ValueNumber  = "number"
	ValueBoolean = "boolean"
)

// 생성기 종류 (spec GeneratorKind).
const (
	KindFixed      = "fixed"
	KindEnum       = "enum"
	KindIntRange   = "int_range"
	KindFloatRange = "float_range"
	KindSequence   = "sequence"
	KindIP         = "ip"
	KindPort       = "port"
	KindTimestamp  = "timestamp"
	KindUUID       = "uuid"
	KindPattern    = "pattern"
	KindCharset    = "charset"
	KindDictionary = "dictionary"
	KindRef        = "ref"
)

// Kinds는 생성기 종류 전부다(화면 목록·검증용).
var Kinds = []string{
	KindFixed, KindEnum, KindIntRange, KindFloatRange, KindSequence, KindIP, KindPort,
	KindTimestamp, KindUUID, KindPattern, KindCharset, KindDictionary, KindRef,
}

// 분포 (spec Distribution).
const (
	DistUniform = "uniform"
	DistZipf    = "zipf"
)

// Weighted는 값과 상대 비율이다.
type Weighted struct {
	Value  string  `json:"value"`
	Weight float64 `json:"weight"`
}

// PortWeight는 포트와 상대 비율이다.
type PortWeight struct {
	Port   int     `json:"port"`
	Weight float64 `json:"weight"`
}

// Generator는 필드 하나를 채우는 방법이다. spec의 oneOf(discriminator: kind)를 그대로
// 옮겨, Kind에 맞는 포인터 하나만 채워진다.
//
// JSON을 읽을 때 **그 종류에 없는 키는 거절한다**(오타가 조용히 묻히지 않게, B1과 같다).
type Generator struct {
	Kind       string
	Fixed      *GenFixed
	Enum       *GenEnum
	IntRange   *GenIntRange
	FloatRange *GenFloatRange
	Sequence   *GenSequence
	IP         *GenIP
	Port       *GenPort
	Timestamp  *GenTimestamp
	UUID       *GenUUID
	Pattern    *GenPattern
	Charset    *GenCharset
	Dictionary *GenDictionary
	Ref        *GenRef
}

// GenFixed는 고정값이다.
type GenFixed struct {
	Kind  string `json:"kind"`
	Value string `json:"value"`
}

// GenEnum은 가중치 목록이다.
type GenEnum struct {
	Kind   string     `json:"kind"`
	Values []Weighted `json:"values"`
	Group  *string    `json:"group,omitempty"`
}

// GenIntRange는 정수 범위다(max 포함).
type GenIntRange struct {
	Kind         string  `json:"kind"`
	Min          int64   `json:"min"`
	Max          int64   `json:"max"`
	Distribution string  `json:"distribution,omitempty"`
	ZipfS        float64 `json:"zipf_s,omitempty"`
}

// GenFloatRange는 실수 범위다.
type GenFloatRange struct {
	Kind     string  `json:"kind"`
	Min      float64 `json:"min"`
	Max      float64 `json:"max"`
	Decimals *int    `json:"decimals,omitempty"`
}

// GenSequence는 워커별 순번이다.
type GenSequence struct {
	Kind   string `json:"kind"`
	Start  *int64 `json:"start,omitempty"`
	Step   *int64 `json:"step,omitempty"`
	Stride *int64 `json:"stride,omitempty"`
	WrapAt *int64 `json:"wrap_at,omitempty"`
	Pad    int    `json:"pad,omitempty"`
}

// GenIP는 CIDR 안의 주소 풀이다.
type GenIP struct {
	Kind         string   `json:"kind"`
	CIDR         []string `json:"cidr,omitempty"`
	Cardinality  *int     `json:"cardinality,omitempty"`
	Distribution string   `json:"distribution,omitempty"`
	ZipfS        float64  `json:"zipf_s,omitempty"`
	Group        *string  `json:"group,omitempty"`
}

// GenPort는 포트 분포다.
type GenPort struct {
	Kind        string       `json:"kind"`
	Values      []PortWeight `json:"values,omitempty"`
	RandomRatio float64      `json:"random_ratio,omitempty"`
	RandomMin   *int         `json:"random_min,omitempty"`
	RandomMax   *int         `json:"random_max,omitempty"`
}

// GenTimestamp는 시각이다.
type GenTimestamp struct {
	Kind             string  `json:"kind"`
	Source           string  `json:"source,omitempty"`
	Start            *string `json:"start,omitempty"`
	End              *string `json:"end,omitempty"`
	OffsetMS         int64   `json:"offset_ms,omitempty"`
	JitterMS         int64   `json:"jitter_ms,omitempty"`
	Layout           string  `json:"layout"`
	Pattern          string  `json:"pattern,omitempty"`
	UTCOffsetMinutes int     `json:"utc_offset_minutes,omitempty"`
}

// GenUUID는 버전 4 모양의 UUID다.
type GenUUID struct {
	Kind  string `json:"kind"`
	Upper bool   `json:"upper,omitempty"`
}

// GenPattern은 문자 패턴이다(정규식 아님).
type GenPattern struct {
	Kind         string  `json:"kind"`
	Pattern      string  `json:"pattern"`
	Cardinality  *int    `json:"cardinality,omitempty"`
	Distribution string  `json:"distribution,omitempty"`
	ZipfS        float64 `json:"zipf_s,omitempty"`
	Group        *string `json:"group,omitempty"`
}

// GenCharset은 문자 집합 + 길이다.
type GenCharset struct {
	Kind         string  `json:"kind"`
	Charset      string  `json:"charset,omitempty"`
	Chars        string  `json:"chars,omitempty"`
	MinLength    int     `json:"min_length"`
	MaxLength    int     `json:"max_length"`
	Cardinality  *int    `json:"cardinality,omitempty"`
	Distribution string  `json:"distribution,omitempty"`
	Group        *string `json:"group,omitempty"`
}

// GenDictionary는 스키마 사전의 값이다.
type GenDictionary struct {
	Kind    string     `json:"kind"`
	Name    string     `json:"name"`
	Emit    string     `json:"emit,omitempty"`
	Weights []Weighted `json:"weights,omitempty"`
}

// GenRef는 같은 이벤트의 앞 필드 값 복사다.
type GenRef struct {
	Kind  string `json:"kind"`
	Field string `json:"field"`
}

// UnmarshalJSON은 kind를 먼저 읽고 그 종류의 구조체로 엄격하게 읽는다.
func (g *Generator) UnmarshalJSON(data []byte) error {
	var head struct {
		Kind string `json:"kind"`
	}
	if err := json.Unmarshal(data, &head); err != nil {
		return fmt.Errorf("생성기: %w", err)
	}
	*g = Generator{Kind: head.Kind}
	var target any
	switch head.Kind {
	case KindFixed:
		g.Fixed = &GenFixed{}
		target = g.Fixed
	case KindEnum:
		g.Enum = &GenEnum{}
		target = g.Enum
	case KindIntRange:
		g.IntRange = &GenIntRange{}
		target = g.IntRange
	case KindFloatRange:
		g.FloatRange = &GenFloatRange{}
		target = g.FloatRange
	case KindSequence:
		g.Sequence = &GenSequence{}
		target = g.Sequence
	case KindIP:
		g.IP = &GenIP{}
		target = g.IP
	case KindPort:
		g.Port = &GenPort{}
		target = g.Port
	case KindTimestamp:
		g.Timestamp = &GenTimestamp{}
		target = g.Timestamp
	case KindUUID:
		g.UUID = &GenUUID{}
		target = g.UUID
	case KindPattern:
		g.Pattern = &GenPattern{}
		target = g.Pattern
	case KindCharset:
		g.Charset = &GenCharset{}
		target = g.Charset
	case KindDictionary:
		g.Dictionary = &GenDictionary{}
		target = g.Dictionary
	case KindRef:
		g.Ref = &GenRef{}
		target = g.Ref
	default:
		return fmt.Errorf("생성기 종류 %q를 모른다 (쓸 수 있는 값: %v)", head.Kind, Kinds)
	}
	dec := json.NewDecoder(bytes.NewReader(data))
	dec.DisallowUnknownFields()
	if err := dec.Decode(target); err != nil {
		return fmt.Errorf("생성기 %s: %w", head.Kind, err)
	}
	return nil
}

// MarshalJSON은 채워진 종류 하나만 쓴다.
func (g Generator) MarshalJSON() ([]byte, error) {
	v := g.variant()
	if v == nil {
		return nil, fmt.Errorf("생성기 %q에 내용이 없다", g.Kind)
	}
	return json.Marshal(v)
}

// variant는 Kind에 맞는 구조체를 돌려준다. 구조체의 kind 칸을 Kind로 맞춘다.
func (g *Generator) variant() any {
	switch g.Kind {
	case KindFixed:
		if g.Fixed != nil {
			g.Fixed.Kind = g.Kind
			return g.Fixed
		}
	case KindEnum:
		if g.Enum != nil {
			g.Enum.Kind = g.Kind
			return g.Enum
		}
	case KindIntRange:
		if g.IntRange != nil {
			g.IntRange.Kind = g.Kind
			return g.IntRange
		}
	case KindFloatRange:
		if g.FloatRange != nil {
			g.FloatRange.Kind = g.Kind
			return g.FloatRange
		}
	case KindSequence:
		if g.Sequence != nil {
			g.Sequence.Kind = g.Kind
			return g.Sequence
		}
	case KindIP:
		if g.IP != nil {
			g.IP.Kind = g.Kind
			return g.IP
		}
	case KindPort:
		if g.Port != nil {
			g.Port.Kind = g.Kind
			return g.Port
		}
	case KindTimestamp:
		if g.Timestamp != nil {
			g.Timestamp.Kind = g.Kind
			return g.Timestamp
		}
	case KindUUID:
		if g.UUID != nil {
			g.UUID.Kind = g.Kind
			return g.UUID
		}
	case KindPattern:
		if g.Pattern != nil {
			g.Pattern.Kind = g.Kind
			return g.Pattern
		}
	case KindCharset:
		if g.Charset != nil {
			g.Charset.Kind = g.Kind
			return g.Charset
		}
	case KindDictionary:
		if g.Dictionary != nil {
			g.Dictionary.Kind = g.Kind
			return g.Dictionary
		}
	case KindRef:
		if g.Ref != nil {
			g.Ref.Kind = g.Kind
			return g.Ref
		}
	}
	return nil
}

// group은 생성기가 속한 무리 이름이다(없으면 "").
func (g *Generator) group() string {
	var p *string
	switch g.Kind {
	case KindIP:
		p = g.IP.Group
	case KindEnum:
		p = g.Enum.Group
	case KindPattern:
		p = g.Pattern.Group
	case KindCharset:
		p = g.Charset.Group
	}
	if p == nil {
		return ""
	}
	return *p
}

// 생성기 생성 도우미. 내장 템플릿 변환과 테스트가 쓴다.

// Fixed는 고정값 생성기다.
func Fixed(v string) Generator {
	return Generator{Kind: KindFixed, Fixed: &GenFixed{Value: v}}
}

// Ptr은 값의 포인터를 돌려준다(선택 칸을 채울 때).
func Ptr[T any](v T) *T { return &v }

// Limits는 도구가 받는 상한이다 (spec Limits). 화면도 같은 값을 받는다.
const (
	MaxFields      = 256
	MaxEnumValues  = 4096
	MaxCardinality = 1_000_000
	MaxStringBytes = 4096
	MaxPatternLen  = 256
	MaxGroupName   = 32
	MaxFieldName   = 64
	MaxNameLen     = 128
)
