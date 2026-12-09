package verify

// S11-IA 계약 검사: 화면 보기(탭·고르개)·옆 패널 화면·위젯 갈래·누르기 동작·개체 사전(spec/content/README.md §4.16~§4.20)과
// IR 목록 필드 규칙(spec/ir/README.md §4 4.15). 모양과 문서·예제끼리의 일치만 본다. 레지스트리가 필요한 뜻 검사(V16~V20)는
// 생성기(schema/generator ContentPack, A 후속)가 본다.

import (
	"encoding/json"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"testing"
)

func s11Example(t *testing.T, dir, id string) map[string]any {
	t.Helper()
	return loadJSON(t, filepath.Join(contentDir(), "examples", dir, id+".json")).(map[string]any)
}

// s11Clone은 JSON 값을 깊게 복사한다(경우마다 예제를 고쳐 쓰므로).
func s11Clone(t *testing.T, v any) map[string]any {
	t.Helper()
	raw, err := json.Marshal(v)
	if err != nil {
		t.Fatal(err)
	}
	var out map[string]any
	if err := json.Unmarshal(raw, &out); err != nil {
		t.Fatal(err)
	}
	return out
}

// TestS11IASchemaShapes는 새 칸의 모양을 스키마가 받고/거절하는지 본다. 각 경우는 예제 하나의 한 곳을 바꾼 것이다.
func TestS11IASchemaShapes(t *testing.T) {
	c := newContentCompiler(t)
	board := compileContent(t, c, "board.schema.json")
	widget := compileContent(t, c, "widget.schema.json")
	constants := compileContent(t, c, "constants.schema.json")

	tabs := s11Example(t, "boards", "monitor.security")
	drawer := s11Example(t, "boards", "entity.ip")
	page := s11Example(t, "boards", "analysis.target")
	views := func(b map[string]any) []any { return b["views"].([]any) }
	view := func(b map[string]any, i int) map[string]any { return views(b)[i].(map[string]any) }

	boardCases := []struct {
		name   string
		base   map[string]any
		mutate func(b map[string]any)
		ok     bool
	}{
		{"tabs 예제는 통과한다", tabs, func(map[string]any) {}, true},
		{"tabs는 selector로 바꿔도 통과한다", tabs, func(b map[string]any) { b["presentation"] = "selector" }, true},
		{"drawer 예제는 통과한다", drawer, func(map[string]any) {}, true},
		{"presentation 없는 v1 화면은 그대로 통과한다", page, func(map[string]any) {}, true},
		{"모르는 presentation", tabs, func(b map[string]any) { b["presentation"] = "accordion" }, false},
		{"tabs인데 views가 없다", tabs, func(b map[string]any) {
			b["layout"] = view(b, 0)["layout"]
			delete(b, "views")
		}, false},
		{"tabs인데 화면 layout도 있다", tabs, func(b map[string]any) { b["layout"] = view(b, 0)["layout"] }, false},
		{"page 화면에 views를 두었다", page, func(b map[string]any) { b["views"] = views(tabs) }, false},
		{"보기가 하나뿐이다", tabs, func(b map[string]any) { b["views"] = views(b)[:1] }, false},
		{"장비 유형 보기에 device_types가 없다", tabs, func(b map[string]any) { delete(view(b, 1), "device_types") }, false},
		{"통합 보기에 device_types가 있다", tabs, func(b map[string]any) { view(b, 0)["device_types"] = []any{"NGFW"} }, false},
		{"보기 ID에 대문자", tabs, func(b map[string]any) { view(b, 1)["id"] = "Firewall" }, false},
		{"보기 group은 integrated·device_type만", tabs, func(b map[string]any) { view(b, 1)["group"] = "any" }, false},
		{"badge에 tone이 없다", tabs, func(b map[string]any) { delete(view(b, 2)["badge"].(map[string]any), "tone") }, false},
		{"badge 새로고침 0은 없다", tabs, func(b map[string]any) { view(b, 2)["badge"].(map[string]any)["refresh_s"] = 0 }, false},
		{"자리 global은 참·거짓", tabs, func(b map[string]any) {
			view(b, 1)["layout"].(map[string]any)["items"].([]any)[0].(map[string]any)["global"] = "yes"
		}, false},
		{"drawer에 메뉴를 두었다", drawer, func(b map[string]any) {
			b["menu"] = map[string]any{"section": "analysis", "order": 50}
		}, false},
		{"drawer에 인자가 없다", drawer, func(b map[string]any) { delete(b, "params") }, false},
		{"drawer 인자가 둘이다", drawer, func(b map[string]any) {
			p := b["params"].([]any)
			second := s11Clone(t, p[0])
			second["name"] = "peer"
			b["params"] = append(p, second)
		}, false},
		{"drawer 인자가 필수가 아니다", drawer, func(b map[string]any) {
			b["params"].([]any)[0].(map[string]any)["required"] = false
		}, false},
		{"drawer에 장비 고르개", drawer, func(b map[string]any) { b["device_selector"] = true }, false},
	}
	for _, tc := range boardCases {
		t.Run("board/"+tc.name, func(t *testing.T) {
			b := s11Clone(t, tc.base)
			tc.mutate(b)
			err := board.Validate(b)
			if tc.ok && err != nil {
				t.Errorf("거절됐다: %v", err)
			}
			if !tc.ok && err == nil {
				t.Errorf("통과했다. 거절해야 한다")
			}
		})
	}

	table := s11Example(t, "widgets", "fw.top_blocked_sources")
	drill := func(w map[string]any) map[string]any { return w["drilldown"].(map[string]any) }
	widgetCases := []struct {
		name   string
		mutate func(w map[string]any)
		ok     bool
	}{
		{"actions 예제는 통과한다", func(map[string]any) {}, true},
		{"actions 없는 옛 드릴다운도 통과한다", func(w map[string]any) {
			delete(drill(w), "actions")
			delete(drill(w), "default")
		}, true},
		{"group 꼬리표 셋", func(w map[string]any) { w["group"] = "any" }, true},
		{"모르는 group", func(w map[string]any) { w["group"] = "firewall" }, false},
		{"모르는 동작 종류 (새 탭은 종류가 아니다)", func(w map[string]any) {
			drill(w)["actions"] = []any{map[string]any{"kind": "new_tab"}}
		}, false},
		{"navigate가 아니라 open이다", func(w map[string]any) {
			drill(w)["actions"] = []any{map[string]any{"kind": "navigate"}}
		}, false},
		{"모르는 기본 동작", func(w map[string]any) { drill(w)["default"] = "drill" }, false},
		{"peek에 columns", func(w map[string]any) {
			drill(w)["actions"] = []any{map[string]any{"kind": "peek", "columns": []any{"src_ip"}}}
		}, false},
		{"filter에 entity", func(w map[string]any) {
			drill(w)["actions"] = []any{map[string]any{"kind": "filter", "entity": "ip"}}
		}, false},
		{"time_zoom에 columns", func(w map[string]any) {
			drill(w)["actions"] = []any{map[string]any{"kind": "time_zoom", "columns": []any{"src_ip"}}}
		}, false},
		{"빈 동작 목록", func(w map[string]any) { drill(w)["actions"] = []any{} }, false},
		{"이동 대상은 여전히 필수(open·search의 목적지)", func(w map[string]any) { delete(drill(w), "target") }, false},
		{"대상 보기 ID", func(w map[string]any) {
			drill(w)["target"] = map[string]any{"board": "monitor.security", "view": "firewall"}
		}, true},
		{"대상 보기 ID 모양", func(w map[string]any) {
			drill(w)["target"] = map[string]any{"board": "monitor.security", "view": "Fire wall"}
		}, false},
		{"내장 화면 대상에는 view가 없다", func(w map[string]any) {
			drill(w)["target"] = map[string]any{"screen": "search", "view": "firewall"}
		}, false},
	}
	for _, tc := range widgetCases {
		t.Run("widget/"+tc.name, func(t *testing.T) {
			w := s11Clone(t, table)
			tc.mutate(w)
			err := widget.Validate(w)
			if tc.ok && err != nil {
				t.Errorf("거절됐다: %v", err)
			}
			if !tc.ok && err == nil {
				t.Errorf("통과했다. 거절해야 한다")
			}
		})
	}

	consts := loadJSON(t, filepath.Join(contentDir(), "examples", "constants.json")).(map[string]any)
	ent := func(c map[string]any) map[string]any {
		return c["entities"].(map[string]any)["ip"].(map[string]any)
	}
	constCases := []struct {
		name   string
		mutate func(c map[string]any)
	}{
		{"개체에 drawer가 없다", func(c map[string]any) { delete(ent(c), "drawer") }},
		{"개체 종류 이름에 대문자", func(c map[string]any) {
			c["entities"].(map[string]any)["IP"] = ent(c)
		}},
		{"개체 타입이 IR 리터럴 타입이 아니다", func(c map[string]any) { ent(c)["type"] = "ipv4" }},
		{"개체 필드가 비었다", func(c map[string]any) { ent(c)["fields"] = []any{} }},
	}
	if err := constants.Validate(consts); err != nil {
		t.Errorf("constants 예제가 거절됐다: %v", err)
	}
	for _, tc := range constCases {
		t.Run("constants/"+tc.name, func(t *testing.T) {
			c := s11Clone(t, consts)
			tc.mutate(c)
			if err := constants.Validate(c); err == nil {
				t.Errorf("통과했다. 거절해야 한다")
			}
		})
	}
}

