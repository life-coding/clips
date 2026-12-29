// Package catalog는 스키마 생성물(schemagen)을 파서가 바로 쓸 수 있는 모양으로 한 번 컴파일한다.
//
// 파서 핫패스는 이름으로 찾지 않는다. 기동 시 사전 이름을 사전 포인터로, 상수를 []byte로,
// 모듈 토막을 파서별 표로 바꿔 두고, 레코드마다 번호로만 접근한다
// (AGENTS.md §5.6: 이벤트마다 객체·문자열을 만들지 않는다).
//
// 쓰는 것은 생성물뿐이다 — 매핑 표(ModuleMappings), 칸 표, 원천 logId, 장비 종류 표, LEEF 헤더
// 칸 번호(작업 A4). 콘텐츠 JSON을 기동 시 읽지 않는다(schema/README.md §11). 장비·모듈 이름으로
// 분기하는 코드는 여기에도 파서에도 없다. 장비별 차이는 전부 이 표의 값이다 (ADR-0009).
package catalog

import (
	"fmt"
	"math"
	"sort"

	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
	"github.com/life-coding/clips/services/ingest/go/internal/parse/scan"
)

// Rule은 컴파일된 매핑 한 줄이다(schemagen.Mapping).
type Rule struct {
	Target      schemagen.FieldID
	Type        schemagen.FieldType
	EventTime   bool // 대상이 헤더의 event_time_us다. Field로 담지 않는다
	Transform   schemagen.Transform
	From        []int               // 원천 칸 번호(Module.Columns의 인덱스)
	RawFieldIDs []schemagen.FieldID // From과 같은 자리. 그 칸에서 실패하면 원래 값을 담는다
	ConstStr    []byte              // 문자열 상수. nil이면 ConstInt
	ConstInt    int64               // 정수·시각 상수. bool 대상이면 1(true)·0(false)
	Dict        *Dict
	Time        schemagen.TimeFormat
}

// Column은 모듈 칸 하나다.
type Column struct {
	schemagen.Column
	// Time은 Type이 TypeTimestamp일 때 읽을 형식이다(Column.TimeFormat을 미리 풀었다).
	Time schemagen.TimeFormat
}

// Module은 로그 종류 하나다.
type Module struct {
	ID       uint32
	Key      string
	Category []byte // 공통 필드 category 값. 레코드마다 []byte로 쓰므로 미리 바꿔 둔다
	Parser   *Parser
	Columns  []Column
	Rules    []Rule // Target 오름차순. event_time(헤더)이 맨 앞
	// Expand는 줄 하나를 레코드 여러 개로 펴는 표다(spec/journal/expand.md). nil이면 줄 하나가 레코드 하나다.
	Expand *Expand
	// Index는 Catalog.Modules 안의 자리다. 모듈별 카운터를 배열로 두기 위해 쓴다.
	Index int
	// StaticCols는 파서의 정적 이름 번호(봉투 칸 + 헤더 칸, scan.Named.Static) → 칸 번호다. 칸이 없으면 -1.
	// 기동 때 한 번 풀어 두어 이벤트마다 이름으로 찾지 않는다.
	StaticCols []int
	byName     map[string]int
}

// ColumnByName은 칸 이름(LEEF key)으로 칸 번호를 찾는다. []byte를 map 키 조회에 쓰는
// string 변환은 할당하지 않는다(컴파일러 최적화).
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
	// Spec은 형식 스캐너가 쓰는 정의다(작업 A10).
	Spec scan.Spec
	// StaticNames는 정적 이름(봉투 칸 + 헤더 칸)이다. 인덱스가 scan.Named.Static이다.
	StaticNames []string
	// ModuleStatic은 ModuleSourceHeader일 때 모듈을 고르는 칸의 정적 번호다. 아니면 -1.
	ModuleStatic int
	// ModuleKey는 ModuleSourceKey일 때 모듈을 고르는 본문 키다.
	ModuleKey []byte
	// ConstModule은 ModuleSourceConst일 때 그 하나뿐인 모듈이다.
	ConstModule *Module
	// Shape는 이 정의가 든 형식 묶음이다(S16). 묶음에 들지 않으면 nil. 장비의 유효 목록이 이 정의를 가리키면 묶음 멤버
	// 모두가 형식 칸이 된다(NewSelector, ingest-config.md §4.12).
	Shape *ShapeGroup
	// FormatOwner는 format_of로 형식을 빌려 온 주인 정의다(S33, §4.12 "같은 형식의 유형"). 자기 형식을 가지면 nil.
	// 이 정의의 framing·body·limits·module_id_source는 주인 것을 그대로 옮겨 둔 값이다(mapcompile).
	FormatOwner *Parser
	// when은 줄 모양 조건이다(select.shape.when을 미리 []byte로). 없으면 조건 없는 형식이다.
	when    []shapeCheck
	byToken map[string]*Module
}

