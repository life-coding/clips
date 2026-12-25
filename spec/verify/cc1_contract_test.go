package verify

// CC1 계약 검사: 위젯 원천 `alerts`(spec/content/README.md §4.35, docs/spec/type-content.md §4.7 CC1, 작업 A27).
//
// 왜 테스트로 못 박나:
//   - 알람 원천은 새 API 없이 알람 목록 API(alerting.yaml listAlerts)를 읽기만 한다. 콘텐츠 형식의 열거(처리 상태·심각도·룰 종류·
//     정렬)가 그 API와 어긋나면 server가 펼친 인자를 API가 400으로 거절한다.
//   - 응답 형식(content.yaml)에 원천이 빠지면 화면이 "그릴 수 없는 위젯"으로만 그린다.
//   - 뜻 검사(결과 칸·그리는 법·장비 유형 탭의 rule_ids — V35)는 룰 파일과 보드를 함께 봐야 해서 생성기(schema/generator ContentPack)가 한다.

import (
	"encoding/json"
	"os"
	"path/filepath"
	"reflect"
	"sort"
	"strings"
	"testing"
)

// cc1Widget은 알람 원천 위젯 하나다(통합 탭의 "열린 알람 수"). 실제 콘텐츠는 생성기가 원천을 아는 A27 구현 PR에서 들어온다 —
// 예제 디렉터리에 두면 생성기·server 예제 테스트가 원천을 알기 전에 깨진다.
func cc1Widget() map[string]any {
	return map[string]any{
		"version":  "v0",
		"id":       "alerts.open_count",
		"title":    "열린 알람",
		"question": "아직 닫히지 않은 알람이 몇 건인가?",
		"group":    "integrated",
		"source": map[string]any{
			"kind":  "alerts",
			"limit": 1000,
		},
		"viz": map[string]any{
			"kind":  "stat",
			"value": map[string]any{"column": "row_count", "unit": "count"},
			"tone":  "warn_when_nonzero",
		},
		"drilldown": map[string]any{
			"default": "open",
			"actions": []any{map[string]any{"kind": "open", "label": "Alerts"}},
			"target":  map[string]any{"screen": "alerts"},
		},
	}
}

