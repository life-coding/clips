// 파서·원천 칸·매핑·대장을 맞춰 보고 생성 코드와 같은 모양의 표를 만든다. Java Registry.resolveModule·checkEntries·
// checkAliases와 MappingTable.row의 규칙이다.

package mapcompile

import (
	"encoding/json"
	"math"
	"strconv"
	"strings"

	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
)

// origin은 콘텐츠의 출처다. 출처에 따라 번호를 어디서 읽고 어느 범위를 허락하는지가 다르다.
type origin int

const (
	// originContent는 콘텐츠 팩(schema/)이다. 번호는 빌드 대장에서 읽는다.
	originContent origin = iota
	// originUser는 사용자 등록 묶음이다. 번호는 묶음의 대장(server 메타데이터 저장소가 발급)에서 읽고 10억 이상이어야
	// 한다(ADR-0011 미결정 7의 결정).
	originUser
)

// sourceField는 원천 칸 하나다(log-schema.json의 fields 항목).
type sourceField struct {
	fieldName   string
	uniqueName  string
	searchIndex string
	notation    string
}

type sourceModule struct {
	key    string
	logID  string
	fields []sourceField
}

func (m *sourceModule) index(uniqueName string) int {
	for i := range m.fields {
		if m.fields[i].uniqueName == uniqueName {
			return i
		}
	}
	return -1
}

// unit은 한 번에 컴파일하는 콘텐츠 묶음이다(콘텐츠 팩 전체, 또는 등록 묶음 하나).
type unit struct {
	name       string
	origin     origin
	parsers    map[string]*schemagen.Parser
	parserIDs  []string // 출력 순서
	moduleKeys []string // 출력 순서
	source     map[string]*sourceModule
	mappings   map[string]*mappingDoc
	dicts      map[string]*dictTable // 매핑이 쓸 수 있는 사전
	ownDicts   []string              // 출력할 사전(콘텐츠 팩: 전부, 등록 묶음: 묶음의 것)
	fieldIDs   *fieldLedger
	moduleIDs  *moduleLedger
	// formatOf는 format_of 정의 → 주인 파서 id다(사용자 묶음만).
	formatOf map[string]string
}

// Compiled는 컴파일 결과다. 생성 코드(schemagen)와 같은 모양의 표 조각이고 catalog.Tables로 합친다.
// 만든 뒤 바뀌지 않는다.
type Compiled struct {
	Name        string
	Parsers     []schemagen.Parser
	Modules     []schemagen.Module
	Columns     map[schemagen.ModuleID][]schemagen.Column
	Mappings    map[schemagen.ModuleID][]schemagen.Mapping
	IntDicts    map[string]schemagen.IntDict
	StringDicts map[string]schemagen.StringDict
	// Expands는 펼치기가 있는 모듈의 표다(schemagen.ModuleExpands와 같은 모양, spec/journal/expand.md).
	Expands map[schemagen.ModuleID]schemagen.Expand
	// FormatOf는 format_of 정의 → 주인 파서 id다(S33, catalog.Tables.FormatOf). 없으면 nil.
	FormatOf map[string]string
	fieldIDs map[schemagen.FieldID]string
}

type compiler struct {
	ref  *Reference
	u    *unit
	ps   *problems
	out  *Compiled
	cl   *classifier
	user bool
}

func (r *Reference) compile(u *unit, ps *problems) *Compiled {
	c := &compiler{ref: r, u: u, ps: ps, user: u.origin == originUser,
		out: &Compiled{Name: u.name, Columns: map[schemagen.ModuleID][]schemagen.Column{},
			Mappings: map[schemagen.ModuleID][]schemagen.Mapping{}, IntDicts: map[string]schemagen.IntDict{},
			StringDicts: map[string]schemagen.StringDict{}, Expands: map[schemagen.ModuleID]schemagen.Expand{},
			fieldIDs: map[schemagen.FieldID]string{}},
		cl: &classifier{ref: r, dicts: u.dicts, derived: map[string]*dictTable{}, ps: ps}}
	// 분류 줄은 모든 매핑에 먼저 붙인다(Java Registry.load 순서). 이후 단계는 사람이 쓴 줄과 똑같이 다룬다.
	for _, key := range dataKeys(u.mappings) {
		c.cl.expand(u.mappings[key], u.name+" / "+key)
	}
	for _, id := range u.parserIDs {
		c.out.Parsers = append(c.out.Parsers, *u.parsers[id])
	}
	c.out.FormatOf = u.formatOf
	var remaining []schemagen.Column
	var remainingOwner []string
	for _, key := range u.moduleKeys {
		cols := c.resolveModule(key)
		for _, col := range cols {
			if !col.Mapped {
				remaining = append(remaining, col)
				remainingOwner = append(remainingOwner, key)
			}
		}
	}
	c.checkAliases(remaining, remainingOwner)
	c.checkLogIDs()
	c.emitDicts()
	if !ps.empty() {
		return nil
	}
	return c.out
}

