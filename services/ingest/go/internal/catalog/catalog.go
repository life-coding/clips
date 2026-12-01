// Package catalog는 스키마 생성물(schemagen)과 콘텐츠(Content)를 파서가 바로 쓸 수 있는
// 모양으로 한 번 컴파일한다.
//
// 파서 핫패스는 이름으로 찾지 않는다. 기동 시 칸 이름을 칸 번호로, 대상 필드 이름을
// field_id로, 사전 이름을 사전 포인터로 바꿔 두고, 레코드마다 번호로만 접근한다
// (AGENTS.md §5.6: 이벤트마다 객체·문자열을 만들지 않는다).
//
// 장비·모듈 이름으로 분기하는 코드는 여기에도 파서에도 없다. 장비별 차이는 전부
// 이 표의 값이다 (ADR-0009).
package catalog

import (
	"fmt"
	"sort"
	"strconv"
	"strings"

	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
)

// Transform은 매핑 변환 종류다 (schema/model/transforms.json의 닫힌 목록).
type Transform uint8

const (
	TransformCopy Transform = iota
	TransformConst
	TransformDict
	TransformTime
	TransformSum
)

// TimeFormat은 시각 문자열 형식이다 (schema/model/transforms.json의 time.formats).
type TimeFormat uint8

const (
	TimeNone TimeFormat = iota
	TimeEpochS
	TimeEpochMS
	TimeYMDHMS     // 'YYYYMMDD' + 'HH:MM:SS' 두 칸(+ 선택 밀리초 칸)
	TimeBasicISOMs // 'YYYYMMDDThhmmss.SSS'
)

func parseTimeFormat(s string) (TimeFormat, error) {
	switch s {
	case "":
		return TimeNone, nil
	case "epoch_s":
		return TimeEpochS, nil
	case "epoch_ms":
		return TimeEpochMS, nil
	case "yyyymmdd_hhmmss":
		return TimeYMDHMS, nil
	case "basic_iso_ms":
		return TimeBasicISOMs, nil
	}
	return TimeNone, fmt.Errorf("모르는 시각 형식 %q", s)
}

// Rule은 컴파일된 매핑 규칙 하나다.
type Rule struct {
	Target    schemagen.FieldID
	Type      schemagen.FieldType
	EventTime bool // 대상이 헤더의 event_time_us다. Field로 담지 않는다
	Transform Transform
	From      []int // 원천 칸 번호(Module.Columns의 인덱스)
	ConstStr  []byte
	ConstInt  int64
	Dict      *Dict
	Time      TimeFormat
}

// Column은 모듈 칸 하나다.
type Column struct {
	schemagen.Column
	Time TimeFormat // Type이 TypeTimestamp일 때 읽을 형식
	// Consumed가 true면 매핑이 이 칸을 공통·카테고리 필드로 옮기므로 장비 고유 필드로
	// 중복 저장하지 않는다(생성물의 Mapped + 매핑 규칙의 from).
	Consumed bool
}

// Module은 로그 종류 하나다.
type Module struct {
	ID       uint32
	Key      string
	Category []byte // 공통 필드 category 값. 레코드마다 []byte로 쓰므로 미리 바꿔 둔다
	Parser   *Parser
	Columns  []Column
	Rules    []Rule // Target 오름차순. event_time(헤더)은 맨 앞
	// Index는 Catalog.Modules 안의 자리다. 모듈별 카운터를 배열로 두기 위해 쓴다.
	Index  int
	byName map[string]int
}

// ColumnByName은 칸 이름(LEEF key)으로 칸 번호를 찾는다. name을 []byte로 받아도
// map 조회의 string 변환은 할당하지 않는다(컴파일러 최적화).
func (m *Module) ColumnByName(name []byte) (int, bool) {
	i, ok := m.byName[string(name)]
	return i, ok
}

// ColumnIndex는 칸 이름(string)으로 칸 번호를 찾는다.
func (m *Module) ColumnIndex(name string) (int, bool) {
	i, ok := m.byName[name]
	return i, ok
}

// Parser는 파서 정의 하나와 그 파서가 다루는 모듈 표다.
type Parser struct {
	schemagen.Parser
	Index           int
	DeviceTypeCodes []uint32
	// LEEFModuleHeader는 LEEF 헤더에서 모듈 토막을 읽는 칸 번호다. LEEF가 아니면 -1.
	LEEFModuleHeader int
	// LEEFPairDelimHeader는 속성 구분자를 지정하는 헤더 칸 번호다. 없으면 -1.
	LEEFPairDelimHeader int
	byToken             map[string]*Module
}