// TestCC1AlertsSourceShapes는 알람 원천의 모양을 스키마가 받고/거절하는지 본다.
func TestCC1AlertsSourceShapes(t *testing.T) {
	c := newContentCompiler(t)
	widget := compileContent(t, c, "widget.schema.json")
	src := func(w map[string]any) map[string]any { return w["source"].(map[string]any) }

	cases := []struct {
		name   string
		mutate func(w map[string]any)
		ok     bool
	}{
		{"열린 알람 수 타일", func(map[string]any) {}, true},
		{"모든 인자", func(w map[string]any) {
			s := src(w)
			s["handling_state"] = []any{"new", "acknowledged"}
			s["condition_state"] = "active"
			s["severity"] = []any{"high", "critical", "fatal"}
			s["rule_kind"] = []any{"realtime"}
			s["rule_ids"] = []any{"fw.mass_block_same_src", "ips.high_severity_attack", "ddos.attack_start"}
			s["sort"] = "last_at"
			s["range"] = "board"
		}, true},
		{"심각도별 막대", func(w map[string]any) {
			w["viz"] = map[string]any{"kind": "bar", "category": "severity", "value": map[string]any{"column": "row_count"}, "order": "dictionary"}
		}, true},
		{"최근 알람 목록", func(w map[string]any) {
			src(w)["limit"] = 20
			src(w)["range"] = "board"
			w["viz"] = map[string]any{"kind": "list", "columns": []any{
				map[string]any{"column": "severity"}, map[string]any{"column": "rule_title"}, map[string]any{"column": "last_at", "unit": "timestamp"},
			}}
		}, true},
		{"limit이 없다", func(w map[string]any) { delete(src(w), "limit") }, false},
		{"limit 1000 넘음(API 상한)", func(w map[string]any) { src(w)["limit"] = 1001 }, false},
		{"모르는 처리 상태", func(w map[string]any) { src(w)["handling_state"] = []any{"open"} }, false},
		{"모르는 심각도", func(w map[string]any) { src(w)["severity"] = []any{"severe"} }, false},
		{"룰 4개(질의 예산 3)", func(w map[string]any) {
			src(w)["rule_ids"] = []any{"a.b", "a.c", "a.d", "a.e"}
		}, false},
		{"룰 ID 모양이 틀렸다", func(w map[string]any) { src(w)["rule_ids"] = []any{"FW"} }, false},
		{"IR 조건(filter)은 받지 않는다 — API에 그런 인자가 없다", func(w map[string]any) { src(w)["filter"] = []any{} }, false},
		{"모르는 정렬", func(w map[string]any) { src(w)["sort"] = "count" }, false},
		{"모르는 기간", func(w map[string]any) { src(w)["range"] = "24h" }, false},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			w := s11Clone(t, cc1Widget())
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
}

// cc1SourceEnum은 widget.schema.json AlertsSource의 한 칸이 받는 값(배열이면 항목의 값)이다.
func cc1SourceEnum(t *testing.T, prop string) []string {
	t.Helper()
	doc := loadJSON(t, filepath.Join(contentDir(), "widget.schema.json")).(map[string]any)
	p, ok := doc["$defs"].(map[string]any)["AlertsSource"].(map[string]any)["properties"].(map[string]any)[prop].(map[string]any)
	if !ok {
		t.Fatalf("widget.schema.json AlertsSource.%s가 없다", prop)
	}
	if items, ok := p["items"].(map[string]any); ok {
		p = items
	}
	var out []string
	for _, v := range p["enum"].([]any) {
		out = append(out, v.(string))
	}
	sort.Strings(out)
	return out
}

// TestCC1EnumsMatchAlertingAPI는 콘텐츠 원천의 열거가 알람 목록 API와 같은지 본다. 하나만 고치면 펼친 인자를 API가 거절한다.
func TestCC1EnumsMatchAlertingAPI(t *testing.T) {
	doc := s19doc(t, "alerting.yaml")
	for prop, api := range map[string]string{
		"handling_state":  "HandlingState",
		"severity":        "Severity",
		"rule_kind":       "AlertRuleKind",
		"condition_state": "ConditionState",
	} {
		want := s24Enum(t, doc.Components.Schemas.GetOrZero(api))
		if got := cc1SourceEnum(t, prop); len(want) > 0 && !reflect.DeepEqual(got, want) {
			t.Errorf("AlertsSource.%s = %v, alerting.yaml %s = %v", prop, got, api, want)
		}
	}
	op := doc.Paths.PathItems.GetOrZero("/api/v1/alerts").Get
	if op == nil {
		t.Fatal("GET /api/v1/alerts가 없다")
	}
	var sortEnum []string
	params := map[string]bool{}
	for _, p := range op.Parameters {
		params[p.Name] = true
		if p.Name == "sort" {
			for _, v := range p.Schema.Schema().Enum {
				sortEnum = append(sortEnum, v.Value)
			}
		}
	}
	sort.Strings(sortEnum)
	if got := cc1SourceEnum(t, "sort"); !reflect.DeepEqual(got, sortEnum) {
		t.Errorf("AlertsSource.sort = %v, listAlerts sort = %v", got, sortEnum)
	}
	// 펼친 요청의 인자(content.yaml AlertsWidgetQuery)는 모두 listAlerts의 질의 인자다. rule_kind → kind, range → from·to.
	for _, name := range []string{"handling_state", "condition_state", "severity", "kind", "rule_id", "sort", "limit", "from", "to"} {
		if !params[name] {
			t.Errorf("listAlerts에 질의 인자 %q가 없다", name)
		}
	}

	common := s19doc(t, "common.yaml")
	limit := common.Components.Parameters.GetOrZero("Limit")
	if limit == nil || limit.Schema.Schema().Maximum == nil {
		t.Fatal("common.yaml Limit의 maximum이 없다")
	}
	schema := loadJSON(t, filepath.Join(contentDir(), "widget.schema.json")).(map[string]any)
	max := schema["$defs"].(map[string]any)["AlertsSource"].(map[string]any)["properties"].(map[string]any)["limit"].(map[string]any)["maximum"].(json.Number)
	if got, err := max.Float64(); err != nil || got != *limit.Schema.Schema().Maximum {
		t.Errorf("AlertsSource.limit 상한 %v ≠ common.yaml Limit 상한 %v", max, *limit.Schema.Schema().Maximum)
	}
}

// TestCC1ContentAPI는 응답 형식(content.yaml)에 알람 원천과 내장 화면 alerts가 있는지, README에 규칙이 있는지 본다.
func TestCC1ContentAPI(t *testing.T) {
	raw, err := os.ReadFile(filepath.Join(openapiDir(), "content.yaml"))
	if err != nil {
		t.Fatal(err)
	}
	text := string(raw)
	for _, want := range []string{
		"          alerts: '#/components/schemas/AlertsWidgetSource'\n",
		"\n    AlertsWidgetSource:\n",
		"\n    AlertsWidgetQuery:\n",
		"| `alerts` | `GET /api/v1/alerts`",
	} {
		if !strings.Contains(text, want) {
			t.Errorf("content.yaml에 %q가 없다", strings.TrimSpace(want))
		}
	}
	if n := strings.Count(text, "enum: [search, log_detail, monitor.devices, alerts]"); n != 2 {
		t.Errorf("content.yaml 드릴다운 내장 화면 열거(대상·routes 대상)에 alerts가 %d곳, 2곳이어야 한다", n)
	}

	readme := string(readFileT(t, filepath.Join(contentDir(), "README.md")))
	for _, want := range []string{"### 4.35 원천 `alerts`", "| V35 |", "**CC1 알람 원천 (2026-12-25, A27)**"} {
		if !strings.Contains(readme, want) {
			t.Errorf("spec/content/README.md에 %q가 없다", want)
		}
	}
}