// ModuleByToken은 줄 안의 모듈 토막(원천 logId)으로 모듈을 찾는다. 없으면 nil.
// 다른 파서의 모듈 토막은 찾지 않는다 — 선택 키는 (장비 종류, 포맷 버전, module_id)다.
func (p *Parser) ModuleByToken(token []byte) *Module {
	return p.byToken[string(token)]
}

// Expand는 컴파일된 펼치기 표다(schemagen.Expand). 차원의 문자열 고정값은 미리 []byte로 바꿔 두어 레코드마다 변환하지
// 않는다. 상한(ExpandMax*)과 자리 맞춤은 BuildFrom이 검사했다 — 실행 중 등록 표(D3)도 같은 검사를 지난다.
type Expand struct {
	Dims   []schemagen.ExpandField
	Values []schemagen.ExpandField
	Rows   []ExpandRow
}

// ExpandRow는 펼칠 줄 하나다. SetInt·SetStr은 Expand.Dims와, From·RawFieldIDs는 Expand.Values와 같은 자리다.
type ExpandRow struct {
	SetInt      []int64  // 정수 차원의 값, bool 차원은 1·0
	SetStr      [][]byte // 문자열 차원의 값. 문자열이 아닌 차원은 nil
	From        []int    // 값 칸 번호(Module.Columns의 인덱스)
	RawFieldIDs []schemagen.FieldID
}

// Dict는 컴파일된 코드값 사전이다. 문자열 값은 미리 []byte로 바꿔 두어 레코드마다 변환하지 않는다.
type Dict struct {
	Name string
	// CaseInsensitive면 키를 ASCII 대문자로 올려 찾는다.
	CaseInsensitive bool
	Strings         map[string][]byte // 문자열 사전. 정수 사전이면 nil
	Ints            map[string]int64  // 정수 사전. 문자열 사전이면 nil
}

// Catalog는 컴파일된 표 전체다. 만든 뒤에는 읽기만 하므로 여러 고루틴이 함께 써도 안전하다.
type Catalog struct {
	SchemaVersion uint32
	Parsers       []*Parser
	Modules       []*Module
	deviceCodes   map[string]uint32
	deviceNames   map[uint32]string
	parsersByID   map[string]*Parser
}

// ParserByID는 파서 id로 파서를 찾는다. 없으면 nil.
//
// 실행 중 표 교체(D3) 뒤에 수신기가 앞 표에서 고른 파서를 새 표의 같은 파서로 옮길 때 쓴다. 조회는 string 키
// map이라 할당하지 않는다.
func (c *Catalog) ParserByID(id string) *Parser {
	return c.parsersByID[id]
}