// TestS11IAExamplesAgree는 예제끼리 README §4.16~§4.19 규칙(생성기 V16·V18·V19의 견본)을 지키는지 본다:
// 통합 보기 하나가 맨 앞, 보기 ID·순서 유일, 보기 유형 ⊆ 화면 유형, badge 위젯은 stat, 동작 종류는 위젯마다 하나,
// default는 actions 안, 개체 사전의 화면은 presentation·인자가 맞고, routes의 보기가 대상 화면에 있다.
func TestS11IAExamplesAgree(t *testing.T) {
	root := filepath.Join(contentDir(), "examples")
	boards := map[string]map[string]any{}
	paths, _ := filepath.Glob(filepath.Join(root, "boards", "*.json"))
	for _, p := range paths {
		b := loadJSON(t, p).(map[string]any)
		boards[b["id"].(string)] = b
	}
	widgets := map[string]map[string]any{}
	paths, _ = filepath.Glob(filepath.Join(root, "widgets", "*.json"))
	for _, p := range paths {
		w := loadJSON(t, p).(map[string]any)
		widgets[w["id"].(string)] = w
	}

	seen := map[string]bool{}
	for id, b := range boards {
		pres, _ := b["presentation"].(string)
		seen[pres] = true
		if pres != "tabs" && pres != "selector" {
			continue
		}
		boardTypes := map[string]bool{}
		for _, d := range asSlice(b["device_types"]) {
			boardTypes[d.(string)] = true
		}
		ids, orders := map[string]bool{}, map[float64]bool{}
		integrated, minOrder, integratedOrder := 0, 1e9, -1.0
		for _, v := range asSlice(b["views"]) {
			view := v.(map[string]any)
			vid, order := view["id"].(string), s11Num(t, view["order"])
			if ids[vid] || orders[order] {
				t.Errorf("%s: 보기 ID·순서가 겹친다: %s/%v", id, vid, order)
			}
			ids[vid], orders[order] = true, true
			if order < minOrder {
				minOrder = order
			}
			if view["group"] == "integrated" {
				integrated++
				integratedOrder = order
			}
			for _, d := range asSlice(view["device_types"]) {
				if len(boardTypes) > 0 && !boardTypes[d.(string)] {
					t.Errorf("%s/%s: 보기 유형 %v가 화면 device_types에 없다", id, vid, d)
				}
			}
			if badge, ok := view["badge"].(map[string]any); ok {
				w := widgets[badge["widget"].(string)]
				if w == nil || w["viz"].(map[string]any)["kind"] != "stat" {
					t.Errorf("%s/%s: badge 위젯 %v가 없거나 stat이 아니다", id, vid, badge["widget"])
				}
			}
			for _, it := range asSlice(view["layout"].(map[string]any)["items"]) {
				wid := it.(map[string]any)["widget"].(string)
				w := widgets[wid]
				if w == nil {
					t.Errorf("%s/%s: 없는 위젯 %s", id, vid, wid)
					continue
				}
				// V17 견본: 통합 위젯은 장비 유형 보기에 global로만 놓인다.
				if w["group"] == "integrated" && view["group"] == "device_type" && it.(map[string]any)["global"] != true {
					t.Errorf("%s/%s: 통합 위젯 %s를 유형 보기에 global 없이 두었다(README §4.17)", id, vid, wid)
				}
			}
		}
		if integrated != 1 || integratedOrder != minOrder {
			t.Errorf("%s: 통합 보기가 하나이고 맨 앞이어야 한다(통합 %d개, 순서 %v, 최소 %v)", id, integrated, integratedOrder, minOrder)
		}
	}
	for _, want := range []string{"tabs", "selector", "drawer"} {
		if !seen[want] {
			t.Errorf("presentation %q 예제 화면이 없다", want)
		}
	}

	for id, w := range widgets {
		d, ok := w["drilldown"].(map[string]any)
		if !ok {
			continue
		}
		kinds := map[string]bool{}
		for _, a := range asSlice(d["actions"]) {
			k := a.(map[string]any)["kind"].(string)
			if kinds[k] {
				t.Errorf("%s: 동작 %s가 두 번 있다(README §4.18)", id, k)
			}
			kinds[k] = true
		}
		if def, ok := d["default"].(string); ok && len(kinds) > 0 && !kinds[def] {
			t.Errorf("%s: default %s가 actions에 없다", id, def)
		}
		if routes, ok := d["routes"].(map[string]any); ok {
			for _, cs := range asSlice(routes["cases"]) {
				tgt := cs.(map[string]any)["target"].(map[string]any)
				view, ok := tgt["view"].(string)
				if !ok {
					continue
				}
				b := boards[tgt["board"].(string)]
				found := false
				for _, v := range asSlice(b["views"]) {
					found = found || v.(map[string]any)["id"] == view
				}
				if !found {
					t.Errorf("%s: routes 대상 보기 %s/%s가 없다", id, tgt["board"], view)
				}
			}
		}
	}

	consts := loadJSON(t, filepath.Join(root, "constants.json")).(map[string]any)
	fieldOwner := map[string]string{}
	for kind, e := range consts["entities"].(map[string]any) {
		ent := e.(map[string]any)
		for _, f := range asSlice(ent["fields"]) {
			if other, dup := fieldOwner[f.(string)]; dup {
				t.Errorf("필드 %s가 개체 %s·%s 둘에 있다(V19)", f, other, kind)
			}
			fieldOwner[f.(string)] = kind
		}
		for key, want := range map[string]string{"drawer": "drawer", "page": "page"} {
			bid, ok := ent[key].(string)
			if !ok {
				continue
			}
			b := boards[bid]
			if b == nil {
				t.Errorf("개체 %s: %s 화면 %s가 없다", kind, key, bid)
				continue
			}
			pres, _ := b["presentation"].(string)
			if pres == "" {
				pres = "page"
			}
			if pres != want {
				t.Errorf("개체 %s: %s 화면 %s의 presentation = %s", kind, key, bid, pres)
			}
			params := asSlice(b["params"])
			if len(params) != 1 || params[0].(map[string]any)["type"] != ent["type"] || params[0].(map[string]any)["required"] != true {
				t.Errorf("개체 %s: 화면 %s는 %s 타입 필수 인자 하나를 받아야 한다", kind, bid, ent["type"])
			}
		}
	}
}