// resolveModule은 모듈 하나를 표로 만든다. 돌려주는 칸 표는 별칭 검사에 쓴다.
func (c *compiler) resolveModule(key string) []schemagen.Column {
	where := c.u.name + " / " + key
	src, m := c.u.source[key], c.u.mappings[key]
	if src == nil {
		c.ps.add(where, "원천 칸 목록(log-schema)에 모듈이 없다")
		return nil
	}
	if m == nil {
		c.ps.add(where, "모듈 매핑이 없다")
		return nil
	}
	category := c.ref.categories[m.category]
	if category == nil {
		c.ps.add(where, "카테고리 %s가 없다(categories.json). 새 카테고리는 등록으로 만들 수 없다(ADR-0011 §9-4)", quote(m.category))
		return nil
	}
	if !c.user {
		if declared, ok := c.ref.moduleCategories[key]; !ok || declared != m.category {
			c.ps.add(where, "categories.json의 module_categories(%s)와 매핑의 category(%s)가 어긋난다", quote(declared), quote(m.category))
			return nil
		}
	}
	parser := c.u.parsers[m.parser]
	if parser == nil {
		c.ps.add(where, "매핑이 가리키는 파서 정의 %s가 없다", quote(m.parser))
		return nil
	}
	for _, dt := range parser.DeviceTypes {
		if _, ok := c.ref.deviceTypes[dt]; !ok {
			c.ps.add(where, "파서 %s의 device_types에 사전에 없는 이름 %s가 있다(dictionaries/device-type.json)", parser.ID, quote(dt))
		}
	}
	if !c.parserFitsModule(parser, src, where) {
		return nil
	}
	moduleID, ok := c.moduleID(key, where)
	if !ok {
		return nil
	}
	cols := c.resolveColumns(key, src, m, parser, where)
	if cols == nil {
		return nil
	}
	c.checkEntries(where, src, m.common, c.ref.commonByName, "공통")
	c.checkEntries(where, src, m.categoryFields, category.fields, "카테고리 "+category.name)
	c.checkSummary(where, m, category)
	expand, okExpand := c.compileExpand(where, src, m, category, cols)
	if !okExpand {
		return nil
	}
	var rows []schemagen.Mapping
	for i := range m.common {
		rows = c.row(rows, where, src, cols, &m.common[i], c.ref.commonByName[m.common[i].target], parser)
	}
	for i := range m.categoryFields {
		rows = c.row(rows, where, src, cols, &m.categoryFields[i], category.fields[m.categoryFields[i].target], parser)
	}
	id := schemagen.ModuleID(moduleID)
	c.out.Modules = append(c.out.Modules, schemagen.Module{ID: id, Key: key, Category: m.category, ParserID: parser.ID,
		DeviceTypes: parser.DeviceTypes, ColumnCount: len(src.fields), SourceLogID: src.logID})
	c.out.Columns[id] = cols
	c.out.Mappings[id] = rows
	if expand != nil {
		c.out.Expands[id] = *expand
	}
	return cols
}