// DeviceTypeCode는 장비 종류 이름(예: "NGFW")의 코드를 돌려준다.
func (c *Catalog) DeviceTypeCode(name string) (uint32, bool) {
	code, ok := c.deviceCodes[name]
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
				// 같은 형식 묶음의 정의들은 하나로 본다 — 줄마다 고르기 표(Selector)가 묶음 멤버 중에서 고른다(S16·S33).
				if found.Shape != nil && found.Shape == p.Shape {
					continue
				}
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

// Tables는 Catalog를 만드는 재료다. 빌드 때는 생성물(Generated)이고, 실행 중 등록(D3)과 형식 시험은 같은 모양의
// 표를 만들어 넘긴다. 사전(dict 변환)은 생성물의 IntDicts·StringDicts에서 찾는다.
type Tables struct {
	SchemaVersion uint32
	DeviceTypes   map[string]uint32
	Parsers       []schemagen.Parser
	Modules       []schemagen.Module
	Columns       map[schemagen.ModuleID][]schemagen.Column
	Mappings      map[schemagen.ModuleID][]schemagen.Mapping
	// IntDicts·StringDicts는 dict 변환이 찾는 사전이다. 정수 대상은 IntDicts, 나머지는 StringDicts
	// (schema/README.md §11). 실행 중 등록(D3)은 콘텐츠 팩 사전에 등록 묶음의 사전과 파생 사전을 더해 넘긴다.
	IntDicts    map[string]schemagen.IntDict
	StringDicts map[string]schemagen.StringDict
	// Expands는 펼치기가 있는 모듈의 표다(schemagen.ModuleExpands 모양). 없는 모듈은 줄 하나가 레코드 하나다.
	Expands map[schemagen.ModuleID]schemagen.Expand
	// FormatOf는 format_of 정의 → 주인 정의의 파서 id다(S33, 사용자 묶음만). 콘텐츠 팩에는 없다.
	FormatOf map[string]string
}

// Generated는 스키마 생성물의 표다.
func Generated() Tables {
	return Tables{
		SchemaVersion: schemagen.SchemaVersion,
		DeviceTypes:   schemagen.DeviceTypeByName,
		Parsers:       schemagen.Parsers,
		Modules:       schemagen.Modules,
		Columns:       schemagen.ModuleColumns,
		Mappings:      schemagen.ModuleMappings,
		IntDicts:      schemagen.IntDicts,
		StringDicts:   schemagen.StringDicts,
		Expands:       schemagen.ModuleExpands,
	}
}

// Build는 생성물로 Catalog를 만든다.
func Build() (*Catalog, error) { return BuildFrom(Generated()) }

// BuildFrom은 표로 Catalog를 만든다.
//
// 표끼리 어긋나면(없는 칸 번호, 없는 사전, UTC가 아닌 타임존, 겹치는 logId, 형식 정의와 맞지 않는 모듈 자리)
// 오류다. 기동 시점에 잡아야 데이터 경로에서 조용히 필드가 빠지지 않는다.
func BuildFrom(t Tables) (*Catalog, error) {
	c := &Catalog{SchemaVersion: t.SchemaVersion, deviceCodes: t.DeviceTypes, deviceNames: map[uint32]string{},
		parsersByID: map[string]*Parser{}}
	for name, code := range t.DeviceTypes {
		c.deviceNames[code] = name
	}
	parsersByID := map[string]*Parser{}
	for i := range t.Parsers {
		p, err := buildParser(t.Parsers[i], i, t.DeviceTypes)
		if err != nil {
			return nil, err
		}
		if _, dup := parsersByID[p.ID]; dup {
			return nil, fmt.Errorf("파서 id %s가 겹친다", p.ID)
		}
		c.Parsers = append(c.Parsers, p)
		parsersByID[p.ID] = p
	}
	c.parsersByID = parsersByID
	if err := linkShapes(c.Parsers); err != nil {
		return nil, err
	}
	if err := linkFormatOf(parsersByID, t.FormatOf); err != nil {
		return nil, err
	}

	for i := range t.Modules {
		gm := t.Modules[i]
		p, ok := parsersByID[gm.ParserID]
		if !ok {
			return nil, fmt.Errorf("모듈 %s의 파서 %s가 없다", gm.Key, gm.ParserID)
		}
		m, err := buildModule(gm, p, t)
		if err != nil {
			return nil, fmt.Errorf("모듈 %s: %w", gm.Key, err)
		}
		m.Index = len(c.Modules)
		c.Modules = append(c.Modules, m)
		if prev, dup := p.byToken[gm.SourceLogID]; dup {
			return nil, fmt.Errorf("파서 %s에서 logId %q가 모듈 %s와 %s에 겹친다", p.ID, gm.SourceLogID, prev.Key, gm.Key)
		}
		p.byToken[gm.SourceLogID] = m
	}
	for _, p := range c.Parsers {
		if p.ModuleSource != schemagen.ModuleSourceConst {
			continue
		}
		p.ConstModule = p.byToken[p.ModuleName]
		if p.ConstModule == nil || len(p.byToken) != 1 {
			return nil, fmt.Errorf("파서 %s: const:%s는 그 logId의 모듈 하나만 다뤄야 한다(모듈 %d개)", p.ID, p.ModuleName, len(p.byToken))
		}
	}
	return c, nil
}

// maxHeaderColumns는 헤더 칸 수 상한이다. LEEF 6, CEF 7이 실제 값이고 정의 실수만 막는다.
const maxHeaderColumns = 16

// maxDepthLimit은 JSON 중첩 상한의 상한이다(생성기 ParserDef.MAX_MAX_DEPTH와 같다).
const maxDepthLimit = 32

func buildParser(g schemagen.Parser, index int, deviceTypes map[string]uint32) (*Parser, error) {
	p := &Parser{Parser: g, Index: index, byToken: map[string]*Module{}, ModuleStatic: -1, Spec: scan.SpecOf(&g)}
	for _, name := range p.DeviceTypes {
		code, ok := deviceTypes[name]
		if !ok {
			return nil, fmt.Errorf("파서 %s의 장비 종류 %q가 장비 종류 표에 없다", p.ID, name)
		}
		p.DeviceTypeCodes = append(p.DeviceTypeCodes, code)
	}
	if len(schemagen.EnvelopeFields) != scan.NumEnvelope {
		return nil, fmt.Errorf("봉투 칸 표(%d)와 스캐너 번호(%d)가 다르다", len(schemagen.EnvelopeFields), scan.NumEnvelope)
	}
	p.StaticNames = append(append([]string{}, schemagen.EnvelopeFields...), p.Header...)
	if err := checkParser(p); err != nil {
		return nil, fmt.Errorf("파서 %s: %w", p.ID, err)
	}
	if err := checkShapeOne(&p.Parser); err != nil {
		return nil, fmt.Errorf("파서 %s: %w", p.ID, err)
	}
	for _, c := range p.ShapeWhen {
		p.when = append(p.when, shapeCheck{bytes: []byte(c.Bytes), within: c.Within})
	}
	switch p.ModuleSource {
	case schemagen.ModuleSourceHeader:
		for i, name := range p.StaticNames {
			if name == p.ModuleName {
				p.ModuleStatic = i
			}
		}
		if p.ModuleStatic < 0 {
			return nil, fmt.Errorf("파서 %s: 모듈 칸 %q가 봉투·헤더 칸에 없다", p.ID, p.ModuleName)
		}
	case schemagen.ModuleSourceKey:
		p.ModuleKey = []byte(p.ModuleName)
	}
	return p, nil
}

// checkParser는 생성기가 막는 것을 실행 중 표(D3)에서도 막는다 — 스캐너는 정의를 다시 검사하지 않는다.
func checkParser(p *Parser) error {
	if p.Limits.MaxLineBytes <= 0 || p.Limits.MaxFields <= 0 || p.Limits.MaxFieldBytes <= 0 {
		return fmt.Errorf("상한은 모두 양수여야 한다")
	}
	switch p.Body {
	case schemagen.BodyDelimited:
		if p.ModuleSource == schemagen.ModuleSourceColumn && (p.ModuleColumn < 0 || p.ModuleColumn >= p.MinFields) {
			return fmt.Errorf("모듈 칸 번호 %d는 min_fields(%d) 안에 있어야 한다", p.ModuleColumn, p.MinFields)
		}
	case schemagen.BodyLEEF, schemagen.BodyCEF:
		if len(p.Header) == 0 || len(p.Header) > maxHeaderColumns {
			return fmt.Errorf("헤더 칸 수 %d", len(p.Header))
		}
		if p.PairSepHeader >= 0 && p.PairSepHeader != len(p.Header)-1 {
			return fmt.Errorf("속성 구분자 헤더 칸 %d는 마지막 칸이어야 한다", p.PairSepHeader)
		}
	case schemagen.BodyKV:
	case schemagen.BodyJSON:
		if p.MaxDepth < 1 || p.MaxDepth > maxDepthLimit {
			return fmt.Errorf("max_depth %d", p.MaxDepth)
		}
	default:
		return fmt.Errorf("모르는 본문 종류 %d", p.Body)
	}
	if p.ModuleSource == schemagen.ModuleSourceColumn && p.Body != schemagen.BodyDelimited {
		return fmt.Errorf("칸 번호로 모듈을 고르는 것은 delimited뿐이다")
	}
	return nil
}

func buildModule(gm schemagen.Module, p *Parser, t Tables) (*Module, error) {
	gcols, ok := t.Columns[gm.ID]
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
		tf, err := timeFormatOf(gc.TimeFormat)
		if err != nil {
			return nil, fmt.Errorf("칸 %s: %w", gc.Name, err)
		}
		m.Columns[i] = Column{Column: gc, Time: tf}
		m.byName[gc.Name] = i
	}
	m.StaticCols = make([]int, len(p.StaticNames))
	for i, name := range p.StaticNames {
		m.StaticCols[i] = -1
		if col, ok := m.byName[name]; ok {
			m.StaticCols[i] = col
		}
	}
	for _, gmap := range t.Mappings[gm.ID] {
		rule, err := compileRule(m, gmap, t)
		if err != nil {
			return nil, fmt.Errorf("대상 %s: %w", gmap.TargetName, err)
		}
		m.Rules = append(m.Rules, rule)
	}
	// field_id 오름차순으로 담으면 레코드를 만들 때 정렬할 일이 줄어든다
	// (spec/journal/README.md §2 권고). 같은 대상이 둘이면 표 순서를 지킨다.
	sort.SliceStable(m.Rules, func(i, j int) bool { return m.Rules[i].Target < m.Rules[j].Target })
	if ge, ok := t.Expands[gm.ID]; ok {
		e, err := compileExpand(m, ge)
		if err != nil {
			return nil, fmt.Errorf("펼치기: %w", err)
		}
		m.Expand = e
	}
	return m, nil
}

