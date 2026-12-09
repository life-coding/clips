package verify

// S8 계약 검사: IR 원천 attacks(spec/ir/README.md §3.3, sources.json), 콘텐츠 `from`·`ignore_params`
// (spec/content/README.md §4.10·§4.11). 문서·기계가 읽는 목록·레지스트리가 서로 어긋나지 않는지 본다.

import (
	"encoding/json"
	"path/filepath"
	"reflect"
	"strings"
	"testing"
)

type s8Field struct {
	Name      string   `json:"name"`
	Type      string   `json:"type"`
	Collation string   `json:"collation"`
	Enum      []string `json:"enum"`
	Reuse     string   `json:"reuse"`
}

type s8Source struct {
	RecordCategory string   `json:"record_category"`
	Key            []string `json:"key"`
	Time           struct {
		Start string `json:"start"`
		End   string `json:"end"`
	} `json:"time"`
	DefaultSort []struct {
		Field string `json:"field"`
		Order string `json:"order"`
	} `json:"default_sort"`
	AggregationKinds []string  `json:"aggregation_kinds"`
	Fields           []s8Field `json:"fields"`
}

func loadS8Attacks(t *testing.T) s8Source {
	t.Helper()
	var doc struct {
		Version string              `json:"version"`
		Sources map[string]s8Source `json:"sources"`
	}
	if err := json.Unmarshal(readFileT(t, filepath.Join(irDir(), "sources.json")), &doc); err != nil {
		t.Fatal(err)
	}
	if doc.Version != "v0" {
		t.Errorf("sources.json version = %q, want v0", doc.Version)
	}
	src, ok := doc.Sources["attacks"]
	if !ok {
		t.Fatal("sources.json에 attacks가 없다")
	}
	return src
}

// s8ModelField는 레지스트리(공통·카테고리 필드)의 이름 → 타입·collation이다.
type s8ModelField struct{ typ, collation string }

func loadS8Model(t *testing.T) (fields map[string]s8ModelField, aliases map[string]bool) {
	t.Helper()
	type f struct {
		Name      string `json:"name"`
		Type      string `json:"type"`
		Collation string `json:"collation"`
	}
	var common struct {
		Fields []f `json:"fields"`
	}
	if err := json.Unmarshal(readFileT(t, filepath.Join(schemaRoot(), "model", "common-fields.json")), &common); err != nil {
		t.Fatal(err)
	}
	var categories struct {
		Categories []struct {
			Name   string `json:"name"`
			Fields []f    `json:"fields"`
		} `json:"categories"`
	}
	if err := json.Unmarshal(readFileT(t, filepath.Join(schemaRoot(), "model", "categories.json")), &categories); err != nil {
		t.Fatal(err)
	}
	var al struct {
		Aliases map[string]json.RawMessage `json:"aliases"`
	}
	if err := json.Unmarshal(readFileT(t, filepath.Join(schemaRoot(), "model", "aliases.json")), &al); err != nil {
		t.Fatal(err)
	}
	fields = map[string]s8ModelField{}
	for _, x := range common.Fields {
		fields[x.Name] = s8ModelField{x.Type, x.Collation}
	}
	for _, c := range categories.Categories {
		for _, x := range c.Fields {
			fields[x.Name] = s8ModelField{x.Type, x.Collation}
		}
	}
	aliases = map[string]bool{}
	for k := range al.Aliases {
		aliases[k] = true
	}
	return fields, aliases
}

// TestS8SourceEnum은 IR 원천 enum이 records(기본)·attacks이고, 두 루트 스키마가 선택 속성으로 가리키는지 본다.
// 같은 메이저 버전에서는 추가만 허용한다(spec/ir/README.md §9) — 기본값이 records여야 옛 질의의 뜻이 그대로다.
func TestS8SourceEnum(t *testing.T) {
	var common struct {
		Defs map[string]struct {
			Enum    []string `json:"enum"`
			Default string   `json:"default"`
		} `json:"$defs"`
	}
	if err := json.Unmarshal(readFileT(t, filepath.Join(irDir(), "common.schema.json")), &common); err != nil {
		t.Fatal(err)
	}
	src := common.Defs["Source"]
	if !reflect.DeepEqual(src.Enum, []string{"records", "attacks"}) || src.Default != "records" {
		t.Errorf("Source = %v default %q, want [records attacks] default records", src.Enum, src.Default)
	}
	for _, name := range []string{"query.schema.json", "aggregation.schema.json"} {
		var root struct {
			Required   []string                   `json:"required"`
			Properties map[string]json.RawMessage `json:"properties"`
		}
		if err := json.Unmarshal(readFileT(t, filepath.Join(irDir(), name)), &root); err != nil {
			t.Fatal(err)
		}
		p, ok := root.Properties["source"]
		if !ok || !strings.Contains(string(p), "common.schema.json#/$defs/Source") {
			t.Errorf("%s: 루트 source가 common Source를 가리키지 않는다", name)
		}
		for _, r := range root.Required {
			if r == "source" {
				t.Errorf("%s: source는 선택 속성이어야 한다(필수 속성 추가는 금지, §9)", name)
			}
		}
	}
}