// parserFitsModule은 파서 정의가 이 모듈의 칸 구성과 맞는지 본다(Java Registry.checkParserFitsModule). 어긋나면
// 파싱이 조용히 밀려서 더 나쁘다.
func (c *compiler) parserFitsModule(p *schemagen.Parser, src *sourceModule, where string) bool {
	n := len(src.fields)
	ok := true
	if p.MinFields > n {
		c.ps.add(where, "파서 %s의 min_fields(%d)가 칸 수(%d)보다 많다", p.ID, p.MinFields, n)
		ok = false
	}
	if n > p.Limits.MaxFields {
		c.ps.add(where, "칸 수(%d)가 파서 %s의 max_fields(%d)를 넘는다", n, p.ID, p.Limits.MaxFields)
		ok = false
	}
	switch p.ModuleSource {
	case schemagen.ModuleSourceColumn:
		if p.ModuleColumn < 0 || p.ModuleColumn >= n {
			c.ps.add(where, "module_id_source 칸(%d)이 칸 범위를 벗어난다", p.ModuleColumn)
			return false
		}
		// 원천은 로그 종류 칸의 searchIndex를 'module'로 쓴다(XTG module_flag, DPX module_id).
		if f := src.fields[p.ModuleColumn]; !strings.EqualFold(f.searchIndex, "module") {
			c.ps.add(where, "module_id_source 칸(%d)이 %s(searchIndex=%s)다. 로그 종류 칸이 아니다", p.ModuleColumn,
				quote(f.fieldName), quote(f.searchIndex))
			ok = false
		}
	case schemagen.ModuleSourceHeader, schemagen.ModuleSourceKey:
		// 봉투 칸(syslog.*)으로 고르면 모듈에 그 칸이 없어도 된다 — 봉투 값은 칸 표와 무관하게 읽힌다.
		if !contains(schemagen.EnvelopeFields, p.ModuleName) && src.index(p.ModuleName) < 0 {
			c.ps.add(where, "module_id_source 칸 %s가 모듈에 없다(파서 %s)", quote(p.ModuleName), p.ID)
			ok = false
		}
	case schemagen.ModuleSourceConst:
		// 로그 종류가 하나뿐인 정의다. 다른 모듈이 같은 정의를 가리키면 줄에서 고를 방법이 없다.
		if p.ModuleName != src.logID {
			c.ps.add(where, "파서 %s는 const:%s 하나만 다루는데 이 모듈의 logId는 %s다", p.ID, quote(p.ModuleName), quote(src.logID))
			ok = false
		}
	}
	return ok
}

// moduleID는 모듈의 module_id다. 콘텐츠 팩은 빌드 대장, 등록 묶음은 묶음의 대장에서 읽는다.
func (c *compiler) moduleID(key, where string) (uint32, bool) {
	id, ok := c.u.moduleIDs.ids[key]
	if !ok {
		c.ps.add(where, "module_id 대장에 모듈이 없다(번호는 대장이 발급한다)")
		return 0, false
	}
	if !c.user {
		return id, true
	}
	// 빌드 대장의 번호는 모두 UserIDFrom보다 작다(LoadReference가 확인한다). 그래서 범위 검사가 곧 빌드 대장과의
	// 겹침 검사다.
	if id < UserIDFrom {
		c.ps.add(where, "module_id %d는 사용자 범위(%d 이상) 밖이다. 빌드 대장 번호와 겹칠 수 있다", id, UserIDFrom)
		return 0, false
	}
	if _, clash := c.ref.moduleLedger.ids[key]; clash {
		c.ps.add(where, "모듈 키가 콘텐츠 팩 모듈 키와 겹친다(폐기된 모듈 포함). 다른 키를 쓴다")
		return 0, false
	}
	return id, true
}

