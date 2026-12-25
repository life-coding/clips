package verify

// J39 탭 보드 계약 검사(spec/content/README.md §4.34, docs/ui/type-tabs.md T3): 메뉴 × 장비 유형 보드(`menu.tab`)의 모양을
// 스키마가 받고/거절하는지, 응답 형식(content.yaml)에 새 칸이 선택으로 있는지 본다. 구역 단위 뜻 검사(같은 탭의 글자·유형 일치,
// 한 탭에 badge 하나, 통합 탭이 있는지 등 — V34 나머지)는 보드 여럿을 봐야 해서 생성기(schema/generator ContentPack)가 한다.

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// TestTabBoardSchemaShapes는 탭 보드 칸의 모양을 본다. 각 경우는 page 예제(analysis.target) 또는 보기 예제의 한 곳을 바꾼 것이다.
func TestTabBoardSchemaShapes(t *testing.T) {
	c := newContentCompiler(t)
	board := compileContent(t, c, "board.schema.json")

	page := s11Example(t, "boards", "analysis.target")
	tabs := s11Example(t, "boards", "monitor.security")
	// 통합 탭 보드: 메뉴에 tab = overview.
	overview := func(b map[string]any) {
		b["menu"] = map[string]any{"section": "dashboard", "order": 10, "tab": "overview"}
	}
	// 장비 유형 탭 보드: tab 키 + 글자 + 보드 device_types.
	typed := func(b map[string]any) {
		b["menu"] = map[string]any{"section": "dashboard", "order": 30, "tab": "ips", "tab_label": "IPS"}
		b["device_types"] = []any{"IPS", "NGFW"}
	}
	badge := map[string]any{"widget": "analysis.target_activity", "tone": "critical", "range": "15m"}
	menu := func(b map[string]any) map[string]any { return b["menu"].(map[string]any) }

	cases := []struct {
		name   string
		base   map[string]any
		mutate func(b map[string]any)
		ok     bool
	}{
		{"통합 탭 보드는 통과한다", page, overview, true},
		{"장비 유형 탭 보드는 통과한다", page, typed, true},
		{"presentation: page를 적어도 통과한다", page, func(b map[string]any) { typed(b); b["presentation"] = "page" }, true},
		{"장비 유형 탭 보드에 badge", page, func(b map[string]any) { typed(b); b["badge"] = badge }, true},
		{"통합 탭 보드에 badge", page, func(b map[string]any) { overview(b); b["badge"] = badge }, true},
		{"탭이 없는 옛 page 화면은 그대로 통과한다", page, func(map[string]any) {}, true},
		{"장비 유형 탭에 device_types가 없다", page, func(b map[string]any) { typed(b); delete(b, "device_types") }, false},
		{"장비 유형 탭에 tab_label이 없다", page, func(b map[string]any) { typed(b); delete(menu(b), "tab_label") }, false},
		{"통합 탭에 tab_label", page, func(b map[string]any) { overview(b); menu(b)["tab_label"] = "통합" }, false},
		{"tab 없이 tab_label", page, func(b map[string]any) { menu(b)["tab_label"] = "IPS" }, false},
		{"탭 보드가 아닌 화면에 badge", page, func(b map[string]any) { b["badge"] = badge }, false},
		{"메뉴 없는 화면에 badge", page, func(b map[string]any) { delete(b, "menu"); b["badge"] = badge }, false},
		{"tab 키에 대문자", page, func(b map[string]any) { typed(b); menu(b)["tab"] = "IPS" }, false},
		{"badge에 tone이 없다", page, func(b map[string]any) { typed(b); b["badge"] = map[string]any{"widget": "analysis.target_activity"} }, false},
		{"보기 화면(tabs)은 탭 보드가 될 수 없다", tabs, func(b map[string]any) { menu(b)["tab"] = "overview" }, false},
		{"drawer 모양은 탭 보드가 될 수 없다", page, func(b map[string]any) { overview(b); b["presentation"] = "drawer" }, false},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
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
}

// TestTabBoardContentAPI는 응답 형식에 탭 보드 칸이 **선택**으로 있는지 본다(J39 이전 server는 빠뜨린다 — 화면이 v1 메뉴 줄로 그린다).
func TestTabBoardContentAPI(t *testing.T) {
	raw, err := os.ReadFile(filepath.Join(openapiDir(), "content.yaml"))
	if err != nil {
		t.Fatal(err)
	}
	text := string(raw)
	menuAt := strings.Index(text, "\n    Menu:\n")
	refAt := strings.Index(text, "\n    DeviceTypeRef:\n")
	if menuAt < 0 || refAt < menuAt {
		t.Fatal("content.yaml에 Menu 다음 DeviceTypeRef가 없다")
	}
	menu := text[menuAt:refAt]
	for _, want := range []string{"        tab:\n", "        tab_label:\n", "required: [section, order, label]"} {
		if !strings.Contains(menu, want) {
			t.Errorf("content.yaml Menu에 %q가 없다(새 칸은 선택, 옛 필수 목록 그대로)", want)
		}
	}
	boardAt := strings.Index(text, "\n    Board:\n")
	rangeAt := strings.Index(text, "\n    RelativeRange:\n")
	if boardAt < 0 || rangeAt < boardAt {
		t.Fatal("content.yaml에 Board 다음 RelativeRange가 없다")
	}
	if !strings.Contains(text[boardAt:rangeAt], "        badge:\n") {
		t.Error("content.yaml Board에 badge가 없다")
	}

	readme := string(readFileT(t, filepath.Join(contentDir(), "README.md")))
	for _, want := range []string{"### 4.34 탭 보드", "| V34 |", "**J39 탭 보드 (2026-12-25)**"} {
		if !strings.Contains(readme, want) {
			t.Errorf("spec/content/README.md에 %q가 없다", want)
		}
	}
}
