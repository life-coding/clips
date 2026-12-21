package verify

// 콘텐츠 팩 형식 검사 (작업 S6, spec/content/README.md).
//
// 여기서는 **모양**만 본다: 예제와 schema/content/의 실제 콘텐츠 파일이 JSON Schema(IR 포함)를
// 통과하는가. 필드 이름·결과 칸·드릴다운 대상이 실제로 있는지(뜻 검사)는 스키마 레지스트리를
// 아는 생성기(schema/generator ContentPack)가 본다 — README §5의 V1~V15(V14·V15는 A 후속).

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/santhosh-tekuri/jsonschema/v6"
)

// spec/content의 스키마 파일.
var contentSchemaFiles = []string{
	"common.schema.json",
	"widget.schema.json",
	"board.schema.json",
	"constants.schema.json",
	// S24: 알람 룰(docs/spec/alerting.md §4.4.2 — 기본 알람은 콘텐츠다, AN-K3)
	"alert-rule.schema.json",
}

// 콘텐츠 디렉터리 안의 자리 -> 그 파일을 검증할 스키마. 예제(spec/content/examples)와
// 실제 콘텐츠(schema/content)가 같은 배치를 쓴다.
var contentLayout = []struct {
	glob, schema string
}{
	{"constants.json", "constants.schema.json"},
	{filepath.Join("widgets", "*.json"), "widget.schema.json"},
	{filepath.Join("boards", "*.json"), "board.schema.json"},
	{filepath.Join("alerts", "*.json"), "alert-rule.schema.json"},
}

func contentDir() string { return filepath.Join(specRoot(), "content") }

// schemaContentDir는 실제 콘텐츠(A13이 쓴다) 자리다. 아직 없을 수 있다.
func schemaContentDir() string { return filepath.Join(filepath.Dir(specRoot()), "schema", "content") }

// newContentCompiler는 IR 스키마와 콘텐츠 스키마를 각자의 $id로 등록한 컴파일러를 만든다.
// 콘텐츠 스키마는 IR을 $id로 가리키므로 두 묶음을 한 컴파일러에 넣는다. 네트워크로 나가지 않는다.
func newContentCompiler(t *testing.T) *jsonschema.Compiler {
	t.Helper()
	c := newIRCompiler(t)
	for _, name := range contentSchemaFiles {
		doc := loadJSON(t, filepath.Join(contentDir(), name))
		obj, ok := doc.(map[string]any)
		if !ok {
			t.Fatalf("%s: 최상위가 객체가 아니다", name)
		}
		id, _ := obj["$id"].(string)
		if path2base(id) != name {
			t.Fatalf("%s: $id의 파일 이름이 다르다: %q", name, id)
		}
		if err := c.AddResource(id, doc); err != nil {
			t.Fatalf("%s: 등록 실패: %v", name, err)
		}
	}
	return c
}

func compileContent(t *testing.T, c *jsonschema.Compiler, name string) *jsonschema.Schema {
	t.Helper()
	obj := loadJSON(t, filepath.Join(contentDir(), name)).(map[string]any)
	sch, err := c.Compile(obj["$id"].(string))
	if err != nil {
		t.Fatalf("%s: 컴파일 실패:\n%v", name, err)
	}
	return sch
}

// TestContentSchemasCompile은 콘텐츠 스키마 네 개가 draft 2020-12로 컴파일되고 IR $ref가 풀리는지 본다.
func TestContentSchemasCompile(t *testing.T) {
	c := newContentCompiler(t)
	for _, name := range contentSchemaFiles {
		compileContent(t, c, name)
	}
}

// validateContentTree는 콘텐츠 디렉터리 하나의 파일을 모두 검증하고 검증한 파일 수를 돌려준다.
// 위젯·화면 파일은 이름이 `<id>.json`이어야 한다(README §5 V1 — 생성기도 보지만 모양 검사에서 먼저 잡는다).
func validateContentTree(t *testing.T, c *jsonschema.Compiler, root string) int {
	t.Helper()
	total := 0
	for _, entry := range contentLayout {
		sch := compileContent(t, c, entry.schema)
		paths, err := filepath.Glob(filepath.Join(root, entry.glob))
		if err != nil {
			t.Fatalf("%s: glob 실패: %v", entry.glob, err)
		}
		for _, path := range paths {
			rel, _ := filepath.Rel(filepath.Dir(specRoot()), path)
			t.Run(filepath.ToSlash(rel), func(t *testing.T) {
				inst := loadJSON(t, path)
				if err := sch.Validate(inst); err != nil {
					t.Fatalf("%s를 통과하지 못한다:\n%v", entry.schema, err)
				}
				if entry.schema == "constants.schema.json" {
					return
				}
				id, _ := inst.(map[string]any)["id"].(string)
				if want := id + ".json"; filepath.Base(path) != want {
					t.Errorf("파일 이름이 id와 다르다: %s, 기대 %s", filepath.Base(path), want)
				}
			})
			total++
		}
	}
	return total
}