// ModuleByToken은 줄 안의 모듈 토막(원천 logId)으로 모듈을 찾는다. 없으면 nil.
func (p *Parser) ModuleByToken(token []byte) *Module {
	return p.byToken[string(token)]
}

// Catalog는 컴파일된 표 전체다. 만든 뒤에는 읽기만 하므로 여러 고루틴이 함께 써도 안전하다.
type Catalog struct {
	SchemaVersion uint32
	Parsers       []*Parser
	Modules       []*Module
	deviceTypes   map[string]uint32
	deviceNames   map[uint32]string
}

// DeviceTypeCode는 장비 종류 이름(예: "XTG")의 코드를 돌려준다.
func (c *Catalog) DeviceTypeCode(name string) (uint32, bool) {
	code, ok := c.deviceTypes[name]
	return code, ok
}

// DeviceTypeName은 코드의 이름을 돌려준다. 모르면 빈 문자열.
func (c *Catalog) DeviceTypeName(code uint32) string {
	return c.deviceNames[code]
}

// ParserFor는 (장비 종류, 포맷 버전)으로 파서를 고른다. 선택 키의 세 번째 값 module_id는
// 줄 안에 있으므로 파싱 중에 Parser.ModuleByToken으로 고른다 (docs/architecture.md §4.1).
//
// formatVersion이 빈 문자열이면 그 장비 종류를 다루는 파서가 하나일 때만 그것을 고른다.
// 여럿이면 어느 것인지 추측하지 않고 오류다.
func (c *Catalog) ParserFor(deviceType uint32, formatVersion string) (*Parser, error) {
	var found *Parser
	for _, p := range c.Parsers {
		if formatVersion != "" && p.FormatVersion != formatVersion {
			continue
		}
		for _, code := range p.DeviceTypeCodes {
			if code != deviceType {
				continue
			}
			if found != nil {
				return nil, fmt.Errorf("장비 종류 %d를 다루는 파서가 둘 이상이다(%s, %s). 포맷 버전을 지정한다",
					deviceType, found.ID, p.ID)
			}
			found = p
		}
	}
	if found == nil {
		return nil, fmt.Errorf("장비 종류 %d, 포맷 버전 %q를 다루는 파서가 없다", deviceType, formatVersion)
	}
	return found, nil
}

// Build는 생성물과 콘텐츠로 Catalog를 만든다.
//
// 표가 생성물과 어긋나면(없는 칸 이름, 없는 사전, UTC가 아닌 타임존, 겹치는 logId)
// 오류다. 표가 비어 있는 것(A4 전)은 오류가 아니다 — Content 주석을 본다. 기동 시점에 잡아야 데이터 경로에서 조용히 필드가 빠지지 않는다.
func Build(content *Content) (*Catalog, error) {
	c := &Catalog{
		SchemaVersion: schemagen.SchemaVersion,
		deviceTypes:   content.DeviceTypes,
		deviceNames:   map[uint32]string{},
	}
	for name, code := range content.DeviceTypes {
		c.deviceNames[code] = name
	}
	parsersByID := map[string]*Parser{}
	for i := range schemagen.Parsers {
		p := &Parser{Parser: schemagen.Parsers[i], Index: i, LEEFModuleHeader: -1, LEEFPairDelimHeader: -1,
			byToken: map[string]*Module{}}
		for _, name := range p.DeviceTypes {
			code, ok := content.DeviceTypes[name]
			if !ok {
				return nil, fmt.Errorf("파서 %s의 장비 종류 %q가 device-type 사전에 없다", p.ID, name)
			}
			p.DeviceTypeCodes = append(p.DeviceTypeCodes, code)
		}
		if body, ok := content.LEEFBodies[p.ID]; ok && p.Body == schemagen.BodyLEEF2 {
			// 표가 없으면(A4 전) 모듈 칸을 몰라 이 파서의 줄은 unknown_module로 보존된다.
			if err := resolveLEEF(p, body); err != nil {
				return nil, err
			}
		}
		c.Parsers = append(c.Parsers, p)
		parsersByID[p.ID] = p
	}

	for i := range schemagen.Modules {
		gm := schemagen.Modules[i]
		p, ok := parsersByID[gm.ParserID]
		if !ok {
			return nil, fmt.Errorf("모듈 %s의 파서 %s가 없다", gm.Key, gm.ParserID)
		}
		m, err := buildModule(gm, p, content)
		if err != nil {
			return nil, fmt.Errorf("모듈 %s: %w", gm.Key, err)
		}
		m.Index = len(c.Modules)
		c.Modules = append(c.Modules, m)

		token, ok := content.SourceLogIDs[gm.Key]
		if !ok {
			continue // 줄에서 식별할 수 없는 모듈이다(A4 전의 부여 블록 모듈)
		}
		if prev, dup := p.byToken[token]; dup {
			return nil, fmt.Errorf("파서 %s에서 logId %q가 모듈 %s와 %s에 겹친다", p.ID, token, prev.Key, gm.Key)
		}
		p.byToken[token] = m
	}
	return c, nil
}