// resolveColumns는 칸마다 표준 타입·field_id 둘(원래 이름, raw.<칸>)·질의 이름을 붙인다.
func (c *compiler) resolveColumns(key string, src *sourceModule, m *mappingDoc, p *schemagen.Parser, where string) []schemagen.Column {
	lo, hi, ok := c.fieldBlock(key, where)
	if !ok {
		return nil
	}
	consumed := m.consumed()
	switch p.ModuleSource {
	case schemagen.ModuleSourceColumn:
		consumed[src.fields[p.ModuleColumn].uniqueName] = true
	case schemagen.ModuleSourceHeader, schemagen.ModuleSourceKey:
		consumed[p.ModuleName] = true
	}
	cols := make([]schemagen.Column, 0, len(src.fields))
	queryNames := map[string]bool{}
	before := len(c.ps.list)
	for _, f := range src.fields {
		w := where + " / " + f.uniqueName
		typ, ok := c.columnType(key, &f)
		if !ok {
			c.ps.add(w, "타입 표기 %s를 표준 타입으로 매핑할 수 없다(types.json notation_map)", quote(f.notation))
			continue
		}
		fid, ok1 := c.fieldID(key+"."+f.uniqueName, typ, lo, hi, w)
		rawID, ok2 := c.fieldID(key+".raw."+f.uniqueName, schemagen.TypeString, lo, hi, w)
		if !ok1 || !ok2 {
			continue
		}
		queryName := f.uniqueName
		if c.ref.reserved[queryName] {
			// 공통·카테고리 필드·헤더와 같은 이름이면 질의 이름만 dev.<이름>으로 바꾼다(ADR-0011 §4, Registry.deviceQueryName).
			queryName = "dev." + queryName
		}
		if queryNames[queryName] {
			c.ps.add(w, "질의 이름 %s가 같은 모듈의 다른 칸과 겹친다", quote(queryName))
			continue
		}
		queryNames[queryName] = true
		cols = append(cols, schemagen.Column{Name: f.uniqueName, FieldID: fid, RawFieldID: rawID, Type: typ,
			Mapped: consumed[f.uniqueName], TimeFormat: c.ref.notationFormats[f.notation], QueryName: queryName,
			Collation: c.ref.collations[typ], Normalize: c.ref.normalizers[typ]})
	}
	if len(c.ps.list) > before || c.ps.truncated {
		return nil
	}
	return cols
}

func (c *compiler) columnType(key string, f *sourceField) (schemagen.FieldType, bool) {
	if !c.user {
		// 개별 결정(type-overrides.json)은 콘텐츠 팩 모듈에만 있다. 등록 묶음은 표기 매핑표만 쓴다.
		if t, ok := c.ref.overrides[key+"."+f.fieldName]; ok {
			return t, true
		}
	}
	t, ok := c.ref.notations[f.notation]
	return t, ok
}

// fieldBlock은 모듈의 장비 고유 필드 블록 [lo, hi]다.
func (c *compiler) fieldBlock(key, where string) (lo, hi uint32, ok bool) {
	base, found := c.u.fieldIDs.blocks[key]
	if !found {
		c.ps.add(where, "field_id 대장에 모듈 블록(module_device_blocks)이 없다")
		return 0, 0, false
	}
	// 블록이 사용자 범위 안이면 블록 안의 번호도 빌드 대장(모두 UserIDFrom 미만, LoadReference가 확인)과 겹치지 않는다.
	if c.user && (base < UserIDFrom || base%UserFieldBlockSize != 0 || base > math.MaxUint32-UserFieldBlockSize) {
		c.ps.add(where, "field_id 블록 시작 %d는 %d 이상이고 %d의 배수여야 한다(ADR-0011 미결정 7). 빌드 대장 번호와 겹칠 수 있다", base, UserIDFrom, UserFieldBlockSize)
		return 0, 0, false
	}
	return base, base + UserFieldBlockSize - 1, true
}

// fieldID는 대장에서 키의 번호를 읽고 블록·타입·범위를 본다.
func (c *compiler) fieldID(key string, typ schemagen.FieldType, lo, hi uint32, where string) (schemagen.FieldID, bool) {
	id, ok := c.u.fieldIDs.ids[key]
	if !ok {
		c.ps.add(where, "field_id 대장에 키 %s가 없다(번호는 대장이 발급한다)", quote(key))
		return 0, false
	}
	if uint32(id) < lo || uint32(id) > hi {
		c.ps.add(where, "field_id %d(키 %s)가 모듈 블록 [%d, %d] 밖이다", id, quote(key), lo, hi)
		return 0, false
	}
	// 같은 번호로 타입을 바꾸면 지난 세그먼트의 값과 뜻이 달라진다(spec/journal/README.md §1.3, FieldIdLedger.allocate).
	if recorded := c.u.fieldIDs.types[key]; recorded != "" && wireTypes[recorded] != typ {
		c.ps.add(where, "field_id %d(키 %s)의 대장 타입 %s와 칸 타입이 다르다. 같은 번호로 타입을 바꾸지 않는다", id, quote(key), quote(recorded))
		return 0, false
	}
	if owner, dup := c.out.fieldIDs[id]; dup {
		c.ps.add(where, "field_id %d가 %s와 %s에 겹친다", id, quote(owner), quote(key))
		return 0, false
	}
	c.out.fieldIDs[id] = key
	return id, true
}