// compileExpand는 펼치기 표를 검사하고 데이터 경로 모양으로 바꾼다.
//
// 생성기(E1~E8)와 mapcompile이 이미 본 것을 여기서 다시 보는 이유: 표가 어긋나면(칸 번호 밖, 같은 field_id 두 번)
// 데이터 경로가 panic하거나 레코드에 같은 필드를 두 번 담는다. 기동·교체 때 한 번 보는 값싼 검사다. 상한은 적대적
// 입력 방어다 — 레코드 수는 콘텐츠가 정하므로 줄 하나가 ExpandMaxRows를 넘는 레코드를 만들 수 없게 묶는다(expand.md §5).
func compileExpand(m *Module, g schemagen.Expand) (*Expand, error) {
	if n := len(g.Rows); n < 1 || n > schemagen.ExpandMaxRows {
		return nil, fmt.Errorf("줄 %d개는 1~%d여야 한다", n, schemagen.ExpandMaxRows)
	}
	if n := len(g.Dims); n < 1 || n > schemagen.ExpandMaxDims {
		return nil, fmt.Errorf("차원 %d개는 1~%d여야 한다", n, schemagen.ExpandMaxDims)
	}
	if n := len(g.Values); n < 1 || n > schemagen.ExpandMaxValues {
		return nil, fmt.Errorf("값 %d개는 1~%d여야 한다", n, schemagen.ExpandMaxValues)
	}
	// 레코드 하나에 같은 field_id가 두 번 들어가면 안 된다(spec/journal/README.md §2). 바탕 필드(category, 규칙 대상)와
	// 차원·값이 겹치지 않는지 본다.
	used := map[schemagen.FieldID]bool{schemagen.FieldCategory: true}
	for i := range m.Rules {
		used[m.Rules[i].Target] = true
	}
	for _, d := range g.Dims {
		switch d.Type {
		case schemagen.TypeString, schemagen.TypeInt32, schemagen.TypeInt64, schemagen.TypeBool:
		default:
			return nil, fmt.Errorf("차원 %s의 타입 %d는 고정값으로 담을 수 없다", d.Name, d.Type)
		}
		if used[d.Field] {
			return nil, fmt.Errorf("차원 %s(field_id %d)를 다른 매핑도 채운다", d.Name, d.Field)
		}
		used[d.Field] = true
	}
	for _, v := range g.Values {
		if v.Type != schemagen.TypeInt64 && v.Type != schemagen.TypeDouble {
			return nil, fmt.Errorf("값 %s의 타입은 int64 또는 double이어야 한다", v.Name)
		}
		if used[v.Field] {
			return nil, fmt.Errorf("값 %s(field_id %d)를 다른 매핑도 채운다", v.Name, v.Field)
		}
		used[v.Field] = true
	}
	e := &Expand{Dims: g.Dims, Values: g.Values, Rows: make([]ExpandRow, len(g.Rows))}
	read := make(map[int]bool, len(g.Rows)*len(g.Values))
	for i, gr := range g.Rows {
		if len(gr.SetInt) != len(g.Dims) || len(gr.SetString) != len(g.Dims) {
			return nil, fmt.Errorf("줄 %d: 고정값 %d·%d개, 차원 %d개", i, len(gr.SetInt), len(gr.SetString), len(g.Dims))
		}
		if len(gr.From) != len(g.Values) || len(gr.RawFieldIDs) != len(g.Values) {
			return nil, fmt.Errorf("줄 %d: 값 칸 %d·%d개, 값 %d개", i, len(gr.From), len(gr.RawFieldIDs), len(g.Values))
		}
		row := ExpandRow{SetInt: gr.SetInt, SetStr: make([][]byte, len(g.Dims)), From: gr.From, RawFieldIDs: gr.RawFieldIDs}
		for k, d := range g.Dims {
			switch d.Type {
			case schemagen.TypeString:
				row.SetStr[k] = []byte(gr.SetString[k])
			case schemagen.TypeInt32:
				if gr.SetInt[k] < math.MinInt32 || gr.SetInt[k] > math.MaxInt32 {
					return nil, fmt.Errorf("줄 %d 차원 %s: int32 범위 밖", i, d.Name)
				}
			case schemagen.TypeBool:
				if gr.SetInt[k] != 0 && gr.SetInt[k] != 1 {
					return nil, fmt.Errorf("줄 %d 차원 %s: bool은 0·1이다", i, d.Name)
				}
			}
		}
		for k, col := range gr.From {
			if col < 0 || col >= len(m.Columns) {
				return nil, fmt.Errorf("줄 %d: 값 칸 번호 %d가 칸 표 밖이다", i, col)
			}
			if read[col] {
				// 한 칸을 두 줄에서 읽으면 같은 양을 두 번 센다(E5).
				return nil, fmt.Errorf("줄 %d: 칸 %s를 다른 줄도 읽는다", i, m.Columns[col].Name)
			}
			read[col] = true
			if gr.RawFieldIDs[k] != m.Columns[col].RawFieldID {
				return nil, fmt.Errorf("줄 %d: 칸 %s의 raw field_id가 칸 표와 다르다", i, m.Columns[col].Name)
			}
			// 펼치기가 읽는 칸은 매핑된 칸이다 — 장비 고유 필드로 다시 담지 않는다(expand.md §2.3). 표가 Mapped를 빠뜨렸어도
			// 같은 값을 두 곳에 저장하지 않게 여기서 맞춘다.
			m.Columns[col].Mapped = true
		}
		e.Rows[i] = row
	}
	for i := range m.Rules {
		for _, col := range m.Rules[i].From {
			if read[col] {
				// 바탕 필드와 펼친 값이 같은 칸을 읽으면 같은 양이 두 필드에, 실패하면 raw.<칸>이 한 레코드에 두 번 담긴다(E5).
				return nil, fmt.Errorf("칸 %s를 매핑 대상 %d와 펼치기가 함께 읽는다", m.Columns[col].Name, m.Rules[i].Target)
			}
		}
	}
	return e, nil
}

