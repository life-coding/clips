package verify

// S10 계약 검사: 콘텐츠의 계산한 칸(`derive`), 기준선(`ref_lines`), 장비 상태 숫자 타일(`row_count`),
// 값별 드릴다운(`routes`) — spec/content/README.md §4.12~§4.15. 모양만 본다. 뜻(V13~V15)은 생성기가 본다.

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func s10Widget(t *testing.T, id string) map[string]any {
	t.Helper()
	return loadJSON(t, filepath.Join(contentDir(), "examples", "widgets", id+".json")).(map[string]any)
}

func s10JSON(t *testing.T, text string) any {
	t.Helper()
	var v any
	if err := json.Unmarshal([]byte(text), &v); err != nil {
		t.Fatalf("%s: %v", text, err)
	}
	return v
}

// TestS10SchemaShapes는 새 칸의 모양을 위젯 스키마가 받고/거절하는지 본다. 각 경우는 예제 위젯 하나의 한 칸을 바꾼 것이다.
func TestS10SchemaShapes(t *testing.T) {
	c := newContentCompiler(t)
	widget := compileContent(t, c, "widget.schema.json")

	const ratio = `{"name":"r","op":"ratio","numerator":{"column":"count","where":{"column":"action","in":["deny"]}},"denominator":{"column":"count"},"scale":100}`
	cases := []struct {
		name string
		ok   bool
		base string // 예제 위젯 id
		key  string // 바꿀 칸(위젯 최상위)
		val  string // JSON
	}{
		// derive (README §4.12)
		{"stat derive: 행 조건 비율", true, "fw.block_ratio", "viz",
			`{"kind":"stat","derive":{"columns":[` + ratio + `]},"value":{"column":"r","unit":"percent"}}`},
		{"stat derive: 상수 조건", true, "fw.block_ratio", "viz",
			`{"kind":"stat","derive":{"columns":[{"name":"r","op":"ratio","numerator":{"column":"count","where":{"const_ref":"blocked_action"}},"denominator":{"column":"count"}}]},"value":{"column":"r"}}`},
		{"stat derive: 조건 없는 칸 비율(sum_bytes ÷ count)", true, "fw.block_ratio", "viz",
			`{"kind":"stat","derive":{"per":[],"columns":[{"name":"avg_size","op":"ratio","numerator":{"column":"sum_bytes"},"denominator":{"column":"count"}}]},"value":{"column":"avg_size","unit":"bytes"}}`},
		{"derive: 모르는 op", false, "fw.block_ratio", "viz",
			`{"kind":"stat","derive":{"columns":[{"name":"r","op":"difference","numerator":{"column":"count"},"denominator":{"column":"count"}}]},"value":{"column":"r"}}`},
		{"derive: 분모 없음", false, "fw.block_ratio", "viz",
			`{"kind":"stat","derive":{"columns":[{"name":"r","op":"ratio","numerator":{"column":"count"}}]},"value":{"column":"r"}}`},
		{"derive: scale 0", false, "fw.block_ratio", "viz",
			`{"kind":"stat","derive":{"columns":[{"name":"r","op":"ratio","numerator":{"column":"count"},"denominator":{"column":"count"},"scale":0}]},"value":{"column":"r"}}`},
		{"derive: where에 IR 노드를 직접 쓸 수 없다(행 조건 또는 상수만)", false, "fw.block_ratio", "viz",
			`{"kind":"stat","derive":{"columns":[{"name":"r","op":"ratio","numerator":{"column":"count","where":{"op":"eq","field":"action","value":{"type":"string","value":"deny"}}},"denominator":{"column":"count"}}]},"value":{"column":"r"}}`},
		{"derive: 계산한 칸 5개", false, "fw.block_ratio", "viz",
			`{"kind":"stat","derive":{"columns":[` + strings.Repeat(ratio+",", 4) + ratio + `]},"value":{"column":"r"}}`},
		{"derive: per 4개", false, "fw.block_ratio_trend", "viz",
			`{"kind":"line","derive":{"per":["a","b","c","d"],"columns":[` + ratio + `]},"measures":[{"column":"r"}]}`},
		{"derive는 막대에 없다", false, "dashboard.device_type_activity", "viz",
			`{"kind":"bar","category":"device_type","value":{"column":"r"},"derive":{"columns":[` + ratio + `]}}`},
		{"line derive + 계열", true, "fw.block_ratio_trend", "viz",
			`{"kind":"line","derive":{"per":["bucket_start","action"],"columns":[` + ratio + `]},"measures":[{"column":"r"}],"series":"action"}`},

		// ref_lines (README §4.14)
		{"line 기준선: 고정 값", true, "fw.block_ratio_trend", "viz",
			`{"kind":"line","measures":[{"column":"count"}],"ref_lines":[{"label":"기준","value":80}]}`},
		{"line 기준선: 결과 칸 + 값 고르기", true, "fw.block_ratio_trend", "viz",
			`{"kind":"line","measures":[{"column":"count"}],"ref_lines":[{"label":"임계값","column":"threshold","measure":"count"}]}`},
		{"기준선: value와 column을 함께", false, "fw.block_ratio_trend", "viz",
			`{"kind":"line","measures":[{"column":"count"}],"ref_lines":[{"label":"x","value":1,"column":"threshold"}]}`},
		{"기준선: 둘 다 없음", false, "fw.block_ratio_trend", "viz",
			`{"kind":"line","measures":[{"column":"count"}],"ref_lines":[{"label":"x"}]}`},
		{"기준선: 이름 없음", false, "fw.block_ratio_trend", "viz",
			`{"kind":"line","measures":[{"column":"count"}],"ref_lines":[{"value":1}]}`},
		{"기준선 5개", false, "fw.block_ratio_trend", "viz",
			`{"kind":"line","measures":[{"column":"count"}],"ref_lines":[` + strings.Repeat(`{"label":"x","value":1},`, 4) + `{"label":"x","value":1}]}`},
		{"mirror_area 기준선: 위쪽만", true, "fw.block_ratio_trend", "viz",
			`{"kind":"mirror_area","measures":[{"column":"count"}],"split":{"column":"d","up":"in","down":"out"},"ref_lines":[{"label":"용량","value":1000,"side":"up"}]}`},
		{"기준선: 모르는 side", false, "fw.block_ratio_trend", "viz",
			`{"kind":"mirror_area","measures":[{"column":"count"}],"split":{"column":"d","up":"in","down":"out"},"ref_lines":[{"label":"x","value":1,"side":"left"}]}`},
		{"기준선은 누적 막대에 없다", false, "fw.block_ratio_trend", "viz",
			`{"kind":"stacked_bar","measures":[{"column":"count"}],"ref_lines":[{"label":"x","value":1}]}`},

		// 장비 상태 숫자 타일 (README §4.13)
		{"장비 상태 원천 limit 1000", true, "dashboard.disconnected_count", "source",
			`{"kind":"device_status","state":"stale","limit":1000}`},
		{"장비 상태 원천 limit 1001", false, "dashboard.disconnected_count", "source",
			`{"kind":"device_status","limit":1001}`},
		{"stat row_filter", true, "dashboard.disconnected_count", "viz",
			`{"kind":"stat","value":{"column":"row_count"},"row_filter":{"column":"state","in":["stale","never"]}}`},
		{"stat row_filter: equals·in 함께", false, "dashboard.disconnected_count", "viz",
			`{"kind":"stat","value":{"column":"row_count"},"row_filter":{"column":"state","equals":"stale","in":["never"]}}`},
		{"검색 원천 limit 상한은 그대로 100", false, "dashboard.disconnected_count", "source",
			`{"kind":"search","limit":101}`},

		// routes (README §4.14)
		{"routes: in과 대상 화면 + 인자", true, "dashboard.device_type_activity", "drilldown",
			`{"target":{"screen":"search"},"routes":{"column":"device_type","cases":[{"in":["NGFW","FW"],"target":{"board":"analysis.target"},"pass":[{"column":"action","to":"ip"}]}]}}`},
		{"routes: 검색 대상 + 조건", true, "dashboard.device_type_activity", "drilldown",
			`{"target":{"screen":"search"},"routes":{"column":"action","cases":[{"equals":"deny","target":{"screen":"search"},"filter":[{"const_ref":"blocked_action"}]}]}}`},
		{"routes: 값 없음", false, "dashboard.device_type_activity", "drilldown",
			`{"target":{"screen":"search"},"routes":{"column":"device_type","cases":[{"target":{"board":"monitor.ips"}}]}}`},
		{"routes: equals·in 함께", false, "dashboard.device_type_activity", "drilldown",
			`{"target":{"screen":"search"},"routes":{"column":"device_type","cases":[{"equals":"IPS","in":["NGFW"],"target":{"board":"monitor.ips"}}]}}`},
		{"routes: 대상 없음", false, "dashboard.device_type_activity", "drilldown",
			`{"target":{"screen":"search"},"routes":{"column":"device_type","cases":[{"equals":"IPS"}]}}`},
		{"routes: 빈 cases", false, "dashboard.device_type_activity", "drilldown",
			`{"target":{"screen":"search"},"routes":{"column":"device_type","cases":[]}}`},
		{"routes: 경우마다 time을 두지 않는다", false, "dashboard.device_type_activity", "drilldown",
			`{"target":{"screen":"search"},"routes":{"column":"device_type","cases":[{"equals":"IPS","target":{"board":"monitor.ips"},"time":"board"}]}}`},
		{"드릴다운 기본 대상은 routes가 있어도 필수", false, "dashboard.device_type_activity", "drilldown",
			`{"routes":{"column":"device_type","cases":[{"equals":"IPS","target":{"board":"monitor.ips"}}]}}`},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			w := s10Widget(t, tc.base)
			w[tc.key] = s10JSON(t, tc.val)
			if err := widget.Validate(w); (err == nil) != tc.ok {
				t.Errorf("ok=%v 기대, 결과 err=%v", tc.ok, err)
			}
		})
	}
}