// checkEntries는 매핑 줄이 기존 필드만 가리키고 값이 대상의 타입·닫힌 목록에 맞는지 본다(Java Registry.checkEntries).
func (c *compiler) checkEntries(where string, src *sourceModule, entries []entry, targets map[string]*modelField, layer string) {
	seen := map[string]bool{}
	for i := range entries {
		e := &entries[i]
		w := where + " / " + e.target
		target := targets[e.target]
		if target == nil {
			// 사용자는 기존 공통·카테고리 필드로만 매핑한다. 새 필드는 저장 컬럼·질의·사전이 따라와야 해서 콘텐츠 팩
			// 릴리스로만 더한다(ADR-0011 §9-4).
			c.ps.add(w, "%s 필드에 %s가 없다. 새 공통·카테고리 필드는 등록으로 만들 수 없다", layer, quote(e.target))
			continue
		}
		if seen[e.target] {
			c.ps.add(w, "같은 대상 필드를 두 번 매핑했다")
			continue
		}
		seen[e.target] = true
		for _, col := range e.from {
			if src.index(col) < 0 {
				c.ps.add(w, "원천에 칸 %s가 없다", quote(col))
			}
		}
		switch e.transform {
		case tDict:
			c.checkDictEntry(w, e, target)
		case tTime:
			if _, ok := c.ref.timeFormats[e.format]; !ok {
				c.ps.add(w, "time 형식 %s는 transforms.json에 없다", quote(e.format))
			}
			if target.typ != schemagen.TypeTimestamp {
				c.ps.add(w, "time 변환의 대상은 timestamp여야 한다")
			}
		case tSum:
			if target.typ != schemagen.TypeInt64 && target.typ != schemagen.TypeInt32 {
				c.ps.add(w, "sum 변환의 대상은 정수여야 한다")
			}
			if len(e.from) < 2 {
				c.ps.add(w, "sum 변환은 칸이 둘 이상이어야 한다")
			}
		case tConst:
			c.checkEnumValue(w, target, e.value)
		}
	}
}

func (c *compiler) checkDictEntry(where string, e *entry, target *modelField) {
	t := c.dict(e.table)
	if t == nil {
		c.ps.add(where, "사전 표 %s가 없다", quote(e.table))
		return
	}
	if t.targetField != target.name {
		c.ps.add(where, "사전 표 %s의 target_field는 %s인데 대상 필드는 %s다", t.name, quote(t.targetField), target.name)
		return
	}
	if e.onUnknown != "keep_raw" {
		c.ps.add(where, "on_unknown은 keep_raw만 쓴다. 모르는 코드를 버리지 않는다")
	}
	for _, k := range dataKeys(t.values) {
		c.checkEnumValue(where+" / 사전 "+t.name+" 키 "+quote(k), target, t.values[k])
	}
}

// dict는 매핑이 쓸 수 있는 사전(콘텐츠 팩·등록 묶음·파생)을 찾는다.
func (c *compiler) dict(name string) *dictTable {
	if t := c.u.dicts[name]; t != nil {
		return t
	}
	return c.cl.derived[name]
}

// checkEnumValue는 사전·const가 담으려는 값이 대상의 타입과 닫힌 목록에 맞는지 본다.
func (c *compiler) checkEnumValue(where string, target *modelField, value string) {
	if target.typ == schemagen.TypeBool {
		// bool 값 사전·const는 JSON true/false로 적는다. 다른 값은 ingest가 bool로 못 바꿔 모든 줄이 raw.<칸>으로 떨어진다
		// (Java Registry.checkEnumValue와 같다).
		if value != "true" && value != "false" {
			c.ps.add(where, "bool 필드에 true/false가 아닌 값 %s를 담으려 한다", quote(value))
		}
		return
	}
	if target.typ == schemagen.TypeInt32 || target.typ == schemagen.TypeInt64 {
		if _, err := strconv.ParseInt(value, 10, 64); err != nil {
			c.ps.add(where, "정수 필드에 숫자가 아닌 값 %s를 담으려 한다", quote(value))
		}
		return
	}
	if len(target.enum) > 0 && !contains(target.enum, value) {
		c.ps.add(where, "값 %s가 필드 %s의 닫힌 목록에 없다", quote(value), target.name)
	}
}