// TestS8AttacksFieldsAgreeWithRegistry는 공격 행 필드 이름 규칙(spec/ir/README.md §3.3)을 지킨다:
// 재사용 칸은 레지스트리에 같은 이름·타입으로 있고, 새 칸은 attack_ 접두어이며 레지스트리·별칭에 **없다**.
// 레지스트리가 나중에 같은 이름을 쓰면 한 이름이 원천마다 다른 뜻이 되므로 여기서 걸린다.
func TestS8AttacksFieldsAgreeWithRegistry(t *testing.T) {
	src := loadS8Attacks(t)
	model, aliases := loadS8Model(t)
	names := map[string]s8Field{}
	for _, f := range src.Fields {
		if _, dup := names[f.Name]; dup {
			t.Errorf("필드 %q가 두 번 있다", f.Name)
		}
		names[f.Name] = f
		if f.Reuse != "" {
			if f.Reuse != f.Name {
				t.Errorf("%s: reuse = %q. 재사용 칸은 같은 이름이어야 한다", f.Name, f.Reuse)
			}
			m, ok := model[f.Name]
			if !ok {
				t.Errorf("%s: 재사용 칸인데 레지스트리에 없다", f.Name)
				continue
			}
			if m.typ != f.Type {
				t.Errorf("%s: 타입 %s, 레지스트리는 %s", f.Name, f.Type, m.typ)
			}
			if m.collation != "" && f.Collation != "" && m.collation != f.Collation {
				t.Errorf("%s: collation %s, 레지스트리는 %s", f.Name, f.Collation, m.collation)
			}
			continue
		}
		if !strings.HasPrefix(f.Name, "attack_") {
			t.Errorf("%s: 공격 행에만 있는 칸은 attack_ 접두어를 쓴다", f.Name)
		}
		if _, ok := model[f.Name]; ok {
			t.Errorf("%s: 레지스트리에 같은 이름이 있다 — 원천마다 뜻이 달라진다", f.Name)
		}
		if aliases[f.Name] {
			t.Errorf("%s: 별칭과 겹친다", f.Name)
		}
	}
	for _, k := range append(append([]string{}, src.Key...), src.Time.Start, src.Time.End) {
		if _, ok := names[k]; !ok {
			t.Errorf("키·시간 칸 %q가 fields에 없다", k)
		}
	}
	if names[src.Time.Start].Type != "timestamp" || names[src.Time.End].Type != "timestamp" {
		t.Errorf("시간 칸은 timestamp여야 한다")
	}
	for _, s := range src.DefaultSort {
		if _, ok := names[s.Field]; !ok {
			t.Errorf("기본 정렬 %q가 fields에 없다", s.Field)
		}
	}
	if st := names["attack_state"]; !reflect.DeepEqual(st.Enum, []string{"open", "closed"}) {
		t.Errorf("attack_state enum = %v, want [open closed]", st.Enum)
	}
	// 본 단계 목록은 ddos.attack_phase enum과 같은 순서다(F11 비트 순서와 같다).
	var categories struct {
		Categories []struct {
			Name   string `json:"name"`
			Fields []struct {
				Name string   `json:"name"`
				Enum []string `json:"enum"`
			} `json:"fields"`
		} `json:"categories"`
	}
	if err := json.Unmarshal(readFileT(t, filepath.Join(schemaRoot(), "model", "categories.json")), &categories); err != nil {
		t.Fatal(err)
	}
	var phases []string
	for _, c := range categories.Categories {
		if c.Name != src.RecordCategory {
			continue
		}
		for _, f := range c.Fields {
			if f.Name == "attack_phase" {
				phases = f.Enum
			}
		}
	}
	if len(phases) == 0 || !reflect.DeepEqual(phases, names["attack_phases"].Enum) {
		t.Errorf("attack_phases enum %v != %s.attack_phase enum %v", names["attack_phases"].Enum, src.RecordCategory, phases)
	}
}