// TestContentExamplesValidate는 spec/content/examples의 예제가 스키마를 통과하는지 본다.
// 예제는 위젯 원천 세 종류와 그리는 법 여러 개를 덮어야 한다 — H14·J14가 예제로 구현을 시험한다.
func TestContentExamplesValidate(t *testing.T) {
	c := newContentCompiler(t)
	root := filepath.Join(contentDir(), "examples")
	if n := validateContentTree(t, c, root); n < 10 {
		t.Errorf("예제가 %d개다. 상수 + 위젯 + 화면 10개 이상이어야 한다", n)
	}

	sources := map[string]bool{}
	vizs := map[string]bool{}
	paths, _ := filepath.Glob(filepath.Join(root, "widgets", "*.json"))
	for _, p := range paths {
		var w struct {
			Source struct{ Kind string } `json:"source"`
			Viz    struct{ Kind string } `json:"viz"`
		}
		raw, err := os.ReadFile(p)
		if err != nil {
			t.Fatalf("%s: %v", p, err)
		}
		if err := json.Unmarshal(raw, &w); err != nil {
			t.Fatalf("%s: %v", p, err)
		}
		sources[w.Source.Kind] = true
		vizs[w.Viz.Kind] = true
	}
	for _, k := range []string{"stats", "search", "device_status"} {
		if !sources[k] {
			t.Errorf("원천 %q를 쓰는 예제 위젯이 없다", k)
		}
	}
	for _, k := range []string{"stat", "line", "stacked_bar", "top_table", "matrix", "list"} {
		if !vizs[k] {
			t.Errorf("그리는 법 %q를 쓰는 예제 위젯이 없다", k)
		}
	}
}

// TestContentFilesValidate는 schema/content의 실제 콘텐츠(A13)가 스키마를 통과하는지 본다.
// 디렉터리가 아직 없으면(A13 전) 건너뛴다 — 형식이 콘텐츠보다 먼저 들어가기 때문이다.
func TestContentFilesValidate(t *testing.T) {
	if _, err := os.Stat(schemaContentDir()); os.IsNotExist(err) {
		t.Skip("schema/content가 아직 없다(A13 전)")
	}
	validateContentTree(t, newContentCompiler(t), schemaContentDir())
}

