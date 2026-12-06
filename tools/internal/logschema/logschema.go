// Package logschema는 schema/log-schema.json을 읽어 로그 생성에 필요한 만큼만
// 정규화한다.
//
// 흐름 A의 파서 정의·코드 생성이 나오기 전까지 쓰는 임시 통로다 (작업 B1 §입력).
// A1이 병합되면 이 패키지는 생성된 정의를 읽도록 교체한다. 그래서 여기서는
// 공통 모델 매핑이나 field_id를 다루지 않는다. **원천을 고치지 않는다.**
package logschema

import (
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"

	"github.com/life-coding/clips/tools/internal/safepath"
)

// Type은 생성에 필요한 최소 타입 집합이다.
//
// 표준 타입 집합과 표기 매핑표의 주인은 흐름 A다 (A1 §1). 여기 있는 표는
// PoC 10개 모듈이 쓰는 표기만 담은 사본이며, A1 병합 후 버린다.
type Type string

const (
	TypeString     Type = "string"
	TypeInt        Type = "int"
	TypeFloat      Type = "double"
	TypeIP         Type = "ip"
	TypeCountry    Type = "country"
	TypeTimestamp  Type = "timestamp"
	TypeIntList    Type = "int64[]"
	TypeObjectList Type = "object[]"
)

// rawTypes는 원천의 타입 표기 → Type 매핑이다.
//
// 매핑에 없는 표기는 조용히 string으로 떨어뜨리지 않고 오류로 만든다 (A1 §1).
var rawTypes = map[string]Type{
	"string":  TypeString,
	"문자열":     TypeString,
	"유형":      TypeString,
	"숫자":      TypeInt,
	"number":  TypeInt,
	"int":     TypeInt,
	"long":    TypeInt,
	"double":  TypeFloat,
	"ip":      TypeIP,
	"ip 타입":   TypeIP,
	"country": TypeCountry,

	"datetime": TypeTimestamp,
	"number[]": TypeIntList,
	"object[]": TypeObjectList,
}

// FormatKind는 한 줄을 조립하는 방식이다.
type FormatKind string

const (
	// FormatCSV는 구분자로 필드를 순서대로 이어 붙인다. 빈 값은 빈 칸으로 둔다.
	FormatCSV FormatKind = "csv"
	// FormatLEEF2는 LEEF 2.0 헤더 + 구분자로 나눈 key=value다.
	FormatLEEF2 FormatKind = "leef2"
)

// Format은 모듈 하나의 줄 포맷이다. logFormat.sourceText에서 읽는다.
type Format struct {
	Kind       FormatKind
	Delimiter  byte // CSV의 필드 구분자, LEEF의 속성 구분자
	Syslog5424 bool // RFC 5424 헤더를 앞에 붙이는 모듈인지
	SourceText string
}

// Field는 로그 필드 하나다. 순서가 CSV의 필드 순서다.
type Field struct {
	Section     string // "header" 또는 "data". LEEF는 이 값으로 헤더와 속성을 가른다
	Name        string
	Display     string
	SearchIndex string
	Type        Type
	RawType     string
	Example     string
	Description string
}

// Module은 로그 종류 하나다.
type Module struct {
	Key    string // log-schema.json의 키. 예: "traffic_allow"
	LogID  string // 원천의 logId. 숫자가 아닐 수 있다. 예: "event"
	Device string // 원천의 device 문자열(장비 유형 name). 예: "NGFW"
	Format Format
	Fields []Field

	// NumericID는 LogID를 uint32로 읽은 값이다. 숫자가 아니면 HasNumericID가 false다.
	//
	// 제어 API의 LoadgenModule.module_id는 integer다
	// (spec/openapi/ops-metrics.yaml). 숫자 코드가 없는 모듈은 그 API로 지정할 수
	// 없다. 코드 사전의 주인은 흐름 A이므로 여기서 값을 만들어내지 않는다.
	NumericID    uint32
	HasNumericID bool
}

// DeviceTypes는 device 문자열을 쉼표로 끊은 목록이다. 예: ["NGFW"].
func (m *Module) DeviceTypes() []string {
	parts := strings.Split(m.Device, ",")
	out := make([]string, 0, len(parts))
	for _, p := range parts {
		if p = strings.TrimSpace(p); p != "" {
			out = append(out, p)
		}
	}
	return out
}

// Registry는 원천 파일 하나다.
type Registry struct {
	Path    string
	modules map[string]*Module
}