// s11Num은 loadJSON(UseNumber)이 읽은 수를 float64로 바꾼다.
func s11Num(t *testing.T, v any) float64 {
	t.Helper()
	switch x := v.(type) {
	case json.Number:
		f, err := x.Float64()
		if err != nil {
			t.Fatal(err)
		}
		return f
	case float64:
		return x
	}
	t.Fatalf("수가 아니다: %v", v)
	return 0
}

func asSlice(v any) []any {
	s, _ := v.([]any)
	return s
}

// s11ListFields는 목록 타입 필드 이름이다: 레코드는 schema field-index의 타입에 `[]`가 있는 것, 원천 attacks는 sources.json.
func s11ListFields(t *testing.T) (records map[string]bool, attacks map[string]bool) {
	t.Helper()
	var index struct {
		Fields []struct {
			Name  string   `json:"name"`
			Types []string `json:"types"`
		} `json:"names"`
	}
	if err := json.Unmarshal(readFileT(t, filepath.Join(schemaRoot(), "model", "field-index.json")), &index); err != nil {
		t.Fatal(err)
	}
	records = map[string]bool{}
	for _, f := range index.Fields {
		for _, ty := range f.Types {
			if strings.HasSuffix(ty, "[]") {
				records[f.Name] = true
			}
		}
	}
	if len(records) == 0 {
		t.Fatal("field-index에 목록 필드가 하나도 없다 — 검사가 비었다")
	}
	var doc struct {
		Sources map[string]struct {
			Fields []struct {
				Name       string `json:"name"`
				Type       string `json:"type"`
				FilterOnly bool   `json:"filter_only"`
			} `json:"fields"`
		} `json:"sources"`
	}
	if err := json.Unmarshal(readFileT(t, filepath.Join(irDir(), "sources.json")), &doc); err != nil {
		t.Fatal(err)
	}
	attacks = map[string]bool{}
	for name, src := range doc.Sources {
		for _, f := range src.Fields {
			list := strings.HasSuffix(f.Type, "[]")
			if list != f.FilterOnly {
				t.Errorf("sources.json %s.%s: 타입 %s인데 filter_only = %v — 목록 타입 ⇔ filter_only(README §4 4.15)", name, f.Name, f.Type, f.FilterOnly)
			}
			if f.FilterOnly && name == "attacks" {
				attacks[f.Name] = true
			}
		}
	}
	if !attacks["attack_phases"] {
		t.Error("attacks.attack_phases가 filter_only가 아니다")
	}
	return records, attacks
}