// TestS10ExamplesShowNewShapes는 예제가 새 칸을 하나씩 보이는지 본다 — 예제는 구현(H·J)이 읽는 견본이다.
func TestS10ExamplesShowNewShapes(t *testing.T) {
	ratio := s10Widget(t, "fw.block_ratio")["viz"].(map[string]any)
	where := ratio["derive"].(map[string]any)["columns"].([]any)[0].(map[string]any)["numerator"].(map[string]any)["where"].(map[string]any)
	if where["const_ref"] != "blocked_action" {
		t.Errorf("fw.block_ratio: 분자 조건이 상수 blocked_action이 아니다: %v", where)
	}
	trend := s10Widget(t, "fw.block_ratio_trend")["viz"].(map[string]any)
	if trend["kind"] != "line" || trend["derive"] == nil || trend["ref_lines"] == nil {
		t.Errorf("fw.block_ratio_trend: line + derive + ref_lines가 아니다: %v", trend)
	}
	count := s10Widget(t, "dashboard.disconnected_count")
	if count["source"].(map[string]any)["kind"] != "device_status" ||
		count["viz"].(map[string]any)["value"].(map[string]any)["column"] != "row_count" {
		t.Errorf("dashboard.disconnected_count: device_status + row_count가 아니다")
	}
	routes := s10Widget(t, "dashboard.device_type_activity")["drilldown"].(map[string]any)["routes"].(map[string]any)
	if routes["column"] != "device_type" {
		t.Errorf("dashboard.device_type_activity: routes.column이 device_type이 아니다: %v", routes)
	}
	// 대상 화면이 예제에 있고, 값(장비 유형 이름)이 그 화면의 device_types에 있다(V15의 견본).
	for _, cs := range routes["cases"].([]any) {
		c := cs.(map[string]any)
		boardID := c["target"].(map[string]any)["board"].(string)
		b := loadJSON(t, filepath.Join(contentDir(), "examples", "boards", boardID+".json")).(map[string]any)
		found := false
		for _, d := range b["device_types"].([]any) {
			found = found || d == c["equals"]
		}
		if !found {
			t.Errorf("routes: %v가 화면 %s의 device_types에 없다", c["equals"], boardID)
		}
	}
}

