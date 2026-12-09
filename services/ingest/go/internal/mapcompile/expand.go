// 펼치기(expand) 블록: 읽기, 검사 E1~E8, 생성 코드와 같은 표(schemagen.Expand) 만들기.
// Java ModuleMapping.readExpand, ExpandRules.check, MappingTable.buildExpands와 같은 규칙이다(spec/journal/expand.md §2).
//
// 사용자 등록 묶음의 매핑도 이 길을 지난다. 상한(schemagen.ExpandMax*)은 적대적 입력 방어다 — 줄 하나가 만드는 레코드
// 수는 이 표의 줄 수로 묶인다(expand.md §5). 넘는 묶음은 읽기 전에 거절한다.

package mapcompile

import (
	"bytes"
	"encoding/json"
	"math"
	"strconv"
	"strings"

	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
)

// metricsCategory·summaryField는 E8 규칙의 이름이다: metrics 카테고리의 레코드는 모두 summary를 가진다(expand.md §3.4).
// 장비가 아니라 카테고리 계약의 규칙이라 ADR-0009(장비 중립)와 부딪히지 않는다.
const (
	metricsCategory = "metrics"
	summaryField    = "summary"
	categoryField   = "category"
)

type setKind int

const (
	setString setKind = iota
	setInteger
	setDecimal
	setBool
)

func (k setKind) String() string {
	return [...]string{"STRING", "INTEGER", "DECIMAL", "BOOL"}[k]
}

// setValue는 rows[].set의 값 하나다. JSON 종류를 남겨 대상 타입과 맞는지 본다(E4) — 문자열 "6"을 정수 필드에 넣는
// 실수를 조용히 넘기지 않는다.
type setValue struct {
	kind setKind
	text string
}

type expandRowDoc struct {
	set  map[string]setValue
	from map[string]string
}

type expandDoc struct {
	dims   []string
	values []string
	rows   []expandRowDoc
}

// readExpand는 expand 블록의 모양(객체·배열·문자열)만 읽는다. 뜻(E1~E8)은 compileExpand가 본다.
func readExpand(raw json.RawMessage, where string, user bool, ps *problems) *expandDoc {
	before := len(ps.list)
	obj, ok := readObject(raw, where, []string{"dimensions", "values", "rows"}, ps)
	if !ok {
		return nil
	}
	e := &expandDoc{
		dims:   readNames(obj["dimensions"], where+" / dimensions", ps),
		values: readNames(obj["values"], where+" / values", ps),
	}
	var rows []json.RawMessage
	if err := json.Unmarshal(orNull(obj["rows"]), &rows); err != nil || rows == nil {
		ps.add(where+" / rows", "배열이어야 한다")
		return nil
	}
	if user && len(rows) > schemagen.ExpandMaxRows {
		// 사용자 묶음은 줄을 하나씩 읽기 전에 막는다(E7은 뒤에서 모든 출처에 다시 본다).
		ps.add(where+" / rows", "E7 줄 %d개가 상한 %d를 넘는다", len(rows), schemagen.ExpandMaxRows)
		return nil
	}
	for i, rr := range rows {
		w := where + " / rows[" + strconv.Itoa(i) + "]"
		ro, ok := readObject(rr, w, []string{"set", "from"}, ps)
		if !ok {
			continue
		}
		var set, from map[string]json.RawMessage
		if json.Unmarshal(orNull(ro["set"]), &set) != nil || json.Unmarshal(orNull(ro["from"]), &from) != nil || set == nil || from == nil {
			ps.add(w, "set·from은 객체여야 한다")
			continue
		}
		row := expandRowDoc{set: map[string]setValue{}, from: map[string]string{}}
		for _, name := range dataKeys(set) {
			v, ok := readSetValue(set[name])
			if !ok {
				ps.add(w+" / set / "+name, "문자열·수·true/false만 쓸 수 있다")
				continue
			}
			row.set[name] = v
		}
		for _, name := range dataKeys(from) {
			var col string
			if json.Unmarshal(from[name], &col) != nil || col == "" {
				ps.add(w+" / from / "+name, "원천 칸 이름(문자열)이어야 한다")
				continue
			}
			row.from[name] = col
		}
		e.rows = append(e.rows, row)
	}
	if len(ps.list) > before || ps.truncated {
		return nil
	}
	return e
}