// s11Uses는 IR 질의(또는 콘텐츠 위젯의 source) 하나에서 차원·정렬 키·지표 필드로 쓴 이름을 모은다(README §4 4.15의 대상).
func s11Uses(q map[string]any) []string {
	var out []string
	add := func(v any) {
		if s, ok := v.(string); ok {
			out = append(out, s)
		}
	}
	if agg, ok := q["aggregation"].(map[string]any); ok {
		add(agg["field"]) // top_n
		for _, f := range asSlice(agg["fields"]) {
			add(f)
		}
		for _, f := range asSlice(agg["group_by"]) {
			add(f)
		}
		for _, m := range asSlice(agg["metrics"]) {
			add(m.(map[string]any)["field"])
		}
	}
	for _, s := range asSlice(q["sort"]) {
		add(s.(map[string]any)["field"])
	}
	return out
}

// TestS11IAListFieldsFilterOnly는 IR 4.15(목록 필드는 필터에만)를 지금의 질의가 지키는지 본다: IR 예제, 콘텐츠 예제·실제 위젯,
// 검색 프리셋의 히스토그램 분할(= 차원). 4.15를 "쓰는 곳이 없어 v0 그대로"로 둔 근거(README §4 4.15 "버전")를 지킨다.
func TestS11IAListFieldsFilterOnly(t *testing.T) {
	records, attacks := s11ListFields(t)
	check := func(where string, q map[string]any) {
		lists := records
		if q["source"] == "attacks" || q["from"] == "attacks" {
			lists = attacks
		}
		for _, name := range s11Uses(q) {
			if lists[name] {
				t.Errorf("%s: 목록 필드 %s를 차원·정렬·지표로 쓴다(spec/ir/README.md §4 4.15)", where, name)
			}
		}
	}
	irPaths, _ := filepath.Glob(filepath.Join(irDir(), "examples", "*", "*.json"))
	if len(irPaths) == 0 {
		t.Fatal("IR 예제가 없다")
	}
	for _, p := range irPaths {
		check(p, loadJSON(t, p).(map[string]any))
	}
	var widgetPaths []string
	for _, dir := range []string{filepath.Join(contentDir(), "examples"), schemaContentDir()} {
		ps, _ := filepath.Glob(filepath.Join(dir, "widgets", "*.json"))
		widgetPaths = append(widgetPaths, ps...)
	}
	for _, p := range widgetPaths {
		w := loadJSON(t, p).(map[string]any)
		if src, ok := w["source"].(map[string]any); ok {
			check(p, src)
		}
	}
	presets := filepath.Join(schemaRoot(), "presets", "search-presets.json")
	if _, err := os.Stat(presets); err == nil {
		var splits []string
		var walk func(v any)
		walk = func(v any) {
			switch x := v.(type) {
			case map[string]any:
				keys := make([]string, 0, len(x))
				for k := range x {
					keys = append(keys, k)
				}
				sort.Strings(keys)
				for _, k := range keys {
					if s, ok := x[k].(string); ok && k == "histogram_split" {
						splits = append(splits, s)
					}
					walk(x[k])
				}
			case []any:
				for _, e := range x {
					walk(e)
				}
			}
		}
		walk(loadJSON(t, presets))
		for _, s := range splits {
			if records[s] {
				t.Errorf("검색 프리셋 histogram_split %s는 목록 필드다(4.15)", s)
			}
		}
	}
}