// TestS10ContentAPI는 펼친 응답(content.yaml)이 S10 칸을 담는지 본다: 드릴다운 `routes`(값은 `in`으로),
// 그리는 법 설명의 상수 풀기.
func TestS10ContentAPI(t *testing.T) {
	raw, err := os.ReadFile(filepath.Join(openapiDir(), "content.yaml"))
	if err != nil {
		t.Fatal(err)
	}
	text := string(raw)
	i := strings.Index(text, "    WidgetDrilldown:")
	if i < 0 {
		t.Fatal("content.yaml에 WidgetDrilldown이 없다")
	}
	drill := text[i:]
	if j := strings.Index(drill, "\n  parameters:"); j > 0 {
		drill = drill[:j]
	}
	for _, want := range []string{"routes:", "required: [in, target, pass, filter]"} {
		if !strings.Contains(drill, want) {
			t.Errorf("WidgetDrilldown에 %q가 없다", want)
		}
	}
	if strings.Contains(drill, "required: [target, pass, filter, time, routes]") {
		t.Error("routes는 선택 칸이어야 한다(S10 이전 server 응답과 호환)")
	}
	if !strings.Contains(text, "derive.columns[].numerator.where") {
		t.Error("Widget.viz 설명에 derive 상수 풀기가 없다")
	}
}
