package verify

// S11 계약 검사: 보조 질의(inputs·then·bind·time.anchor), 기준선 띠·좋고 나쁨 방향·탭 머리 "!", 위험 점수, 단계 잇기,
// 전중후 비교·겹쳐 그리기, 히트맵·행 추이, 카드 장비 유형 칩, 질의 예산(spec/content/README.md §4.21~§4.28).
// 모양과 예제끼리의 일치만 본다. 레지스트리가 필요한 뜻 검사(V21~V28 필드·타입)는 생성기(A 후속)가 본다.

import (
	"encoding/json"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"testing"
)

// s11Widgets는 예제 위젯 전부를 id → 객체로 읽는다.
func s11Widgets(t *testing.T) map[string]map[string]any {
	t.Helper()
	paths, err := filepath.Glob(filepath.Join(contentDir(), "examples", "widgets", "*.json"))
	if err != nil {
		t.Fatal(err)
	}
	out := map[string]map[string]any{}
	for _, p := range paths {
		w := loadJSON(t, p).(map[string]any)
		out[w["id"].(string)] = w
	}
	return out
}

func s11Obj(v any) map[string]any {
	m, _ := v.(map[string]any)
	return m
}

func s11Arr(v any) []any {
	a, _ := v.([]any)
	return a
}

func s11Str(v any) string {
	s, _ := v.(string)
	return s
}

// s11Queries는 위젯의 질의 이름 → 질의(원천은 "main")를 돌려준다.
func s11Queries(w map[string]any) map[string]map[string]any {
	src := s11Obj(w["source"])
	out := map[string]map[string]any{"main": src}
	for _, in := range s11Arr(src["inputs"]) {
		q := s11Obj(in)
		out[s11Str(q["id"])] = q
	}
	return out
}

func s11AggKind(q map[string]any) string {
	return s11Str(s11Obj(q["aggregation"])["kind"])
}

// s11QueryCount는 README §4.28 셈: 원천 + 보조 + 비교 + 기준선(+ 지난주).
func s11QueryCount(w map[string]any) int {
	src := s11Obj(w["source"])
	n := 1 + len(s11Arr(src["inputs"]))
	if s11Str(src["compare"]) == "previous_period" {
		n++
	}
	if b := s11Obj(s11Obj(w["viz"])["baseline"]); b != nil {
		n++
		if lw, ok := b["last_week"].(bool); !ok || lw {
			n++
		}
	}
	return n
}

// s11Refs는 viz·질의가 가리키는 질의 이름을 모두 모은다(어디서 가리켰는지와 함께).
func s11Refs(w map[string]any) map[string]string {
	refs := map[string]string{}
	add := func(where string, v any) {
		if s := s11Str(v); s != "" {
			refs[where] = s
		}
	}
	for id, q := range s11Queries(w) {
		for i, th := range s11Arr(q["then"]) {
			add(id+".then["+itoa(i)+"]", s11Obj(th)["input"])
		}
		add(id+".time.anchor", s11Obj(s11Obj(q["time"])["anchor"])["input"])
	}
	viz := s11Obj(w["viz"])
	if sc := s11Obj(viz["score"]); sc != nil {
		for i, c := range s11Arr(sc["columns"]) {
			if in := s11Obj(c)["input"]; in != nil {
				add("score.columns["+itoa(i)+"]", in)
			}
		}
	}
	for i, st := range s11Arr(viz["stages"]) {
		if in := s11Obj(st)["input"]; in != nil {
			add("stages["+itoa(i)+"]", in)
		}
	}
	for i, l := range s11Arr(viz["layers"]) {
		if in := s11Obj(l)["input"]; in != nil {
			add("layers["+itoa(i)+"]", in)
		}
	}
	add("row_trend", s11Obj(viz["row_trend"])["input"])
	add("shade", s11Obj(viz["shade"])["input"])
	return refs
}

