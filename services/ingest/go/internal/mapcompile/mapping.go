// 모듈 매핑(schema/model/mappings/*.json)을 읽고, ocsf 블록을 분류 필드 매핑 줄로 푼다.
// Java ModuleMapping.read와 OcsfClassification.expand와 같은 규칙이다.

package mapcompile

import (
	"encoding/json"
	"fmt"
	"strconv"
	"strings"
)

type transform int

const (
	tCopy transform = iota
	tConst
	tDict
	tTime
	tSum
)

var transformNames = map[string]transform{"copy": tCopy, "const": tConst, "dict": tDict, "time": tTime, "sum": tSum}

// entry는 매핑 한 줄이다.
type entry struct {
	target    string
	transform transform
	from      []string
	table     string
	onUnknown string
	value     string
	format    string
	timezone  string
}

// classSource는 분류 값 하나의 출처: 고정값 또는 칸 + 사전.
type classSource struct {
	constValue int64
	from       string
	table      string
}

func (s *classSource) isConst() bool { return s.from == "" }

type mappingDoc struct {
	module         string
	parser         string
	category       string
	classUID       int
	activity       classSource
	status         *classSource
	common         []entry
	categoryFields []entry
	expand         *expandDoc // nil이면 펼치지 않는다
}

// consumed는 매핑이 소비한 칸 이름이다: common·category_fields와 펼치기가 읽는 칸. 나머지 칸이 장비 고유 필드가 된다.
// 펼치기 칸도 매핑된 칸이다 — 그 값은 펼친 레코드에 있다(spec/journal/expand.md §2.3, Java ModuleMapping.consumedColumns).
func (m *mappingDoc) consumed() map[string]bool {
	out := m.entryColumns()
	if m.expand != nil {
		for _, r := range m.expand.rows {
			for _, col := range r.from {
				out[col] = true
			}
		}
	}
	return out
}

// entryColumns는 common·category_fields가 읽는 칸 이름이다(펼치기 칸 제외, Java ModuleMapping.entryColumns).
func (m *mappingDoc) entryColumns() map[string]bool {
	out := map[string]bool{}
	for _, list := range [][]entry{m.common, m.categoryFields} {
		for i := range list {
			for _, c := range list[i].from {
				out[c] = true
			}
		}
	}
	return out
}

func (m *mappingDoc) commonEntry(target string) *entry {
	for i := range m.common {
		if m.common[i].target == target {
			return &m.common[i]
		}
	}
	return nil
}

type mappingJSON struct {
	Module   string `json:"module"`
	Parser   string `json:"parser"`
	Category string `json:"category"`
	Ocsf     *struct {
		ClassUID json.RawMessage `json:"class_uid"`
		Activity json.RawMessage `json:"activity_id"`
		Status   json.RawMessage `json:"status_id"`
	} `json:"ocsf"`
	Common         []entryJSON     `json:"common"`
	CategoryFields []entryJSON     `json:"category_fields"`
	Expand         json.RawMessage `json:"expand"`
}

type entryJSON struct {
	Target    string          `json:"target"`
	Transform string          `json:"transform"`
	From      json.RawMessage `json:"from"`
	Table     string          `json:"table"`
	OnUnknown *string         `json:"on_unknown"`
	Value     json.RawMessage `json:"value"`
	Format    string          `json:"format"`
	Timezone  string          `json:"timezone"`
	Reason    string          `json:"reason"`
}

// readMapping은 모듈 매핑 하나를 읽는다. 실패하면 nil과 이유.
func readMapping(raw []byte, where string, limit int, user bool, ps *problems) *mappingDoc {
	var mj mappingJSON
	if err := decodeDoc(raw, &mj, limit); err != nil {
		ps.add(where, "%v", err)
		return nil
	}
	if mj.Module == "" || mj.Parser == "" || mj.Category == "" {
		ps.add(where, "module·parser·category가 있어야 한다")
		return nil
	}
	where = where + " / " + mj.Module
	before := len(ps.list)
	m := &mappingDoc{module: mj.Module, parser: mj.Parser, category: mj.Category}
	if mj.Ocsf == nil {
		ps.add(where, "ocsf 블록이 없다(ADR-0011 §3: 모든 모듈은 OCSF 클래스를 정한다)")
	} else {
		readOcsfBlock(m, mj.Ocsf.ClassUID, mj.Ocsf.Activity, mj.Ocsf.Status, where+" / ocsf", ps)
	}
	if user && len(mj.Common)+len(mj.CategoryFields) > MaxMappingRows {
		ps.add(where, "매핑 줄 %d개가 상한 %d를 넘는다", len(mj.Common)+len(mj.CategoryFields), MaxMappingRows)
		return nil
	}
	m.common = readEntries(mj.Common, where+" / common", ps)
	m.categoryFields = readEntries(mj.CategoryFields, where+" / category_fields", ps)
	if len(mj.Expand) > 0 && string(mj.Expand) != "null" {
		m.expand = readExpand(mj.Expand, where+" / expand", user, ps)
	}
	if len(ps.list) > before || ps.truncated {
		return nil
	}
	return m
}