func resolveLEEF(p *Parser, body LEEFBody) error {
	idx := func(source string) (int, error) {
		name, ok := strings.CutPrefix(source, "header:")
		if !ok {
			return -1, fmt.Errorf("파서 %s: %q는 header:<칸> 꼴이 아니다", p.ID, source)
		}
		for i, h := range p.LEEFHeader {
			if h == name {
				return i, nil
			}
		}
		return -1, fmt.Errorf("파서 %s: 헤더 칸 %q가 없다", p.ID, name)
	}
	var err error
	if p.LEEFModuleHeader, err = idx(body.ModuleIDSource); err != nil {
		return err
	}
	if body.PairDelimiterSource != "" {
		if p.LEEFPairDelimHeader, err = idx(body.PairDelimiterSource); err != nil {
			return err
		}
	}
	return nil
}

func buildModule(gm schemagen.Module, p *Parser, content *Content) (*Module, error) {
	mapping, hasMapping := content.Mappings[gm.Key]
	if hasMapping && mapping.Category != gm.Category {
		return nil, fmt.Errorf("매핑의 카테고리 %q가 생성물의 %q와 다르다", mapping.Category, gm.Category)
	}
	gcols, ok := schemagen.ModuleColumns[gm.ID]
	if !ok {
		return nil, fmt.Errorf("칸 표가 없다")
	}
	m := &Module{
		ID:       uint32(gm.ID),
		Key:      gm.Key,
		Category: []byte(gm.Category),
		Parser:   p,
		Columns:  make([]Column, len(gcols)),
		byName:   make(map[string]int, len(gcols)),
	}
	for i, gc := range gcols {
		tf, err := parseTimeFormat(gc.TimeFormat)
		if err != nil {
			return nil, fmt.Errorf("칸 %s: %w", gc.Name, err)
		}
		m.Columns[i] = Column{Column: gc, Time: tf, Consumed: gc.Mapped}
		m.byName[gc.Name] = i
	}

	for _, layer := range []struct {
		rules    []MappingRule
		category string
	}{{mapping.Common, ""}, {mapping.CategoryFields, gm.Category}} {
		for _, r := range layer.rules {
			rule, err := compileRule(m, r, layer.category)
			if err != nil {
				return nil, fmt.Errorf("대상 %s: %w", r.Target, err)
			}
			m.Rules = append(m.Rules, rule)
		}
	}
	// field_id 오름차순으로 담으면 레코드를 만들 때 정렬할 일이 줄어든다
	// (spec/journal/README.md §2 권고). event_time(1)은 헤더라 맨 앞에 온다.
	sort.SliceStable(m.Rules, func(i, j int) bool { return m.Rules[i].Target < m.Rules[j].Target })
	return m, nil
}