// readObject는 JSON 객체를 읽고 모르는 키를 거절한다(설명 키 제외). 모르는 키는 오타일 가능성이 커서다 — 조용히
// 무시하면 줄이 빠진다(Java ModuleMapping.checkKeys).
func readObject(raw json.RawMessage, where string, allowed []string, ps *problems) (map[string]json.RawMessage, bool) {
	var obj map[string]json.RawMessage
	if err := json.Unmarshal(raw, &obj); err != nil || obj == nil {
		ps.add(where, "객체여야 한다")
		return nil, false
	}
	ok := true
	for _, k := range dataKeys(obj) {
		if !contains(allowed, k) {
			ps.add(where, "모르는 키 %s. 쓸 수 있는 키: %s", quote(k), strings.Join(allowed, ", "))
			ok = false
		}
	}
	for _, k := range allowed {
		if _, has := obj[k]; !has {
			ps.add(where, "%s가 없다", k)
			ok = false
		}
	}
	return obj, ok
}

func readNames(raw json.RawMessage, where string, ps *problems) []string {
	var names []string
	if err := json.Unmarshal(orNull(raw), &names); err != nil || names == nil {
		ps.add(where, "문자열 배열이어야 한다")
		return nil
	}
	for _, n := range names {
		if n == "" {
			ps.add(where, "빈 이름이 있다")
		}
	}
	return names
}

func readSetValue(raw json.RawMessage) (setValue, bool) {
	raw = bytes.TrimSpace(raw)
	if len(raw) == 0 {
		return setValue{}, false
	}
	switch raw[0] {
	case '"':
		var s string
		if json.Unmarshal(raw, &s) != nil {
			return setValue{}, false
		}
		return setValue{kind: setString, text: s}, true
	case 't', 'f':
		var b bool
		if json.Unmarshal(raw, &b) != nil {
			return setValue{}, false
		}
		return setValue{kind: setBool, text: strconv.FormatBool(b)}, true
	case '{', '[', 'n':
		return setValue{}, false
	}
	var n json.Number
	if json.Unmarshal(raw, &n) != nil {
		return setValue{}, false
	}
	// Jackson isIntegralNumber와 같다: 소수점·지수가 없으면 정수다("6.0"은 정수 필드에 쓰지 못한다).
	if strings.ContainsAny(n.String(), ".eE") {
		return setValue{kind: setDecimal, text: n.String()}, true
	}
	return setValue{kind: setInteger, text: n.String()}, true
}

func orNull(raw json.RawMessage) json.RawMessage {
	if len(raw) == 0 {
		return json.RawMessage("null")
	}
	return raw
}

// checkSummary는 E8이다: metrics 모듈은 summary를 common·category_fields·expand.dimensions 중 한 곳에서 채운다. 펼치기
// 여부와 무관하다("metrics 레코드는 모두", expand.md §3.4).
func (c *compiler) checkSummary(where string, m *mappingDoc, category *categoryDef) {
	if category.name != metricsCategory {
		return
	}
	for _, list := range [][]entry{m.common, m.categoryFields} {
		for i := range list {
			if list[i].target == summaryField {
				return
			}
		}
	}
	if m.expand != nil && contains(m.expand.dims, summaryField) {
		return
	}
	c.ps.add(where, "E8 metrics 모듈은 summary를 채워야 한다(common·category_fields·expand.dimensions 중 한 곳). 합계 행 칸이 없으면 const false를 담는다")
}

// expandTarget은 E1이다: 공통 필드이거나 그 모듈 카테고리의 필드. Journal 헤더 칸과 category는 안 된다 — 줄마다 같아야
// 하는 칸이다.
func (c *compiler) expandTarget(where, name string, category *categoryDef) *modelField {
	f := c.ref.commonByName[name]
	if f == nil {
		f = category.fields[name]
	}
	if f == nil {
		c.ps.add(where, "E1 %s는 공통 필드도 카테고리 %s의 필드도 아니다", quote(name), category.name)
		return nil
	}
	if f.inHeader || name == categoryField {
		c.ps.add(where, "E1 %s는 줄마다 같아야 하는 칸(JournalRecord 헤더·category)이라 펼치기에 쓸 수 없다", quote(name))
		return nil
	}
	return f
}