func readOcsfBlock(m *mappingDoc, classUID, activity, status json.RawMessage, where string, ps *problems) {
	s, err := textOf(classUID)
	n, perr := strconv.Atoi(s)
	if err != nil || perr != nil || n <= 0 {
		ps.add(where, "class_uid는 양의 정수다")
	}
	m.classUID = n
	if len(activity) == 0 {
		ps.add(where, "activity_id가 없다")
	} else if src, ok := readClassSource(activity, where+" / activity_id", ps); ok {
		m.activity = src
	}
	if len(status) > 0 && string(status) != "null" {
		if src, ok := readClassSource(status, where+" / status_id", ps); ok {
			m.status = &src
		}
	}
}

// readClassSource는 정수 하나(고정값) 또는 {"from": 칸, "table": 사전}이다.
func readClassSource(raw json.RawMessage, where string, ps *problems) (classSource, bool) {
	var n int64
	if err := json.Unmarshal(raw, &n); err == nil {
		return classSource{constValue: n}, true
	}
	var obj struct {
		From  string `json:"from"`
		Table string `json:"table"`
	}
	if err := json.Unmarshal(raw, &obj); err != nil || obj.From == "" || obj.Table == "" {
		ps.add(where, "정수 또는 {\"from\", \"table\"} 객체다")
		return classSource{}, false
	}
	return classSource{from: obj.From, table: obj.Table}, true
}

func readEntries(list []entryJSON, where string, ps *problems) []entry {
	out := make([]entry, 0, len(list))
	for _, ej := range list {
		w := where + " / " + ej.Target
		if ej.Target == "" {
			ps.add(where, "target이 없다")
			continue
		}
		t, ok := transformNames[strings.ToLower(ej.Transform)]
		if !ok {
			// 변환은 transforms.json의 닫힌 목록이다. 새 변환 종류를 만들지 않는다(ADR-0009 §1).
			ps.add(w, "변환 %s는 copy·const·dict·time·sum이 아니다", quote(ej.Transform))
			continue
		}
		from, err := textList(ej.From)
		if err != nil {
			ps.add(w, "from: %v", err)
			continue
		}
		e := entry{target: ej.Target, transform: t, from: from, table: ej.Table, onUnknown: "keep_raw",
			format: ej.Format, timezone: ej.Timezone}
		if ej.OnUnknown != nil {
			e.onUnknown = *ej.OnUnknown
		}
		hasValue := len(ej.Value) > 0 && string(ej.Value) != "null"
		if hasValue {
			if e.value, err = textOf(ej.Value); err != nil {
				ps.add(w, "value: %v", err)
				continue
			}
		}
		// const와 sum은 장비 로그에 없는 값을 만들어 내는 변환이다. 근거가 없으면 다음 사람이 검증할 수 없다.
		switch {
		case (t == tConst || t == tSum) && ej.Reason == "":
			ps.add(w, "%s 변환에는 reason이 필요하다", ej.Transform)
		case t != tConst && len(from) == 0:
			ps.add(w, "%s 변환에는 from이 필요하다", ej.Transform)
		case t == tConst && !hasValue:
			ps.add(w, "const 변환에는 value가 필요하다")
		case t == tDict && ej.Table == "":
			ps.add(w, "dict 변환에는 table이 필요하다")
		case t == tTime && ej.Format == "":
			ps.add(w, "time 변환에는 format이 필요하다")
		default:
			out = append(out, e)
		}
	}
	return out
}