// TestS8AttacksAggregationKinds는 공격 원천의 집계 종류가 IR enum의 부분 집합이고 time_series가 없는지 본다(§4 4.13).
func TestS8AttacksAggregationKinds(t *testing.T) {
	src := loadS8Attacks(t)
	var agg struct {
		Defs map[string]struct {
			Properties map[string]struct {
				Enum []string `json:"enum"`
			} `json:"properties"`
		} `json:"$defs"`
	}
	if err := json.Unmarshal(readFileT(t, filepath.Join(irDir(), "aggregation.schema.json")), &agg); err != nil {
		t.Fatal(err)
	}
	all := map[string]bool{}
	for _, k := range agg.Defs["Aggregation"].Properties["kind"].Enum {
		all[k] = true
	}
	for _, k := range src.AggregationKinds {
		if !all[k] {
			t.Errorf("모르는 집계 종류 %q", k)
		}
		if k == "time_series" {
			t.Errorf("attacks는 time_series를 받지 않는다(README §4 4.13)")
		}
	}
}

// TestS8AttacksExamplesUseAttackFields는 source attacks 예제가 sources.json의 이름만 쓰는지 본다(§4 4.12).
// 레코드 예제의 이름 검사(schema/generator IrExampleFieldNamesTest)는 레지스트리를 보므로 attacks 예제를 건너뛴다.
func TestS8AttacksExamplesUseAttackFields(t *testing.T) {
	src := loadS8Attacks(t)
	known := map[string]bool{}
	for _, f := range src.Fields {
		known[f.Name] = true
	}
	paths, err := filepath.Glob(filepath.Join(irDir(), "examples", "*", "*.json"))
	if err != nil {
		t.Fatal(err)
	}
	seen := 0
	for _, path := range paths {
		var doc map[string]any
		if err := json.Unmarshal(readFileT(t, path), &doc); err != nil {
			t.Fatal(err)
		}
		if doc["source"] != "attacks" {
			continue
		}
		seen++
		if dir := filepath.Base(filepath.Dir(path)); dir == "stats" || dir == "search" {
			t.Errorf("%s: 엔진이 아직 attacks를 실행하지 못한다 — pending에 둔다", path)
		}
		results := map[string]bool{"count": true}
		if a, ok := doc["aggregation"].(map[string]any); ok {
			if a["kind"] == "time_series" {
				t.Errorf("%s: attacks에 time_series", path)
			}
			if ms, ok := a["metrics"].([]any); ok {
				for _, m := range ms {
					mm := m.(map[string]any)
					if alias, ok := mm["alias"].(string); ok {
						results[alias] = true
					}
				}
			}
		}
		var walk func(v any)
		walk = func(v any) {
			switch x := v.(type) {
			case map[string]any:
				for k, val := range x {
					switch k {
					case "field":
						if s, ok := val.(string); ok && !known[s] {
							t.Errorf("%s: attacks에 없는 필드 %q", filepath.Base(path), s)
						}
					case "fields":
						for _, it := range val.([]any) {
							if s := it.(string); !known[s] {
								t.Errorf("%s: attacks에 없는 필드 %q", filepath.Base(path), s)
							}
						}
					case "key":
						if s, ok := val.(string); ok && !known[s] && !results[s] {
							t.Errorf("%s: 정렬 키 %q가 필드도 지표 이름도 아니다", filepath.Base(path), s)
						}
					case "$comment":
					default:
						walk(val)
					}
				}
			case []any:
				for _, it := range x {
					walk(it)
				}
			}
		}
		walk(doc)
	}
	if seen < 3 {
		t.Errorf("attacks 예제가 %d개다. 집계 2개(q16·q17)와 검색 1개(q18)가 있어야 한다", seen)
	}
}