// row는 매핑 한 줄을 생성 코드의 Mapping으로 푼다(Java MappingTable.row). 칸은 번호로, 대상은 field_id로, 상수는
// 대상 타입 값으로 바꿔 둔다 — 데이터 경로가 이름으로 찾지 않게 한다.
func (c *compiler) row(rows []schemagen.Mapping, where string, src *sourceModule, cols []schemagen.Column,
	e *entry, target *modelField, p *schemagen.Parser) []schemagen.Mapping {
	if target == nil {
		return rows // checkEntries가 이미 이유를 남겼다
	}
	w := where + " / " + e.target
	r := schemagen.Mapping{Target: target.id, TargetName: target.name, TargetType: target.typ, InHeader: target.inHeader,
		From: []int{}, RawFieldIDs: []schemagen.FieldID{}}
	switch e.transform {
	case tCopy:
		r.Transform = schemagen.TransformCopy
	case tConst:
		r.Transform = schemagen.TransformConst
	case tDict:
		r.Transform = schemagen.TransformDict
	case tTime:
		r.Transform = schemagen.TransformTime
	case tSum:
		r.Transform = schemagen.TransformSum
	}
	for _, name := range e.from {
		i := src.index(name)
		if i < 0 {
			return rows
		}
		r.From = append(r.From, i)
		r.RawFieldIDs = append(r.RawFieldIDs, cols[i].RawFieldID)
	}
	switch e.transform {
	case tConst:
		switch target.typ {
		case schemagen.TypeInt32, schemagen.TypeInt64, schemagen.TypeTimestamp:
			n, err := strconv.ParseInt(e.value, 10, 64)
			if err != nil {
				c.ps.add(w, "const 값 %s가 대상 타입으로 바뀌지 않는다", quote(e.value))
				return rows
			}
			if target.typ == schemagen.TypeInt32 && (n < math.MinInt32 || n > math.MaxInt32) {
				c.ps.add(w, "const 값이 int32 범위 밖이다")
				return rows
			}
			r.ConstInt = n
		case schemagen.TypeBool:
			// bool 상수는 1(true)·0(false)다(생성기 MappingTable과 같다). 값 모양은 checkEnumValue가 이미 봤다.
			if e.value != "true" && e.value != "false" {
				return rows
			}
			if e.value == "true" {
				r.ConstInt = 1
			}
		case schemagen.TypeString:
			r.ConstString = e.value
		case schemagen.TypeCountry:
			r.ConstString = strings.ToUpper(e.value)
		default:
			c.ps.add(w, "이 타입 대상의 const는 표로 옮기지 않는다")
			return rows
		}
	case tDict:
		r.Dict = e.table
	case tTime:
		tf, ok := c.ref.timeFormats[e.format]
		if !ok {
			return rows
		}
		r.TimeFormat = tf
		r.TZ = e.timezone
		if r.TZ == "" {
			r.TZ = p.DefaultTimezone
		}
	}
	return append(rows, r)
}

// checkAliases는 남은 장비 고유 칸 이름이 별칭과 겹치지 않는지 본다. 겹치면 그 이름으로 검색할 때 엉뚱한 결과가 나온다
// (Java Registry.checkAliases, ADR-0011 §4).
func (c *compiler) checkAliases(remaining []schemagen.Column, owners []string) {
	for i, col := range remaining {
		if target, ok := c.ref.aliases[col.QueryName]; ok {
			c.ps.add(c.u.name+" / "+owners[i]+" / "+col.Name,
				"남은 장비 고유 필드 이름 %s가 별칭(→ %s)과 겹친다. 칸을 매핑하거나 이름을 바꾼다", quote(col.QueryName), target)
		}
	}
}

// checkLogIDs는 한 파서 안에서 원천 logId가 겹치지 않는지 본다. 겹치면 줄에서 모듈을 고를 수 없다.
func (c *compiler) checkLogIDs() {
	seen := map[string]string{}
	for _, m := range c.out.Modules {
		k := m.ParserID + "\x00" + m.SourceLogID
		if m.SourceLogID == "" {
			c.ps.add(c.u.name+" / "+m.Key, "원천 logId가 비어 있어 모듈을 고를 수 없다")
			continue
		}
		if prev, dup := seen[k]; dup {
			c.ps.add(c.u.name+" / "+m.Key, "원천 logId %s가 모듈 %s와 겹친다", quote(m.SourceLogID), prev)
		}
		seen[k] = m.Key
	}
}