// Modules는 모든 모듈을 키 순서로 돌려준다. 호출자는 고치지 않는다(내장 템플릿 목록, B3).
func (r *Registry) Modules() []*Module {
	out := make([]*Module, 0, len(r.modules))
	for _, m := range r.modules {
		out = append(out, m)
	}
	sort.Slice(out, func(i, j int) bool { return out[i].Key < out[j].Key })
	return out
}

// PoCModules는 PoC 대상 7개 모듈의 키다 (docs/plan/tasks/A1.md, A8에서 TG 3개를 지웠다).
//
// 순서는 A1의 표와 같게 둔다. loggen의 기본 구성이 이 순서를 쓴다.
var PoCModules = []string{
	"traffic_allow",
	"traffic_deny",
	"security_ips",
	"dpxIps",
	"Attack_Start",
	"Attack_End",
	"Aips_Event",
}

type rawModule struct {
	LogName   string `json:"logName"`
	LogID     any    `json:"logId"`
	ModuleID  string `json:"moduleId"`
	Device    string `json:"device"`
	LogFormat struct {
		SourceText string `json:"sourceText"`
	} `json:"logFormat"`
	Fields []struct {
		Section     string `json:"section"`
		FieldName   string `json:"fieldName"`
		DisplayName string `json:"displayName"`
		SearchIndex string `json:"searchIndex"`
		Type        string `json:"type"`
		Example     string `json:"example"`
		Description string `json:"description"`
	} `json:"fields"`
}

// Load는 log-schema.json을 읽는다. 모듈 해석은 Module에서 게으르게 한다.
//
// path는 CLI 플래그나 FindPath가 준 값이다. 로그 내용으로 경로를 만드는 곳은
// 없다. 그래도 보통 파일인지 확인한다 (docs/coding-rules.md §3.1).
func Load(path string) (*Registry, error) {
	abs, err := safepath.ValidateExistingFile(path)
	if err != nil {
		return nil, fmt.Errorf("log-schema: %w", err)
	}
	b, err := os.ReadFile(abs) //nolint:gosec // G304: safepath.ValidateExistingFile이 검증한 설정 경로다
	if err != nil {
		return nil, fmt.Errorf("log-schema %s 읽기: %w", abs, err)
	}
	return Parse(abs, b)
}

// Parse는 이미 읽은 log-schema.json 내용으로 Registry를 만든다. name은 표시용 출처다
// (바이너리에 넣은 사본을 읽을 때, B3).
func Parse(name string, b []byte) (*Registry, error) {
	var raw map[string]rawModule
	if err := json.Unmarshal(b, &raw); err != nil {
		return nil, fmt.Errorf("log-schema 파싱: %w", err)
	}
	r := &Registry{Path: name, modules: make(map[string]*Module, len(raw))}
	for key, rm := range raw {
		m, err := convert(key, rm)
		if err != nil {
			// 원천 159개 모듈 전체가 아니라 요청받은 모듈에서만 실패해야 한다.
			// 여기서는 담아 두고 Module에서 오류를 돌려준다.
			r.modules[key] = &Module{Key: key, LogID: fmt.Sprint(rm.LogID), Format: Format{SourceText: err.Error()}}
			continue
		}
		r.modules[key] = m
	}
	return r, nil
}

func convert(key string, rm rawModule) (*Module, error) {
	m := &Module{Key: key, Device: rm.Device}
	switch v := rm.LogID.(type) {
	case string:
		m.LogID = v
	case float64:
		m.LogID = strconv.FormatInt(int64(v), 10)
	case nil:
		m.LogID = ""
	default:
		m.LogID = fmt.Sprint(v)
	}
	if n, err := strconv.ParseUint(m.LogID, 10, 32); err == nil {
		m.NumericID, m.HasNumericID = uint32(n), true
	}

	f, err := parseFormat(rm.LogFormat.SourceText)
	if err != nil {
		return nil, fmt.Errorf("모듈 %s: %w", key, err)
	}
	m.Format = f

	m.Fields = make([]Field, 0, len(rm.Fields))
	for i, rf := range rm.Fields {
		t, ok := rawTypes[strings.TrimSpace(rf.Type)]
		if !ok {
			return nil, fmt.Errorf("모듈 %s 필드 %d(%s): 타입 표기 %q를 표준 타입으로 매핑할 수 없다", key, i, rf.FieldName, rf.Type)
		}
		section := rf.Section
		if section == "" {
			section = "data"
		}
		m.Fields = append(m.Fields, Field{
			Section:     section,
			Name:        rf.FieldName,
			Display:     rf.DisplayName,
			SearchIndex: rf.SearchIndex,
			Type:        t,
			RawType:     rf.Type,
			Example:     rf.Example,
			Description: rf.Description,
		})
	}
	if len(m.Fields) == 0 {
		return nil, fmt.Errorf("모듈 %s: 필드가 없다", key)
	}
	return m, nil
}