// classifier는 매핑의 ocsf 블록을 분류 필드 줄로 푼다. 파생 사전(<사전>.<대상>)을 모은다.
type classifier struct {
	ref     *Reference
	dicts   map[string]*dictTable // 매핑이 쓸 수 있는 사전(콘텐츠 팩 + 등록 묶음)
	derived map[string]*dictTable
	ps      *problems
}

// expand는 분류 줄을 공통 매핑 끝에 붙인다(Java OcsfClassification.expand). category_uid·type_uid는 계산하고
// action_id·disposition_id는 action 줄에서 유도한다 — 사람이 같은 값을 두 곳에 쓰면 어긋나기 때문이다. 결과는
// 기존 다섯 변환(const·dict)뿐이라 엔진은 새 변환을 몰라도 된다.
func (cl *classifier) expand(m *mappingDoc, where string) bool {
	where += " / ocsf"
	before := len(cl.ps.list)
	for i := range m.common {
		if classificationFields[m.common[i].target] {
			cl.ps.add(where, "분류 필드 %s는 common에 쓰지 않고 ocsf 블록에 쓴다(category_uid·type_uid·action_id·disposition_id는 컴파일러가 계산한다)", m.common[i].target)
		}
	}
	c, reason := cl.ref.ocsf.usableClass(m.classUID)
	if c == nil {
		cl.ps.add(where, "%s", reason)
		return false
	}
	cat := cl.ref.categories[m.category]
	if cat == nil {
		cl.ps.add(where, "카테고리 %s가 없다(categories.json)", quote(m.category))
		return false
	}
	if !cat.ocsfClasses[m.classUID] {
		cl.ps.add(where, "class_uid %d는 카테고리 %s의 ocsf_classes에 없다", m.classUID, cat.name)
		return false
	}
	rows := []entry{constRow("class_uid", int64(c.uid)), constRow("category_uid", int64(c.categoryUID))}
	activities := c.enumOf("activity_id")
	if activities == nil {
		cl.ps.add(where, "클래스 %d에 activity_id enum이 없다", c.uid)
		return false
	}
	classBase := int64(c.uid) * 100
	if m.activity.isConst() {
		cl.requireIn(activities, m.activity.constValue, where+" / activity_id")
		rows = append(rows, constRow("activity_id", m.activity.constValue), constRow("type_uid", classBase+m.activity.constValue))
	} else if t := cl.requireTable(m.activity.table, "activity_id", where); t != nil {
		cl.requireTableIn(t, activities, where)
		rows = append(rows, dictRow("activity_id", m.activity.from, t.name))
		derived := cl.derive(t, "type_uid", func(v string) (string, bool) {
			n, err := strconv.ParseInt(v, 10, 64)
			return strconv.FormatInt(classBase+n, 10), err == nil
		}, where)
		if derived != nil {
			rows = append(rows, dictRow("type_uid", m.activity.from, derived.name))
		}
	}
	if m.status != nil {
		rows = cl.statusRows(c, m.status, rows, where)
	}
	rows = cl.actionRows(m, c, rows, where)
	if len(cl.ps.list) > before || cl.ps.truncated {
		return false
	}
	m.common = append(m.common, rows...)
	return true
}

func (cl *classifier) statusRows(c *ocsfClass, status *classSource, rows []entry, where string) []entry {
	statuses := c.enumOf("status_id")
	if statuses == nil {
		cl.ps.add(where, "클래스 %d에 status_id가 없다", c.uid)
		return rows
	}
	if !sameEnum(statuses, cl.ref.ocsf.base.enumOf("status_id")) {
		// 표시용 사전 status_id는 기본 값 집합 하나다. 값 집합이 다른 클래스(Finding 등)에 채우면 화면이 틀린 라벨을 보인다.
		cl.ps.add(where, "클래스 %s의 status_id 값 집합이 기본 집합과 달라 아직 채우지 않는다", c.caption)
		return rows
	}
	if status.isConst() {
		cl.requireIn(statuses, status.constValue, where+" / status_id")
		return append(rows, constRow("status_id", status.constValue))
	}
	if t := cl.requireTable(status.table, "status_id", where); t != nil {
		cl.requireTableIn(t, statuses, where)
		rows = append(rows, dictRow("status_id", status.from, t.name))
	}
	return rows
}