// timeFormatOf는 칸 표의 시각 형식 이름을 매핑 표와 같은 열거로 바꾼다.
// yyyymmdd_hhmmss는 칸이 둘 필요해서 장비 고유 칸에는 오지 않는다.
func timeFormatOf(s string) (schemagen.TimeFormat, error) {
	switch s {
	case "":
		return schemagen.TimeFormatNone, nil
	case "epoch_s":
		return schemagen.TimeFormatEpochS, nil
	case "epoch_ms":
		return schemagen.TimeFormatEpochMs, nil
	case "basic_iso_ms":
		return schemagen.TimeFormatBasicISOMs, nil
	}
	return schemagen.TimeFormatNone, fmt.Errorf("칸에 쓸 수 없는 시각 형식 %q", s)
}

func compileRule(m *Module, g schemagen.Mapping, t Tables) (Rule, error) {
	r := Rule{
		Target: g.Target, Type: g.TargetType, EventTime: g.InHeader, Transform: g.Transform,
		From: g.From, RawFieldIDs: g.RawFieldIDs, ConstInt: g.ConstInt, Time: g.TimeFormat,
	}
	if g.InHeader && g.Target != schemagen.FieldEventTime {
		// 매핑이 채울 수 있는 헤더 칸은 event_time뿐이다. 나머지(tenant_id 등)는 ingest와
		// 장비 계층이 채운다 — 로그 내용이 그 값을 정하게 두면 위조할 수 있다.
		return Rule{}, fmt.Errorf("헤더 칸 %d는 매핑 대상이 될 수 없다", g.Target)
	}
	if len(g.RawFieldIDs) != len(g.From) {
		return Rule{}, fmt.Errorf("원천 칸 %d개와 raw field_id %d개가 다르다", len(g.From), len(g.RawFieldIDs))
	}
	for _, col := range g.From {
		if col < 0 || col >= len(m.Columns) {
			return Rule{}, fmt.Errorf("원천 칸 번호 %d가 칸 표 밖이다", col)
		}
	}
	need := 1
	switch {
	case g.Transform == schemagen.TransformConst:
		need = 0
	case g.Transform == schemagen.TransformTime && g.TimeFormat == schemagen.TimeFormatYYYYMMDDHHMMSS:
		need = 2
	}
	if len(g.From) < need {
		return Rule{}, fmt.Errorf("원천 칸이 %d개 필요하다", need)
	}
	switch g.Transform {
	case schemagen.TransformCopy, schemagen.TransformSum:
	case schemagen.TransformConst:
		switch g.TargetType {
		case schemagen.TypeString, schemagen.TypeCountry:
			r.ConstStr = []byte(g.ConstString)
		case schemagen.TypeInt32, schemagen.TypeInt64, schemagen.TypeTimestamp:
		case schemagen.TypeBool:
			// bool 상수는 1·0이다(생성기 MappingTable). 다른 값이면 표가 깨진 것이다.
			if g.ConstInt != 0 && g.ConstInt != 1 {
				return Rule{}, fmt.Errorf("bool const 값 %d는 0·1이어야 한다", g.ConstInt)
			}
		default:
			return Rule{}, fmt.Errorf("const가 지원하지 않는 타입 %d", g.TargetType)
		}
	case schemagen.TransformDict:
		d, err := compileDict(t, g.Dict, g.TargetType)
		if err != nil {
			return Rule{}, err
		}
		r.Dict = d
	case schemagen.TransformTime:
		if g.TZ != "UTC" {
			// v0는 UTC만 쓴다. 장비별 타임존은 장비 레지스트리가 들어온 뒤에 붙인다
			// (기준 구현 ReferenceMapper와 같은 제약).
			return Rule{}, fmt.Errorf("아직 지원하지 않는 타임존 %q", g.TZ)
		}
		if g.TimeFormat == schemagen.TimeFormatNone {
			return Rule{}, fmt.Errorf("time 변환에 형식이 없다")
		}
	default:
		return Rule{}, fmt.Errorf("모르는 변환 %d", g.Transform)
	}
	return r, nil
}

// compileDict는 사전을 찾는다. 정수 대상은 IntDicts, 나머지는 StringDicts (schema/README.md §11).
func compileDict(t Tables, name string, target schemagen.FieldType) (*Dict, error) {
	switch target {
	case schemagen.TypeInt32, schemagen.TypeInt64, schemagen.TypeTimestamp:
		d, ok := t.IntDicts[name]
		if !ok {
			return nil, fmt.Errorf("정수 사전 %q가 없다", name)
		}
		out := &Dict{Name: d.Name, CaseInsensitive: d.CaseInsensitive, Ints: make(map[string]int64, len(d.Values))}
		for k, v := range d.Values {
			out.Ints[k] = v
		}
		return out, nil
	}
	d, ok := t.StringDicts[name]
	if !ok {
		return nil, fmt.Errorf("문자열 사전 %q가 없다", name)
	}
	out := &Dict{Name: d.Name, CaseInsensitive: d.CaseInsensitive, Strings: make(map[string][]byte, len(d.Values))}
	for k, v := range d.Values {
		out.Strings[k] = []byte(v)
	}
	return out, nil
}