// TestContentRejects는 형식이 막아야 하는 것을 막는지 본다. 각 경우는 예제 위젯 하나를 고친 것이다.
func TestContentRejects(t *testing.T) {
	c := newContentCompiler(t)
	widget := compileContent(t, c, "widget.schema.json")
	board := compileContent(t, c, "board.schema.json")

	base := func() map[string]any {
		return loadJSON(t, filepath.Join(contentDir(), "examples", "widgets", "fw.allow_deny_trend.json")).(map[string]any)
	}
	source := func(w map[string]any) map[string]any { return w["source"].(map[string]any) }

	cases := []struct {
		name   string
		mutate func(w map[string]any)
	}{
		{"기간은 화면이 정한다 — 위젯 질의에 time_range를 두지 않는다", func(w map[string]any) {
			source(w)["time_range"] = map[string]any{"from": "2026-12-01T00:00:00Z", "to": "2026-12-02T00:00:00Z"}
		}},
		{"테넌트는 실행 계층이 주입한다 — 질의에 tenant_id를 두지 않는다(SC-N6)", func(w map[string]any) {
			source(w)["tenant_id"] = 0
		}},
		{"IR이 아닌 집계 종류", func(w map[string]any) {
			source(w)["aggregation"] = map[string]any{"kind": "percentile", "field": "bytes"}
		}},
		{"IR 필터 노드 모양이 틀렸다", func(w map[string]any) {
			source(w)["filter"] = []any{map[string]any{"op": "eq", "field": "action", "value": "deny"}}
		}},
		{"상수 참조와 IR 노드를 한 항목에 섞었다", func(w map[string]any) {
			source(w)["filter"] = []any{map[string]any{"const_ref": "high_severity", "op": "exists", "field": "severity"}}
		}},
		{"모르는 원천 종류", func(w map[string]any) {
			w["source"] = map[string]any{"kind": "sql", "query": "select 1"}
		}},
		{"목록 밖의 그리는 법", func(w map[string]any) {
			w["viz"] = map[string]any{"kind": "geo", "value": map[string]any{"column": "count"}}
		}},
		{"새로고침 1~4초는 없다", func(w map[string]any) { w["refresh_s"] = 3 }},
		{"모르는 내장 화면으로 드릴다운", func(w map[string]any) {
			w["drilldown"] = map[string]any{"target": map[string]any{"screen": "report.weekly"}}
		}},
		{"위젯 ID에 대문자", func(w map[string]any) { w["id"] = "FW.allow" }},
		{"장비 유형은 이름으로 쓴다(코드 아님)", func(w map[string]any) {
			w["scope"] = map[string]any{"device_type": 1}
		}},
	}
	// row_filter(README §4.9)는 표·목록 위젯에만 있다. 거절 사례는 순위 표 예제를 고친다.
	table := func() map[string]any {
		return loadJSON(t, filepath.Join(contentDir(), "examples", "widgets", "fw.top_blocked_sources.json")).(map[string]any)
	}
	viz := func(w map[string]any) map[string]any { return w["viz"].(map[string]any) }
	tableCases := []struct {
		name   string
		mutate func(w map[string]any)
	}{
		{"row_filter에 equals와 in을 함께 쓸 수 없다", func(w map[string]any) {
			viz(w)["row_filter"] = map[string]any{"column": "src_country", "equals": "KR", "in": []any{"US"}}
		}},
		{"row_filter에 equals도 in도 없다", func(w map[string]any) {
			viz(w)["row_filter"] = map[string]any{"column": "src_country"}
		}},
		{"row_filter in이 비었다", func(w map[string]any) {
			viz(w)["row_filter"] = map[string]any{"column": "src_country", "in": []any{}}
		}},
		{"row_filter 값은 문자열·수만", func(w map[string]any) {
			viz(w)["row_filter"] = map[string]any{"column": "src_country", "equals": map[string]any{"type": "string"}}
		}},
		{"row_filter는 막대 그리는 법에 없다", func(w map[string]any) {
			w["viz"] = map[string]any{"kind": "bar", "category": "src_ip", "value": map[string]any{"column": "count"},
				"row_filter": map[string]any{"column": "src_ip", "equals": "10.0.0.1"}}
		}},
	}
	for _, tc := range tableCases {
		t.Run(tc.name, func(t *testing.T) {
			w := table()
			tc.mutate(w)
			if err := widget.Validate(w); err == nil {
				t.Errorf("통과했다. 거절해야 한다")
			}
		})
	}
	t.Run("row_filter 바른 모양은 통과한다", func(t *testing.T) {
		for _, rf := range []map[string]any{
			{"column": "src_country", "equals": "KR"},
			{"column": "count", "in": []any{1, 2}},
		} {
			w := table()
			viz(w)["row_filter"] = rf
			if err := widget.Validate(w); err != nil {
				t.Errorf("%v: 거절됐다: %v", rf, err)
			}
		}
	})

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			w := base()
			tc.mutate(w)
			if err := widget.Validate(w); err == nil {
				t.Errorf("통과했다. 거절해야 한다")
			}
		})
	}

	boardBase := func() map[string]any {
		return loadJSON(t, filepath.Join(contentDir(), "examples", "boards", "monitor.firewall.json")).(map[string]any)
	}
	boardCases := []struct {
		name   string
		mutate func(b map[string]any)
	}{
		{"격자는 12칸", func(b map[string]any) { b["layout"].(map[string]any)["columns"] = 24 }},
		{"모르는 메뉴 구역", func(b map[string]any) {
			b["menu"] = map[string]any{"section": "search", "order": 1}
		}},
		{"기간 단위는 m·h·d", func(b map[string]any) {
			b["time"] = map[string]any{"default_range": "3600s"}
		}},
		{"배치 칸이 격자 밖", func(b map[string]any) {
			b["layout"].(map[string]any)["items"] = []any{map[string]any{"widget": "fw.zone_flows", "x": 12, "y": 0, "w": 1, "h": 1}}
		}},
	}
	for _, tc := range boardCases {
		t.Run(tc.name, func(t *testing.T) {
			b := boardBase()
			tc.mutate(b)
			if err := board.Validate(b); err == nil {
				t.Errorf("통과했다. 거절해야 한다")
			}
		})
	}
}