func (cl *classifier) actionRows(m *mappingDoc, c *ocsfClass, rows []entry, where string) []entry {
	action := m.commonEntry("action")
	if action == nil {
		return rows
	}
	for _, attr := range []string{"action_id", "disposition_id"} {
		if c.enumOf(attr) == nil {
			cl.ps.add(where, "클래스 %s에 %s가 없는데 action을 매핑했다", c.caption, attr)
			return rows
		}
	}
	switch action.transform {
	case tConst:
		codes, ok := cl.ref.actionCodes[action.value]
		if !ok {
			cl.ps.add(where, "action 값 %s가 action-ocsf.json에 없다", quote(action.value))
			return rows
		}
		return append(rows, constRow("action_id", codes[0]), constRow("disposition_id", codes[1]))
	case tDict:
		src := cl.dicts[action.table]
		if src == nil {
			cl.ps.add(where, "action 사전 %s가 없다", quote(action.table))
			return rows
		}
		for i, attr := range []string{"action_id", "disposition_id"} {
			d := cl.derive(src, attr, func(label string) (string, bool) {
				codes, ok := cl.ref.actionCodes[label]
				return strconv.FormatInt(codes[i], 10), ok
			}, where)
			if d != nil {
				rows = append(rows, dictRow(attr, action.from[0], d.name))
			}
		}
		return rows
	}
	cl.ps.add(where, "action이 const·dict가 아니라 action_id·disposition_id를 유도할 수 없다")
	return rows
}

func (cl *classifier) requireTable(name, target, where string) *dictTable {
	t := cl.dicts[name]
	if t == nil {
		cl.ps.add(where, "사전 표 %s가 없다", quote(name))
		return nil
	}
	if t.targetField != target {
		cl.ps.add(where, "사전 표 %s의 target_field는 %s여야 한다(지금 %s)", name, target, quote(t.targetField))
		return nil
	}
	return t
}

func (cl *classifier) requireTableIn(t *dictTable, allowed map[int64]string, where string) {
	for _, k := range dataKeys(t.values) {
		n, err := strconv.ParseInt(t.values[k], 10, 64)
		if err != nil {
			cl.ps.add(where, "사전 %s 키 %s: 정수가 아닌 값 %s", t.name, quote(k), quote(t.values[k]))
			continue
		}
		cl.requireIn(allowed, n, fmt.Sprintf("%s / 사전 %s 키 %s", where, t.name, quote(k)))
	}
}

func (cl *classifier) requireIn(allowed map[int64]string, v int64, where string) {
	if _, ok := allowed[v]; !ok {
		cl.ps.add(where, "값 %d가 클래스의 enum에 없다", v)
	}
}

// derive는 사전의 값을 바꾼 파생 사전 <원래 사전>.<대상>을 만든다. 같은 이름이 이미 있으면 내용이 같아야 한다.
func (cl *classifier) derive(src *dictTable, target string, valueMap func(string) (string, bool), where string) *dictTable {
	d := &dictTable{name: src.name + "." + target, targetField: target, caseInsensitive: src.caseInsensitive,
		values: make(map[string]string, len(src.values))}
	for k, v := range src.values {
		mapped, ok := valueMap(v)
		if !ok {
			cl.ps.add(where, "사전 %s 키 %s의 값 %s를 %s로 바꿀 수 없다", src.name, quote(k), quote(v), target)
			return nil
		}
		d.values[k] = mapped
	}
	if prev, dup := cl.derived[d.name]; dup {
		if !prev.equal(d) {
			cl.ps.add(where, "파생 사전 %s가 모듈마다 다르게 만들어진다", d.name)
			return nil
		}
		return prev
	}
	if _, clash := cl.dicts[d.name]; clash {
		cl.ps.add(where, "파생 사전 이름 %s가 콘텐츠 사전과 겹친다", d.name)
		return nil
	}
	cl.derived[d.name] = d
	return d
}

func constRow(target string, v int64) entry {
	return entry{target: target, transform: tConst, from: nil, onUnknown: "keep_raw", value: strconv.FormatInt(v, 10)}
}

func dictRow(target, from, table string) entry {
	return entry{target: target, transform: tDict, from: []string{from}, table: table, onUnknown: "keep_raw"}
}

func sameEnum(a, b map[int64]string) bool {
	if len(a) != len(b) {
		return false
	}
	for k, v := range a {
		if bv, ok := b[k]; !ok || bv != v {
			return false
		}
	}
	return true
}