// emitDicts는 출력할 사전을 생성 코드 모양으로 만든다. 대상이 정수 공통 필드면 IntDicts, 아니면 StringDicts
// (Java GoEmitter.dictionaries).
func (c *compiler) emitDicts() {
	names := append([]string{}, c.u.ownDicts...)
	names = append(names, dataKeys(c.cl.derived)...)
	for _, name := range names {
		t := c.dict(name)
		if t == nil {
			continue
		}
		target := c.ref.commonByName[t.targetField]
		if target != nil && (target.typ == schemagen.TypeInt32 || target.typ == schemagen.TypeInt64) {
			d := schemagen.IntDict{Name: t.name, TargetField: t.targetField, CaseInsensitive: t.caseInsensitive,
				Values: make(map[string]int64, len(t.values))}
			for k, v := range t.values {
				n, err := strconv.ParseInt(v, 10, 64)
				if err != nil {
					c.ps.add(c.u.name+" / 사전 "+t.name, "정수 사전에 숫자가 아닌 값 %s(키 %s)", quote(v), quote(k))
					continue
				}
				d.Values[k] = n
			}
			c.out.IntDicts[t.name] = d
			continue
		}
		d := schemagen.StringDict{Name: t.name, TargetField: t.targetField, CaseInsensitive: t.caseInsensitive,
			Values: make(map[string]string, len(t.values))}
		for k, v := range t.values {
			d.Values[k] = v
		}
		c.out.StringDicts[t.name] = d
	}
}

// logSchemaModuleJSON은 log-schema.json의 모듈 항목이다. 컴파일에 쓰는 칸만 읽는다.
type logSchemaModuleJSON struct {
	LogID  json.RawMessage `json:"logId"`
	Fields []struct {
		Section     string `json:"section"`
		FieldName   string `json:"fieldName"`
		SearchIndex string `json:"searchIndex"`
		Type        string `json:"type"`
	} `json:"fields"`
}

// readSourceModule은 원천 모듈 항목 하나를 읽는다. 같은 이름의 칸이 둘 이상이면 '<section>.<이름>'으로 바꾼다
// (Java SourceSchema.readModule).
func readSourceModule(key string, raw json.RawMessage, where string, user bool, ps *problems) *sourceModule {
	var mj logSchemaModuleJSON
	if err := json.Unmarshal(raw, &mj); err != nil {
		ps.add(where, "모듈 항목을 읽지 못했다: %v", err)
		return nil
	}
	logID, err := textOf(mj.LogID)
	if err != nil {
		ps.add(where, "logId: %v", err)
		return nil
	}
	if user && (len(mj.Fields) == 0 || len(mj.Fields) > MaxColumnsPerModule) {
		ps.add(where, "칸 수 %d는 1~%d여야 한다", len(mj.Fields), MaxColumnsPerModule)
		return nil
	}
	if user && !validToken(logID) {
		ps.add(where, "logId는 1~%d바이트, 제어문자 없음이다", MaxIDBytes)
		return nil
	}
	counts := map[string]int{}
	for _, f := range mj.Fields {
		counts[f.FieldName]++
	}
	m := &sourceModule{key: key, logID: logID}
	unique := map[string]bool{}
	for _, f := range mj.Fields {
		if f.FieldName == "" || f.Type == "" {
			ps.add(where, "칸에 fieldName·type이 있어야 한다")
			return nil
		}
		name := f.FieldName
		if counts[name] > 1 {
			name = f.Section + "." + name
		}
		if user && (!validName(name) || unique[name]) {
			ps.add(where, "칸 이름 %s: 1~%d바이트, 제어문자 없음, 모듈 안에서 유일해야 한다", quote(name), MaxNameBytes)
			return nil
		}
		unique[name] = true
		m.fields = append(m.fields, sourceField{fieldName: f.FieldName, uniqueName: name, searchIndex: f.SearchIndex, notation: f.Type})
	}
	return m
}