// TestS11IAContentAPI는 펼친 응답(content.yaml)이 S11-IA 칸을 **선택 속성으로** 담는지 본다. 필수로 두면 H16 전 server의
// 응답(ContentApiTest가 이 파일로 대조한다)이 깨진다.
func TestS11IAContentAPI(t *testing.T) {
	raw, err := os.ReadFile(filepath.Join(openapiDir(), "content.yaml"))
	if err != nil {
		t.Fatal(err)
	}
	text := string(raw)
	for _, want := range []string{
		"/api/v1/content/entities:", "    BoardView:", "    ViewBadge:", "    FilterField:", "    WidgetInteraction:",
		"    WidgetAction:", "    Presentation:", "    Entity:",
	} {
		if !strings.Contains(text, want) {
			t.Errorf("content.yaml에 %q가 없다", want)
		}
	}
	// 옛 필수 목록이 그대로다(새 칸은 선택).
	for _, want := range []string{
		"required: [pack_version, id, spec_ref, title, description, menu, device_types, enabled, disabled_reason,\n                 device_selector, time, refresh_s, params, layout, widgets]",
		"required: [widget, x, y, w, h, refresh_s]",
		"required: [id, spec_ref, title, question, basis, availability, source, viz, drilldown]",
		"required: [id, title, description, menu, device_types, enabled, disabled_reason]",
	} {
		if !strings.Contains(text, want) {
			t.Errorf("content.yaml의 옛 필수 목록이 바뀌었다(새 칸은 선택이어야 한다): %q", want)
		}
	}
	// 동작 종류는 콘텐츠 형식(widget.schema.json ActionKind)과 같다.
	var w struct {
		Defs map[string]struct {
			Enum []string `json:"enum"`
		} `json:"$defs"`
	}
	if err := json.Unmarshal(readFileT(t, filepath.Join(contentDir(), "widget.schema.json")), &w); err != nil {
		t.Fatal(err)
	}
	want := "enum: [" + strings.Join(w.Defs["ActionKind"].Enum, ", ") + "]"
	if len(w.Defs["ActionKind"].Enum) == 0 || !strings.Contains(text, want) {
		t.Errorf("content.yaml WidgetAction.kind가 widget.schema.json ActionKind(%s)와 다르다", want)
	}
}