// parseFormat은 logFormat.sourceText를 읽는다.
//
// 예: "Syslog (RFC 5424) / CSV / 구분자: `(backtick)"
//
//	"CSV / 구분자: ` (backtick)"
//	"LEEF 2.0 / 데이터 형식: key=value / 구분자: Tab"
//
// 포맷 지식을 코드 분기로 두지 않기 위해 원천 문자열에서 읽는다 (ADR-0009).
func parseFormat(sourceText string) (Format, error) {
	f := Format{SourceText: sourceText}
	s := strings.ToLower(sourceText)
	if strings.TrimSpace(s) == "" {
		return f, fmt.Errorf("logFormat.sourceText가 비어 있다")
	}
	f.Syslog5424 = strings.Contains(s, "rfc 5424") || strings.Contains(s, "rfc5424")

	switch {
	case strings.Contains(s, "leef"):
		f.Kind = FormatLEEF2
	case strings.Contains(s, "csv"):
		f.Kind = FormatCSV
	default:
		return f, fmt.Errorf("포맷을 알 수 없다: %q", sourceText)
	}

	delim, err := parseDelimiter(s)
	if err != nil {
		return f, fmt.Errorf("%w: %q", err, sourceText)
	}
	f.Delimiter = delim
	return f, nil
}

func parseDelimiter(lowered string) (byte, error) {
	i := strings.Index(lowered, "구분자")
	if i < 0 {
		return 0, fmt.Errorf("구분자 표기가 없다")
	}
	rest := lowered[i:]
	switch {
	case strings.Contains(rest, "backtick") || strings.Contains(rest, "`"):
		return '`', nil
	case strings.Contains(rest, "tab"):
		return '\t', nil
	case strings.Contains(rest, "comma"):
		return ',', nil
	}
	return 0, fmt.Errorf("구분자를 알 수 없다")
}

// Module은 키로 모듈을 찾는다.
func (r *Registry) Module(key string) (*Module, error) {
	m, ok := r.modules[key]
	if !ok {
		return nil, fmt.Errorf("모듈 %q가 log-schema.json에 없다", key)
	}
	if len(m.Fields) == 0 {
		return nil, fmt.Errorf("모듈 %q를 쓸 수 없다: %s", key, m.Format.SourceText)
	}
	return m, nil
}

// ModuleByNumericID는 숫자 로그 종류 코드로 모듈을 찾는다.
//
// 제어 API(LoadgenModule.module_id)가 쓴다. 숫자 코드가 없는 모듈은 찾지 못한다.
func (r *Registry) ModuleByNumericID(id uint32) (*Module, error) {
	for _, key := range PoCModules {
		m, err := r.Module(key)
		if err != nil {
			continue
		}
		if m.HasNumericID && m.NumericID == id {
			return m, nil
		}
	}
	return nil, fmt.Errorf("로그 종류 코드 %d는 PoC 대상 모듈이 아니다", id)
}

// PoC는 PoC 대상 10개 모듈을 A1의 표 순서로 돌려준다.
func (r *Registry) PoC() ([]*Module, error) {
	out := make([]*Module, 0, len(PoCModules))
	for _, key := range PoCModules {
		m, err := r.Module(key)
		if err != nil {
			return nil, err
		}
		out = append(out, m)
	}
	return out, nil
}

// FindPath는 start부터 상위로 올라가며 schema/log-schema.json을 찾는다.
//
// 도구를 저장소 어디서 실행해도 기본값이 동작하게 한다.
func FindPath(start string) (string, error) {
	dir, err := filepath.Abs(start)
	if err != nil {
		return "", err
	}
	for {
		p := filepath.Join(dir, "schema", "log-schema.json")
		if st, err := os.Stat(p); err == nil && !st.IsDir() {
			return p, nil
		}
		parent := filepath.Dir(dir)
		if parent == dir {
			return "", fmt.Errorf("%s부터 상위 디렉터리에서 schema/log-schema.json을 찾지 못했다. --schema로 경로를 준다", start)
		}
		dir = parent
	}
}