// TestS8ReadmeListsAttackFields는 IR README §3.3 표와 content README §4.11이 sources.json의 모든 이름을 적는지 본다.
func TestS8ReadmeListsAttackFields(t *testing.T) {
	src := loadS8Attacks(t)
	ir := string(readFileT(t, filepath.Join(irDir(), "README.md")))
	content := string(readFileT(t, filepath.Join(contentDir(), "README.md")))
	for _, f := range src.Fields {
		if !strings.Contains(ir, "| `"+f.Name+"` |") {
			t.Errorf("spec/ir/README.md §3.3 표에 `%s` 행이 없다", f.Name)
		}
		if !strings.Contains(content, "`"+f.Name+"`") {
			t.Errorf("spec/content/README.md §4.11에 `%s`가 없다", f.Name)
		}
	}
}

// TestS8SchemaShapes는 새 칸의 모양을 스키마가 받고/거절하는지 본다.
func TestS8SchemaShapes(t *testing.T) {
	c := newContentCompiler(t)
	agg, err := c.Compile(schemaID(t, "aggregation.schema.json"))
	if err != nil {
		t.Fatal(err)
	}
	query, err := c.Compile(schemaID(t, "query.schema.json"))
	if err != nil {
		t.Fatal(err)
	}
	widget := compileContent(t, c, "widget.schema.json")
	board := compileContent(t, c, "board.schema.json")

	const tr = `"time_range":{"from":"2026-12-08T00:00:00Z","to":"2026-12-09T00:00:00Z"}`
	irCases := []struct {
		name string
		ok   bool
		doc  string
		sch  string
	}{
		{"집계: source 생략(records)", true, `{"version":"v0",` + tr + `,"aggregation":{"kind":"count"}}`, "agg"},
		{"집계: source records", true, `{"version":"v0","source":"records",` + tr + `,"aggregation":{"kind":"count"}}`, "agg"},
		{"집계: source attacks", true, `{"version":"v0","source":"attacks",` + tr + `,"aggregation":{"kind":"count"}}`, "agg"},
		{"검색: source attacks", true, `{"version":"v0","source":"attacks",` + tr + `}`, "query"},
		{"집계: 모르는 원천", false, `{"version":"v0","source":"entities",` + tr + `,"aggregation":{"kind":"count"}}`, "agg"},
		{"검색: 원천이 객체", false, `{"version":"v0","source":{"kind":"attacks"},` + tr + `}`, "query"},
	}
	for _, tc := range irCases {
		t.Run(tc.name, func(t *testing.T) {
			var doc any
			if err := json.Unmarshal([]byte(tc.doc), &doc); err != nil {
				t.Fatal(err)
			}
			sch := agg
			if tc.sch == "query" {
				sch = query
			}
			if err := sch.Validate(doc); (err == nil) != tc.ok {
				t.Errorf("ok=%v 기대, 결과 err=%v", tc.ok, err)
			}
		})
	}

	widgetBase := func() map[string]any {
		return loadJSON(t, filepath.Join(contentDir(), "examples", "widgets", "fw.allow_deny_trend.json")).(map[string]any)
	}
	wCases := []struct {
		name string
		ok   bool
		from any
	}{
		{"위젯: from attacks", true, "attacks"},
		{"위젯: from records", true, "records"},
		{"위젯: 모르는 from", false, "sessions"},
	}
	for _, tc := range wCases {
		t.Run(tc.name, func(t *testing.T) {
			w := widgetBase()
			w["source"].(map[string]any)["from"] = tc.from
			if err := widget.Validate(w); (err == nil) != tc.ok {
				t.Errorf("ok=%v 기대, 결과 err=%v", tc.ok, err)
			}
		})
	}

	boardBase := func() map[string]any {
		return loadJSON(t, filepath.Join(contentDir(), "examples", "boards", "monitor.firewall.json")).(map[string]any)
	}
	bCases := []struct {
		name   string
		ok     bool
		ignore any
	}{
		{"화면: ignore_params 이름 하나", true, []any{"attack"}},
		{"화면: ignore_params 빈 목록", false, []any{}},
		{"화면: ignore_params 이름 규칙 위반", false, []any{"Attack-ID"}},
		{"화면: ignore_params 중복", false, []any{"ip", "ip"}},
	}
	for _, tc := range bCases {
		t.Run(tc.name, func(t *testing.T) {
			b := boardBase()
			items := b["layout"].(map[string]any)["items"].([]any)
			items[0].(map[string]any)["ignore_params"] = tc.ignore
			if err := board.Validate(b); (err == nil) != tc.ok {
				t.Errorf("ok=%v 기대, 결과 err=%v", tc.ok, err)
			}
		})
	}
}
