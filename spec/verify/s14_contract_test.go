package verify

// S14 계약 검사: 점수 칸의 입력 키 칸(score.columns[].key)과 점수 칸 where의 within_range(spec/content/README.md §4.23·§4.29).
// 모양과 예제끼리의 일치만 본다. 키 칸이 입력 질의의 결과 칸인지는 생성기(V23)가 본다.

import (
	"testing"
)

func TestS14SchemaShapes(t *testing.T) {
	c := newContentCompiler(t)
	widget := compileContent(t, c, "widget.schema.json")
	ws := s11Widgets(t)
	column := func(w map[string]any, name string) map[string]any {
		for _, col := range s11Arr(s11Obj(s11Obj(w["viz"])["score"])["columns"]) {
			if s11Str(s11Obj(col)["name"]) == name {
				return s11Obj(col)
			}
		}
		t.Fatalf("점수 칸 %s가 없다", name)
		return nil
	}
	cases := []struct {
		name   string
		mutate func(w map[string]any)
		ok     bool
	}{
		{"예제는 통과한다", func(map[string]any) {}, true},
		{"키 칸 모양", func(w map[string]any) { column(w, "seen_new")["key"] = "Entity IP" }, false},
		{"키 칸 없이도 모양은 맞다(기본 score.key)", func(w map[string]any) { delete(column(w, "seen_new"), "key") }, true},
		{"점수 칸 where의 within_range는 참만", func(w map[string]any) {
			column(w, "seen_new")["where"] = []any{map[string]any{"column": "first_seen", "within_range": false}}
		}, false},
		{"점수 칸 where 수 비교", func(w map[string]any) {
			column(w, "seen_new")["where"] = []any{map[string]any{"column": "count", "gte": 1}}
		}, true},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			w := s11Clone(t, ws["analysis.source_risk"])
			tc.mutate(w)
			err := widget.Validate(w)
			if tc.ok != (err == nil) {
				t.Errorf("기대 %v, 결과 %v", tc.ok, err)
			}
		})
	}
}

// TestS14RiskExample은 RK1 예제가 질의 예산 안에서 "처음 봄"을 원천 entities로 잇는지 본다(README §4.23 S14).
func TestS14RiskExample(t *testing.T) {
	w := s11Widgets(t)["analysis.source_risk"]
	if n := s11QueryCount(w); n > 3 {
		t.Errorf("질의 %d개 — 3개까지(V28)", n)
	}
	qs := s11Queries(w)
	seen := qs["seen"]
	if seen == nil || s11Str(seen["from"]) != "entities" {
		t.Fatal("보조 질의 seen(from entities)이 없다")
	}
	if sc, ok := seen["scope"].(map[string]any); !ok || len(sc) != 0 {
		t.Errorf("seen은 빈 scope를 적어 위젯 범위(category)를 받지 않아야 한다: %v", seen["scope"])
	}
	groupBy := s11Arr(s11Obj(seen["aggregation"])["fields"])
	score := s11Obj(s11Obj(w["viz"])["score"])
	found := false
	for _, col := range s11Arr(score["columns"]) {
		co := s11Obj(col)
		if s11Str(co["input"]) != "seen" {
			continue
		}
		found = true
		key := s11Str(co["key"])
		if key == "" || !containsAny(groupBy, key) {
			t.Errorf("seen 점수 칸의 key %q가 seen의 묶음 칸 %v에 없다", key, groupBy)
		}
		within := false
		for _, cond := range s11Arr(co["where"]) {
			within = within || s11Obj(cond)["within_range"] == true
		}
		if !within {
			t.Error("seen 점수 칸 where에 within_range가 없다 — 보관 기간 전체에서 처음 본 IP가 모두 '처음'이 된다")
		}
	}
	if !found {
		t.Error("seen을 읽는 점수 칸이 없다")
	}
	consts := loadJSON(t, contentDir()+"/examples/constants.json").(map[string]any)
	factors := s11Obj(s11Obj(s11Obj(consts["scores"])["source_risk"])["factors"])
	if factors["first_seen"] == nil || factors["allowed_after"] != nil {
		t.Errorf("모델 source_risk: first_seen 있음·allowed_after 없음이어야 한다")
	}
}