// compileExpand는 펼치기 블록을 검사(E1~E7, E5 확장)하고 생성 코드와 같은 표를 만든다. 펼치기가 없으면 (nil, true).
// 문제가 있으면 이유를 남기고 false다.
func (c *compiler) compileExpand(where string, src *sourceModule, m *mappingDoc, category *categoryDef,
	cols []schemagen.Column) (*schemagen.Expand, bool) {
	e := m.expand
	if e == nil {
		return nil, true
	}
	where += " / expand"
	before := len(c.ps.list)

	// E7 — 크기부터 본다. 상한을 넘는 콘텐츠는 뒤 검사를 할 필요도 없다.
	within := func(w string, n, max int) bool {
		if n < 1 || n > max {
			c.ps.add(where+" / "+w, "E7 1~%d개여야 한다(%d개)", max, n)
			return false
		}
		return true
	}
	if !within("dimensions", len(e.dims), schemagen.ExpandMaxDims) || !within("values", len(e.values), schemagen.ExpandMaxValues) ||
		!within("rows", len(e.rows), schemagen.ExpandMaxRows) {
		return nil, false
	}

	out := &schemagen.Expand{}
	dims := map[string]*modelField{}
	for _, name := range e.dims {
		f := c.expandTarget(where+" / dimensions", name, category)
		if f == nil {
			continue
		}
		switch f.typ {
		case schemagen.TypeString, schemagen.TypeInt32, schemagen.TypeInt64, schemagen.TypeBool:
		default:
			c.ps.add(where+" / dimensions", "E4 차원 %s의 타입은 고정값으로 담을 수 없다(string·int32·int64·bool만)", quote(name))
			continue
		}
		if dims[name] != nil {
			c.ps.add(where+" / dimensions", "E2 %s가 두 번 나온다", quote(name))
			continue
		}
		dims[name] = f
		out.Dims = append(out.Dims, schemagen.ExpandField{Field: f.id, Name: f.name, Type: f.typ})
	}
	values := map[string]*modelField{}
	for _, name := range e.values {
		f := c.expandTarget(where+" / values", name, category)
		if f == nil {
			continue
		}
		if f.typ != schemagen.TypeInt64 && f.typ != schemagen.TypeDouble {
			c.ps.add(where+" / values", "E3 %s의 타입은 int64 또는 double이어야 한다", quote(name))
			continue
		}
		if values[name] != nil || dims[name] != nil {
			c.ps.add(where+" / values", "E2 %s가 두 번 나온다(dimensions·values)", quote(name))
			continue
		}
		values[name] = f
		out.Values = append(out.Values, schemagen.ExpandField{Field: f.id, Name: f.name, Type: f.typ})
	}
	// E2 — common·category_fields가 이미 채우는 필드를 펼치기가 또 채우면 한 레코드에 같은 field_id가 둘이 된다.
	for _, list := range [][]entry{m.common, m.categoryFields} {
		for i := range list {
			if t := list[i].target; dims[t] != nil || values[t] != nil {
				c.ps.add(where, "E2 %s를 common·category_fields도 채운다", quote(t))
			}
		}
	}
	if len(c.ps.list) > before || c.ps.truncated {
		return nil, false
	}

	// E4·E5·E6 — 줄마다.
	entryCols := m.entryColumns()
	columnRow := map[string]int{}
	combos := map[string]int{}
	for i, row := range e.rows {
		w := where + " / rows[" + strconv.Itoa(i) + "]"
		if !sameKeys(row.set, e.dims) {
			c.ps.add(w, "E4 set의 키가 dimensions와 다르다")
			continue
		}
		if !sameKeys(row.from, e.values) {
			c.ps.add(w, "E4 from의 키가 values와 다르다")
			continue
		}
		r := schemagen.ExpandRow{SetInt: []int64{}, SetString: []string{}, From: []int{}, RawFieldIDs: []schemagen.FieldID{}}
		var combo strings.Builder
		for _, name := range e.dims {
			f, v := dims[name], row.set[name]
			n, s, ok := c.setFor(w+" / set / "+name, f, v)
			if !ok {
				continue
			}
			r.SetInt, r.SetString = append(r.SetInt, n), append(r.SetString, s)
			// E6 비교용 표기: 정수는 값으로(표기가 달라도 같은 값이면 같다), 나머지는 원문으로.
			if f.typ == schemagen.TypeInt32 || f.typ == schemagen.TypeInt64 {
				combo.WriteString(strconv.FormatInt(n, 10))
			} else {
				combo.WriteString(v.text)
			}
			combo.WriteByte(0)
		}
		if prev, dup := combos[combo.String()]; dup {
			c.ps.add(w, "E6 set 조합이 rows[%d]와 같다(같은 양을 두 번 센다)", prev)
		}
		combos[combo.String()] = i
		for _, name := range e.values {
			col := row.from[name]
			idx := src.index(col)
			if idx < 0 {
				c.ps.add(w+" / from / "+name, "E5 원천에 칸 %s가 없다", quote(col))
				continue
			}
			if usedBy, dup := columnRow[col]; dup {
				c.ps.add(w+" / from / "+name, "E5 칸 %s를 rows[%d]도 읽는다(두 번 센다)", quote(col), usedBy)
				continue
			}
			columnRow[col] = i
			if entryCols[col] {
				// 한 칸이 바탕 필드와 펼친 값 두 곳에 들어가면 같은 양이 두 필드로 저장된다.
				c.ps.add(w+" / from / "+name, "E5 칸 %s를 common·category_fields도 읽는다", quote(col))
				continue
			}
			r.From = append(r.From, idx)
			r.RawFieldIDs = append(r.RawFieldIDs, cols[idx].RawFieldID)
		}
		out.Rows = append(out.Rows, r)
	}
	if len(c.ps.list) > before || c.ps.truncated {
		return nil, false
	}
	return out, true
}