func compileRule(m *Module, r MappingRule, category string) (Rule, error) {
	meta, err := targetField(r.Target, category)
	if err != nil {
		return Rule{}, err
	}
	rule := Rule{Target: meta.ID, Type: meta.Type, EventTime: meta.ID == schemagen.FieldEventTime}
	if meta.InHeader && !rule.EventTime {
		// 매핑이 채울 수 있는 헤더 칸은 event_time뿐이다. 나머지(tenant_id 등)는 ingest와
		// 장비 계층이 채운다 — 로그 내용이 그 값을 정하게 두면 위조할 수 있다.
		return Rule{}, fmt.Errorf("헤더 칸 %s는 매핑 대상이 될 수 없다", r.Target)
	}
	for _, name := range r.From {
		idx, ok := m.byName[name]
		if !ok {
			return Rule{}, fmt.Errorf("원천 칸 %q가 모듈에 없다", name)
		}
		rule.From = append(rule.From, idx)
		m.Columns[idx].Consumed = true
	}
	switch r.Transform {
	case "copy":
		rule.Transform = TransformCopy
		if len(rule.From) != 1 {
			return Rule{}, fmt.Errorf("copy는 원천 칸이 하나여야 한다")
		}
	case "const":
		rule.Transform = TransformConst
		if cerr := compileConst(&rule, r.Value); cerr != nil {
			return Rule{}, cerr
		}
	case "dict":
		rule.Transform = TransformDict
		if len(rule.From) != 1 {
			return Rule{}, fmt.Errorf("dict는 원천 칸이 하나여야 한다")
		}
		if r.OnUnknown != "" && r.OnUnknown != "keep_raw" {
			return Rule{}, fmt.Errorf("모르는 on_unknown %q", r.OnUnknown)
		}
		if d, ok := schemagen.StringDicts[r.Table]; ok {
			rule.Dict = compileStringDict(d)
		} else if d, ok := schemagen.IntDicts[r.Table]; ok {
			rule.Dict = compileIntDict(d)
		} else {
			return Rule{}, fmt.Errorf("사전 %q가 생성물에 없다", r.Table)
		}
	case "time":
		rule.Transform = TransformTime
		if rule.Time, err = parseTimeFormat(r.Format); err != nil || rule.Time == TimeNone {
			return Rule{}, fmt.Errorf("time 형식 %q: %v", r.Format, err)
		}
		if len(rule.From) == 0 || (rule.Time == TimeYMDHMS && len(rule.From) < 2) {
			return Rule{}, fmt.Errorf("time %s의 원천 칸 수가 모자라다", r.Format)
		}
		tz := r.Timezone
		if tz == "" {
			tz = m.Parser.DefaultTimezone
		}
		if tz != "UTC" {
			// v0는 UTC만 쓴다. 장비별 타임존은 장비 레지스트리가 들어온 뒤에 붙인다
			// (기준 구현 ReferenceMapper와 같은 제약).
			return Rule{}, fmt.Errorf("아직 지원하지 않는 타임존 %q", tz)
		}
	case "sum":
		rule.Transform = TransformSum
		if len(rule.From) == 0 {
			return Rule{}, fmt.Errorf("sum의 원천 칸이 없다")
		}
	default:
		return Rule{}, fmt.Errorf("모르는 변환 %q", r.Transform)
	}
	return rule, nil
}

func compileConst(rule *Rule, value string) error {
	switch rule.Type {
	case schemagen.TypeInt32, schemagen.TypeInt64, schemagen.TypeTimestamp:
		n, err := strconv.ParseInt(value, 10, 64)
		if err != nil {
			return fmt.Errorf("const 값 %q가 정수가 아니다", value)
		}
		rule.ConstInt = n
	case schemagen.TypeString, schemagen.TypeCountry:
		rule.ConstStr = []byte(value)
	default:
		return fmt.Errorf("const가 지원하지 않는 타입 %d", rule.Type)
	}
	return nil
}

// targetField는 매핑 대상 이름을 공통 필드(category가 빈 값) 또는 그 카테고리의
// 필드에서 찾는다. 별칭은 질의용이라 매핑 대상으로 받지 않는다.
func targetField(name, category string) (schemagen.FieldMeta, error) {
	for _, f := range schemagen.ModelFields {
		if f.Name != name {
			continue
		}
		if category == "" && f.Layer == "common" {
			return f, nil
		}
		if category != "" && f.Layer == "category" && f.Category == category {
			return f, nil
		}
	}
	if category == "" {
		return schemagen.FieldMeta{}, fmt.Errorf("공통 필드 %q가 없다", name)
	}
	return schemagen.FieldMeta{}, fmt.Errorf("카테고리 %s에 필드 %q가 없다", category, name)
}

// Dict는 컴파일된 코드값 사전이다. 문자열 값은 미리 []byte로 바꿔 두어 레코드마다
// 변환하지 않는다.
type Dict struct {
	Name string
	// CaseInsensitive면 키를 ASCII 대문자로 올려 찾는다(생성물의 CaseInsensitive).
	CaseInsensitive bool
	Strings         map[string][]byte // 문자열 사전. 정수 사전이면 nil
	Ints            map[string]int64  // 정수 사전. 문자열 사전이면 nil
}

func compileStringDict(d schemagen.StringDict) *Dict {
	out := &Dict{Name: d.Name, CaseInsensitive: d.CaseInsensitive, Strings: make(map[string][]byte, len(d.Values))}
	for k, v := range d.Values {
		out.Strings[k] = []byte(v)
	}
	return out
}

func compileIntDict(d schemagen.IntDict) *Dict {
	out := &Dict{Name: d.Name, CaseInsensitive: d.CaseInsensitive, Ints: make(map[string]int64, len(d.Values))}
	for k, v := range d.Values {
		out.Ints[k] = v
	}
	return out
}