// TestContentSchemasHaveNoProductName은 콘텐츠 형식의 키·값 이름에 제품명이 없는지 본다(ADR-0008).
// $id 네임스페이스(clipsplatform.dev)는 임시값이라 뺀다(AGENTS.md §2).
func TestContentSchemasHaveNoProductName(t *testing.T) {
	for _, name := range contentSchemaFiles {
		raw, err := os.ReadFile(filepath.Join(contentDir(), name))
		if err != nil {
			t.Fatalf("%s: %v", name, err)
		}
		text := strings.ReplaceAll(strings.ToLower(string(raw)), "clipsplatform.dev", "")
		if strings.Contains(text, "clips") {
			t.Errorf("%s: 제품명 clips가 들어 있다 (ADR-0008)", name)
		}
	}
}

// TestContentAPIHasNoWidgetExecutionPath는 S6 결정(README §6, SC-D6)을 지킨다: 콘텐츠 API는 정의만 내주고
// 위젯 데이터를 실행하지 않는다. 실행 경로를 두면 stats/query의 권한·상한·측정을 두 번 구현하게 된다.
func TestContentAPIHasNoWidgetExecutionPath(t *testing.T) {
	model := buildDoc(t, "content.yaml")
	if model == nil {
		return
	}
	for p, item := range model.Model.Paths.PathItems.FromOldest() {
		if !strings.HasPrefix(p, "/api/v1/content/") && p != "/api/v1/content" {
			t.Errorf("content.yaml에 콘텐츠 밖 경로가 있다: %s", p)
		}
		if strings.Contains(p, "/data") || item.Post != nil || item.Put != nil || item.Delete != nil || item.Patch != nil {
			t.Errorf("%s: 콘텐츠 API는 조회(GET)만 둔다 — 위젯 데이터는 화면이 stats/query 등을 직접 부른다(SC-D6)", p)
		}
		if item.Get != nil && item.Get.Extensions != nil {
			if _, ok := item.Get.Extensions.Get("x-permission"); !ok {
				t.Errorf("%s: x-permission 제안이 없다", p)
			}
		}
	}
}

// TestContentAPIJSONSchemaRefsExist는 content.yaml의 x-json-schema가 가리키는 파일·$defs가 실제로 있는지 본다.
// OpenAPI 파서는 x- 확장을 따라가지 않으므로 따로 본다. 경로가 틀리면 server가 검증할 스키마를 못 찾는다.
func TestContentAPIJSONSchemaRefsExist(t *testing.T) {
	raw, err := os.ReadFile(filepath.Join(openapiDir(), "content.yaml"))
	if err != nil {
		t.Fatal(err)
	}
	found := 0
	for _, line := range strings.Split(string(raw), "\n") {
		_, ref, ok := strings.Cut(strings.TrimSpace(line), "x-json-schema:")
		if !ok {
			continue
		}
		found++
		ref = strings.TrimSpace(ref)
		file, frag, _ := strings.Cut(ref, "#")
		path := filepath.Join(openapiDir(), filepath.FromSlash(file))
		doc, ok := loadJSON(t, path).(map[string]any)
		if !ok {
			t.Errorf("%s: 객체가 아니다", ref)
			continue
		}
		if frag == "" {
			continue
		}
		node := any(doc)
		for _, part := range strings.Split(strings.TrimPrefix(frag, "/"), "/") {
			m, ok := node.(map[string]any)
			if !ok {
				node = nil
				break
			}
			node = m[part]
		}
		if node == nil {
			t.Errorf("x-json-schema %s: 가리키는 정의가 없다", ref)
		}
	}
	if found == 0 {
		t.Error("content.yaml에 x-json-schema가 없다")
	}
}