// setFor는 E4다: set 값이 대상 타입에 맞는지 보고 표의 값으로 바꾼다(정수·bool은 SetInt, 문자열은 SetString).
func (c *compiler) setFor(where string, f *modelField, v setValue) (int64, string, bool) {
	switch f.typ {
	case schemagen.TypeString:
		if v.kind != setString {
			c.ps.add(where, "E4 문자열 필드에 %s 값 %s", v.kind, quote(v.text))
			return 0, "", false
		}
		if len(f.enum) > 0 && !contains(f.enum, v.text) {
			c.ps.add(where, "E4 값 %s가 %s의 닫힌 목록에 없다", quote(v.text), f.name)
			return 0, "", false
		}
		return 0, v.text, true
	case schemagen.TypeInt32, schemagen.TypeInt64:
		if v.kind != setInteger {
			c.ps.add(where, "E4 정수 필드에 %s 값 %s", v.kind, quote(v.text))
			return 0, "", false
		}
		n, err := strconv.ParseInt(v.text, 10, 64)
		if err != nil || (f.typ == schemagen.TypeInt32 && (n < math.MinInt32 || n > math.MaxInt32)) {
			c.ps.add(where, "E4 값 %s가 %s 범위 밖이다", quote(v.text), f.name)
			return 0, "", false
		}
		return n, "", true
	case schemagen.TypeBool:
		if v.kind != setBool {
			c.ps.add(where, "E4 bool 필드에 %s 값 %s", v.kind, quote(v.text))
			return 0, "", false
		}
		if v.text == "true" {
			return 1, "", true
		}
		return 0, "", true
	}
	c.ps.add(where, "E4 처리하지 않은 차원 타입")
	return 0, "", false
}

func sameKeys[V any](m map[string]V, names []string) bool {
	if len(m) != len(names) {
		return false
	}
	for _, n := range names {
		if _, ok := m[n]; !ok {
			return false
		}
	}
	return true
}