// s11Depth는 질의 의존 깊이(기대는 것이 없으면 0)를 계산한다. 순환이면 -1.
func s11Depth(qs map[string]map[string]any) map[string]int {
	deps := map[string][]string{}
	for id, q := range qs {
		for _, th := range s11Arr(q["then"]) {
			deps[id] = append(deps[id], s11Str(s11Obj(th)["input"]))
		}
		if a := s11Str(s11Obj(s11Obj(q["time"])["anchor"])["input"]); a != "" {
			deps[id] = append(deps[id], a)
		}
	}
	depth := map[string]int{}
	var visit func(id string, seen map[string]bool) int
	visit = func(id string, seen map[string]bool) int {
		if seen[id] {
			return -1
		}
		if d, ok := depth[id]; ok {
			return d
		}
		seen[id] = true
		d := 0
		for _, dep := range deps[id] {
			x := visit(dep, seen)
			if x < 0 {
				return -1
			}
			if x+1 > d {
				d = x + 1
			}
		}
		delete(seen, id)
		depth[id] = d
		return d
	}
	for id := range qs {
		depth[id] = visit(id, map[string]bool{})
	}
	return depth
}

// TestS11SchemaShapes는 새 칸의 모양을 스키마가 받고/거절하는지 본다. 각 경우는 예제 하나의 한 곳을 바꾼 것이다.
func TestS11SchemaShapes(t *testing.T) {
	c := newContentCompiler(t)
	widget := compileContent(t, c, "widget.schema.json")
	board := compileContent(t, c, "board.schema.json")
	constants := compileContent(t, c, "constants.schema.json")
	ws := s11Widgets(t)
	viz := func(w map[string]any) map[string]any { return s11Obj(w["viz"]) }
	src := func(w map[string]any) map[string]any { return s11Obj(w["source"]) }
	input := func(w map[string]any, i int) map[string]any { return s11Obj(s11Arr(src(w)["inputs"])[i]) }

	cases := []struct {
		name   string
		base   string
		mutate func(w map[string]any)
		ok     bool
	}{
		{"기준선 타일 예제는 통과한다", "fw.deny_count_baseline", func(map[string]any) {}, true},
		{"기준선 k는 1~6", "fw.deny_count_baseline", func(w map[string]any) { s11Obj(viz(w)["baseline"])["k"] = 10 }, false},
		{"기준선 주 수는 1~8", "fw.deny_count_baseline", func(w map[string]any) { s11Obj(viz(w)["baseline"])["weeks"] = 0 }, false},
		{"기준선에 모르는 칸", "fw.deny_count_baseline", func(w map[string]any) { s11Obj(viz(w)["baseline"])["method"] = "zscore" }, false},
		{"reduce는 sum·max·last", "fw.deny_count_baseline", func(w map[string]any) { viz(w)["reduce"] = "avg" }, false},
		{"delta_polarity 모르는 값", "fw.deny_count_baseline", func(w map[string]any) { viz(w)["delta_polarity"] = "down_bad" }, false},
		{"기준선은 순위 표에 없다", "ips.top_signatures_trend", func(w map[string]any) { viz(w)["baseline"] = map[string]any{} }, false},
		{"선 기준선 where 수 비교", "ips.detect_trend_baseline", func(w map[string]any) {
			s11Obj(viz(w)["baseline"])["where"] = []any{map[string]any{"column": "count", "gte": 1}}
		}, true},
		{"RowFilter 비교는 하나만", "ips.detect_trend_baseline", func(w map[string]any) {
			s11Obj(viz(w)["baseline"])["where"] = []any{map[string]any{"column": "count", "gte": 1, "lte": 5}}
		}, false},
		{"RowFilter 수 비교 값은 수", "ips.detect_trend_baseline", func(w map[string]any) {
			s11Obj(viz(w)["baseline"])["where"] = []any{map[string]any{"column": "count", "gt": "1"}}
		}, false},
		{"점수 예제는 통과한다", "analysis.source_risk", func(map[string]any) {}, true},
		{"보조 질의는 2개까지", "analysis.source_risk", func(w map[string]any) {
			src(w)["inputs"] = append(s11Arr(src(w)["inputs"]), s11Clone(t, input(w, 0)))
		}, false},
		{"보조 질의 ID 모양", "analysis.source_risk", func(w map[string]any) { input(w, 0)["id"] = "High" }, false},
		{"then 상한 1000", "analysis.source_risk", func(w map[string]any) {
			s11Obj(s11Arr(input(w, 0)["then"])[0])["limit"] = 5000
		}, false},
		{"then에 type이 없다", "analysis.source_risk", func(w map[string]any) {
			delete(s11Obj(s11Arr(input(w, 0)["then"])[0]), "type")
		}, false},
		{"보조 질의 원천 종류는 stats·search", "analysis.source_risk", func(w map[string]any) { input(w, 0)["kind"] = "device_status" }, false},
		{"점수에 reasons가 없다", "analysis.source_risk", func(w map[string]any) { delete(s11Obj(viz(w)["score"]), "reasons") }, false},
		{"점수 항목 값은 하나만", "analysis.source_risk", func(w map[string]any) {
			f := s11Obj(s11Arr(s11Obj(viz(w)["score"])["factors"])[0])
			f["ratio"] = []any{"high_detect", "high"}
		}, false},
		{"점수 항목 ratio는 두 칸", "analysis.source_risk", func(w map[string]any) {
			f := s11Obj(s11Arr(s11Obj(viz(w)["score"])["factors"])[1])
			f["ratio"] = []any{"high_detect"}
		}, false},
		{"점수 top은 100까지", "analysis.source_risk", func(w map[string]any) { s11Obj(viz(w)["score"])["top"] = 500 }, false},
		{"이은 칸 agg는 sum·max", "analysis.source_risk", func(w map[string]any) {
			s11Obj(s11Arr(s11Obj(viz(w)["score"])["columns"])[0])["agg"] = "avg"
		}, false},
		{"위젯 device_types는 이름", "analysis.source_risk", func(w map[string]any) { w["device_types"] = []any{"ngfw"} }, false},
		{"잇기 예제는 통과한다", "entity.ip_chain", func(map[string]any) {}, true},
		{"단계는 둘 이상", "entity.ip_chain", func(w map[string]any) { viz(w)["stages"] = s11Arr(viz(w)["stages"])[:1] }, false},
		{"허용 어긋남은 3600초까지", "entity.ip_chain", func(w map[string]any) { viz(w)["tolerance_s"] = 7200 }, false},
		{"단계에 count가 없다", "entity.ip_chain", func(w map[string]any) {
			delete(s11Obj(s11Arr(viz(w)["stages"])[1]), "count")
		}, false},
		{"bind 인자 이름 모양", "entity.ip_chain", func(w map[string]any) {
			s11Obj(s11Arr(src(w)["bind"])[0])["param"] = "IP"
		}, false},
		{"전중후 예제는 통과한다", "ddos.attack_phase_compare", func(map[string]any) {}, true},
		{"기준 구간은 span·pre·during·post", "ddos.attack_phase_compare", func(w map[string]any) {
			s11Obj(s11Obj(src(w)["time"])["anchor"])["part"] = "after"
		}, false},
		{"기준 행에 start가 없다", "ddos.attack_phase_compare", func(w map[string]any) {
			delete(s11Obj(s11Obj(src(w)["time"])["anchor"]), "start")
		}, false},
		{"전중후 줄 reduce 모르는 값", "ddos.attack_phase_compare", func(w map[string]any) {
			s11Obj(s11Arr(viz(w)["rows"])[0])["reduce"] = "p95"
		}, false},
		{"겹치기 예제는 통과한다", "ddos.health_layers", func(map[string]any) {}, true},
		{"층은 둘 이상", "ddos.health_layers", func(w map[string]any) { viz(w)["layers"] = s11Arr(viz(w)["layers"])[:1] }, false},
		{"층 그림은 시계열 부품만", "ddos.health_layers", func(w map[string]any) {
			s11Obj(s11Arr(viz(w)["layers"])[0])["chart"] = map[string]any{"kind": "bar", "category": "x", "value": map[string]any{"column": "cpu"}}
		}, false},
		{"층 높이 비율은 1~3", "ddos.health_layers", func(w map[string]any) { s11Obj(s11Arr(viz(w)["layers"])[0])["weight"] = 5 }, false},
		{"히트맵 예제는 통과한다", "dashboard.week_heatmap", func(map[string]any) {}, true},
		{"히트맵 접기는 avg·sum", "dashboard.week_heatmap", func(w map[string]any) { viz(w)["fold"] = "max" }, false},
		{"행 추이 예제는 통과한다", "ips.top_signatures_trend", func(map[string]any) {}, true},
		{"행 추이에 key가 없다", "ips.top_signatures_trend", func(w map[string]any) { delete(s11Obj(viz(w)["row_trend"]), "key") }, false},
		{"순위 변화는 참·거짓", "ips.top_signatures_trend", func(w map[string]any) { viz(w)["rank_change"] = "yes" }, false},
	}
	for _, tc := range cases {
		t.Run("widget/"+tc.name, func(t *testing.T) {
			base, ok := ws[tc.base]
			if !ok {
				t.Fatalf("예제 %s가 없다", tc.base)
			}
			w := s11Clone(t, base)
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

	tabs := s11Example(t, "boards", "monitor.security")
	badge := func(b map[string]any) map[string]any { return s11Obj(s11Obj(s11Arr(b["views"])[1])["badge"]) }
	for _, tc := range []struct {
		name string
		when any
		ok   bool
	}{{"badge when nonzero", "nonzero", true}, {"badge when outside_baseline", "outside_baseline", true}, {"badge when 모르는 값", "always", false}} {
		t.Run("board/"+tc.name, func(t *testing.T) {
			b := s11Clone(t, tabs)
			badge(b)["when"] = tc.when
			err := board.Validate(b)
			if tc.ok != (err == nil) {
				t.Errorf("기대 %v, 결과 %v", tc.ok, err)
			}
		})
	}

	consts := loadJSON(t, filepath.Join(contentDir(), "examples", "constants.json")).(map[string]any)
	factor := func(c map[string]any, name string) map[string]any {
		return s11Obj(s11Obj(s11Obj(s11Obj(c["scores"])["source_risk"])["factors"])[name])
	}
	for _, tc := range []struct {
		name   string
		mutate func(c map[string]any)
		ok     bool
	}{
		{"점수 모델 예제는 통과한다", func(map[string]any) {}, true},
		{"구간과 단위 점수를 함께 쓰지 않는다", func(c map[string]any) { factor(c, "multi_device")["per"] = 5 }, false},
		{"단위 점수에는 max_points가 있어야 한다", func(c map[string]any) { delete(factor(c, "high_severity"), "max_points") }, false},
		{"항목 점수는 100까지", func(c map[string]any) {
			s11Obj(s11Arr(factor(c, "wide_probe")["tiers"])[0])["points"] = 150
		}, false},
		{"모델 상한은 100까지", func(c map[string]any) { s11Obj(s11Obj(c["scores"])["source_risk"])["max"] = 1000 }, false},
		{"항목에 label이 없다", func(c map[string]any) { delete(factor(c, "ddos_party"), "label") }, false},
	} {
		t.Run("constants/"+tc.name, func(t *testing.T) {
			c := s11Clone(t, consts)
			tc.mutate(c)
			err := constants.Validate(c)
			if tc.ok != (err == nil) {
				t.Errorf("기대 %v, 결과 %v", tc.ok, err)
			}
		})
	}
}

// TestS11ExamplesAgree는 V21~V28 가운데 레지스트리 없이 볼 수 있는 것을 예제 전체에 대해 본다(생성기 A 후속의 견본).
func TestS11ExamplesAgree(t *testing.T) {
	ws := s11Widgets(t)
	consts := loadJSON(t, filepath.Join(contentDir(), "examples", "constants.json")).(map[string]any)
	scores := s11Obj(consts["scores"])

	for id, w := range ws {
		qs := s11Queries(w)
		viz := s11Obj(w["viz"])
		src := s11Obj(w["source"])

		// V28 질의 예산.
		if n := s11QueryCount(w); n > 3 {
			t.Errorf("%s: 질의 %d개 — 위젯 하나는 3개 이하(SC2-N2, V28)", id, n)
		}
		if b := s11Obj(viz["baseline"]); b != nil {
			if lw, ok := b["last_week"].(bool); (!ok || lw) && s11Str(src["compare"]) == "previous_period" {
				t.Errorf("%s: baseline.last_week와 compare previous_period를 함께 쓴다(V28)", id)
			}
			if len(s11Arr(src["inputs"])) > 0 {
				t.Errorf("%s: 기준선 위젯에 보조 질의가 있다(V28)", id)
			}
		}

		// V21 이름·참조·순환.
		for _, in := range s11Arr(src["inputs"]) {
			if s11Str(s11Obj(in)["id"]) == "main" {
				t.Errorf("%s: 보조 질의 ID로 main을 쓸 수 없다(V21)", id)
			}
		}
		if len(qs) != 1+len(s11Arr(src["inputs"])) {
			t.Errorf("%s: 보조 질의 ID가 겹친다(V21)", id)
		}
		for where, ref := range s11Refs(w) {
			if _, ok := qs[ref]; !ok {
				t.Errorf("%s: %s가 없는 질의 %q를 가리킨다(V21)", id, where, ref)
			}
		}
		for q, d := range s11Depth(qs) {
			if d < 0 || d > 2 {
				t.Errorf("%s: 질의 %s의 의존 깊이 %d — 순환 없이 2까지(V21)", id, q, d)
			}
		}
		for qid, q := range qs {
			if a := s11Obj(s11Obj(q["time"])["anchor"]); a != nil {
				if s11Str(qs[s11Str(a["input"])]["kind"]) != "search" {
					t.Errorf("%s: %s의 기준 행 질의는 검색 원천이어야 한다(V21)", id, qid)
				}
			}
		}

		// V22 타일 reduce.
		if s11Str(viz["kind"]) == "stat" && s11Str(src["kind"]) == "stats" {
			ts := s11AggKind(src) == "time_series"
			if _, has := viz["reduce"]; ts != has {
				t.Errorf("%s: 시계열 원천의 stat은 reduce가 있어야 하고 그 밖에는 없어야 한다(V22)", id)
			}
		}
		if viz["baseline"] != nil && s11Str(src["from"]) == "attacks" {
			t.Errorf("%s: 기준선은 records 원천에만(V22)", id)
		}

		// V23 점수.
		if sc := s11Obj(viz["score"]); sc != nil {
			model := s11Obj(s11Obj(scores[s11Str(sc["model"])])["factors"])
			if model == nil {
				t.Errorf("%s: 점수 모델 %q가 constants.json scores에 없다(V23)", id, sc["model"])
			}
			joined := map[string]bool{}
			for _, c := range s11Arr(sc["columns"]) {
				name := s11Str(s11Obj(c)["name"])
				if joined[name] {
					t.Errorf("%s: 이은 칸 %q가 겹친다(V23)", id, name)
				}
				joined[name] = true
			}
			for _, f := range s11Arr(sc["factors"]) {
				fo := s11Obj(f)
				if model != nil && model[s11Str(fo["factor"])] == nil {
					t.Errorf("%s: 항목 %q가 모델에 없다(V23)", id, fo["factor"])
				}
				var cols []any
				if c := fo["column"]; c != nil {
					cols = append(cols, c)
				}
				cols = append(cols, s11Arr(fo["max"])...)
				cols = append(cols, s11Arr(fo["ratio"])...)
				for _, c := range cols {
					if !joined[s11Str(c)] {
						t.Errorf("%s: 항목 %q의 칸 %q가 이은 칸이 아니다(V23)", id, fo["factor"], c)
					}
				}
			}
			if s11Str(viz["kind"]) != "top_table" {
				t.Errorf("%s: score는 top_table에만(V23)", id)
			}
		}

		// V24 단계.
		if s11Str(viz["kind"]) == "chain" {
			seen := map[string]bool{}
			for _, st := range s11Arr(viz["stages"]) {
				sid := s11Str(s11Obj(st)["id"])
				if seen[sid] {
					t.Errorf("%s: 단계 ID %q가 겹친다(V24)", id, sid)
				}
				seen[sid] = true
			}
		}

		// V25 전중후·겹치기.
		switch s11Str(viz["kind"]) {
		case "phase_compare":
			a := s11Obj(s11Obj(src["time"])["anchor"])
			if s11AggKind(src) != "time_series" || a == nil || (a["part"] != nil && a["part"] != "span") {
				t.Errorf("%s: phase_compare는 time_series 원천 + time.anchor(part span)(V25)", id)
			}
		case "layers":
			for i, l := range s11Arr(viz["layers"]) {
				in := s11Str(s11Obj(l)["input"])
				if in == "" {
					in = "main"
				}
				if s11AggKind(qs[in]) != "time_series" {
					t.Errorf("%s: 층 %d의 질의 %s가 time_series가 아니다(V25)", id, i, in)
				}
				if s11Obj(s11Obj(l)["chart"])["baseline"] != nil {
					t.Errorf("%s: 층에 baseline을 두지 않는다(V25)", id)
				}
			}
			if sh := s11Obj(viz["shade"]); sh != nil && s11Str(qs[s11Str(sh["input"])]["kind"]) != "search" {
				t.Errorf("%s: 음영 질의는 검색 원천(V25)", id)
			}
		case "heatmap_week":
			agg := s11Obj(src["aggregation"])
			if s11Str(agg["kind"]) != "time_series" || s11Str(agg["interval"]) != "1h" || src["auto_interval"] == true {
				t.Errorf("%s: heatmap_week 원천은 time_series 1h, auto_interval 거짓(V26)", id)
			}
		}

		// V26 행 추이·순위 변화.
		if rt := s11Obj(viz["row_trend"]); rt != nil {
			q := qs[s11Str(rt["input"])]
			key := s11Str(rt["key"])
			if s11AggKind(q) != "time_series" || !containsAny(s11Arr(s11Obj(q["aggregation"])["group_by"]), key) {
				t.Errorf("%s: row_trend 질의는 time_series + group_by에 %s(V26)", id, key)
			}
			okThen := false
			for _, th := range s11Arr(q["then"]) {
				tho := s11Obj(th)
				if s11Str(tho["input"]) == "main" && s11Str(tho["column"]) == key {
					okThen = true
				}
			}
			if !okThen {
				t.Errorf("%s: row_trend 질의에 then %s ← main이 없다(V26)", id, key)
			}
		}
		if viz["rank_change"] == true && s11Str(src["compare"]) != "previous_period" {
			t.Errorf("%s: rank_change는 compare previous_period가 있어야 한다(V26)", id)
		}

		// V27 칩.
		if sdt := s11Str(s11Obj(w["scope"])["device_type"]); sdt != "" && w["device_types"] != nil {
			if dts := s11Arr(w["device_types"]); len(dts) != 1 || s11Str(dts[0]) != sdt {
				t.Errorf("%s: scope.device_type이 있으면 device_types는 그 하나(V27)", id)
			}
		}
	}

	// 탭 머리 "!"의 위젯은 기준선이 있는 stat(V22).
	paths, _ := filepath.Glob(filepath.Join(contentDir(), "examples", "boards", "*.json"))
	sawOutside := false
	for _, p := range paths {
		b := loadJSON(t, p).(map[string]any)
		for _, v := range s11Arr(b["views"]) {
			bg := s11Obj(s11Obj(v)["badge"])
			if s11Str(bg["when"]) != "outside_baseline" {
				continue
			}
			sawOutside = true
			w := ws[s11Str(bg["widget"])]
			if s11Str(s11Obj(w["viz"])["kind"]) != "stat" || s11Obj(w["viz"])["baseline"] == nil {
				t.Errorf("%s: badge when outside_baseline의 위젯 %s는 baseline이 있는 stat이어야 한다(V22)", b["id"], bg["widget"])
			}
		}
	}
	if !sawOutside {
		t.Error("badge when outside_baseline 예제가 없다(탭 머리 \"!\")")
	}
}

func containsAny(list []any, s string) bool {
	for _, x := range list {
		if s11Str(x) == s {
			return true
		}
	}
	return false
}

// TestS11ExamplesCoverNewShapes는 S11 칸마다 예제가 하나 이상 있는지 본다 — H·J가 예제로 구현을 시험한다.
func TestS11ExamplesCoverNewShapes(t *testing.T) {
	ws := s11Widgets(t)
	seen := map[string]bool{}
	for _, w := range ws {
		viz := s11Obj(w["viz"])
		src := s11Obj(w["source"])
		seen["viz:"+s11Str(viz["kind"])] = true
		for _, k := range []string{"baseline", "delta_polarity", "reduce", "spark", "score", "row_trend", "rank_change"} {
			if viz[k] != nil {
				seen[k] = true
			}
		}
		for _, k := range []string{"inputs", "then", "bind", "time"} {
			if src[k] != nil {
				seen[k] = true
			}
		}
		for _, in := range s11Arr(src["inputs"]) {
			for _, k := range []string{"then", "bind", "scope"} {
				if s11Obj(in)[k] != nil {
					seen["input."+k] = true
				}
			}
		}
		if w["device_types"] != nil {
			seen["device_types"] = true
		}
	}
	want := []string{
		"viz:heatmap_week", "viz:chain", "viz:phase_compare", "viz:layers",
		"baseline", "delta_polarity", "reduce", "spark", "score", "row_trend", "rank_change",
		"inputs", "then", "bind", "time", "input.then", "input.bind", "input.scope", "device_types",
	}
	var missing []string
	for _, k := range want {
		if !seen[k] {
			missing = append(missing, k)
		}
	}
	sort.Strings(missing)
	if len(missing) > 0 {
		t.Errorf("S11 칸을 쓰는 예제가 없다: %s", strings.Join(missing, ", "))
	}
}

// TestS11ContentAPI는 펼친 응답(content.yaml)이 S11 칸을 **선택 속성으로** 담는지 본다. 필수로 두면 S11 펼치기 전 server의
// 응답(ContentApiTest가 이 파일로 대조한다)이 깨진다.
func TestS11ContentAPI(t *testing.T) {
	raw, err := os.ReadFile(filepath.Join(openapiDir(), "content.yaml"))
	if err != nil {
		t.Fatal(err)
	}
	text := string(raw)
	for _, want := range []string{
		"    WidgetInput:", "    WidgetDeviceTypes:", "    QueryThenList:", "    QueryBindList:", "    QueryTimeOrNull:",
		"        input_fields:", "          enum: [nonzero, outside_baseline]", "          enum: [declared, query, category, none]",
		"x-json-schema: ../content/widget.schema.json#/$defs/Then",
		"x-json-schema: ../content/widget.schema.json#/$defs/QueryTime",
	} {
		if !strings.Contains(text, want) {
			t.Errorf("content.yaml에 %q가 없다", want)
		}
	}
	for _, want := range []string{
		"required: [kind, request, auto_interval, compare]",
		"required: [widget, tone, range, refresh_s]",
		"required: [id, spec_ref, title, question, basis, availability, source, viz, drilldown]",
	} {
		if !strings.Contains(text, want) {
			t.Errorf("content.yaml의 옛 필수 목록이 바뀌었다(새 칸은 선택이어야 한다): %q", want)
		}
	}
	// badge.when 값은 콘텐츠 형식(board.schema.json ViewBadge.when)과 같다.
	var b struct {
		Defs map[string]struct {
			Properties map[string]struct {
				Enum []string `json:"enum"`
			} `json:"properties"`
		} `json:"$defs"`
	}
	if err := json.Unmarshal(readFileT(t, filepath.Join(contentDir(), "board.schema.json")), &b); err != nil {
		t.Fatal(err)
	}
	if got := b.Defs["ViewBadge"].Properties["when"].Enum; strings.Join(got, ",") != "nonzero,outside_baseline" {
		t.Errorf("board.schema.json ViewBadge.when = %v", got)
	}
}
