package verify

// S12 계약 검사: IR 원천 entities(spec/ir/README.md §3.4, sources.json), 콘텐츠 되돌아보기 기간·기간 안 조건(§4.29),
// 사건 띠(§4.31), 행 꼬리표(§4.32). 모양과 예제끼리의 일치만 본다. 레지스트리가 필요한 뜻 검사는 생성기(V29~V32, A 후속)가 본다.

import (
	"encoding/json"
	"path/filepath"
	"strings"
	"testing"
)

// TestS12EntitiesSource는 원천 entities의 이름 규칙(뜻이 같으면 레코드 이름, 아니면 entity_ 접두어)과 키·시간·집계를 본다.
func TestS12EntitiesSource(t *testing.T) {
	var doc struct {
		Sources map[string]s8Source `json:"sources"`
	}
	if err := json.Unmarshal(readFileT(t, filepath.Join(irDir(), "sources.json")), &doc); err != nil {
		t.Fatal(err)
	}
	src, ok := doc.Sources["entities"]
	if !ok {
		t.Fatal("sources.json에 entities가 없다")
	}
	model, aliases := loadS8Model(t)
	types := map[string]string{}
	for _, f := range src.Fields {
		types[f.Name] = f.Type
		switch {
		case f.Reuse != "":
			if f.Reuse != f.Name {
				t.Errorf("%s: reuse는 같은 이름이어야 한다(%s)", f.Name, f.Reuse)
			}
			m, ok := model[f.Name]
			if !ok || m.typ != f.Type {
				t.Errorf("%s: 레코드 필드와 타입이 다르다(레지스트리 %v, 원천 %s)", f.Name, m, f.Type)
			}
		case !strings.HasPrefix(f.Name, "entity_"):
			t.Errorf("%s: 개체 단위 칸은 entity_ 접두어", f.Name)
		default:
			if _, clash := model[f.Name]; clash || aliases[f.Name] {
				t.Errorf("%s: 레지스트리에 같은 이름이 있다 — 이름 하나가 원천에 따라 뜻이 바뀐다", f.Name)
			}
		}
	}
	for _, k := range src.Key {
		if _, ok := types[k]; !ok {
			t.Errorf("키 %s가 필드에 없다", k)
		}
	}
	for _, k := range []string{src.Time.Start, src.Time.End} {
		if types[k] != "timestamp" {
			t.Errorf("시간 칸 %s가 timestamp가 아니다", k)
		}
	}
	for _, k := range src.AggregationKinds {
		if k == "time_series" {
			t.Error("entities는 time_series를 받지 않는다(README §4 4.13)")
		}
	}
	if types["entity_ip"] != "ip" || types["entity_port"] != "int32" {
		t.Errorf("entity_ip·entity_port 타입: %s·%s", types["entity_ip"], types["entity_port"])
	}
}

func TestS12SchemaShapes(t *testing.T) {
	c := newContentCompiler(t)
	widget := compileContent(t, c, "widget.schema.json")
	ws := s11Widgets(t)
	viz := func(w map[string]any) map[string]any { return s11Obj(w["viz"]) }
	src := func(w map[string]any) map[string]any { return s11Obj(w["source"]) }

	cases := []struct {
		name   string
		base   string
		mutate func(w map[string]any)
		ok     bool
	}{
		{"되돌아보기 예제는 통과한다", "ips.first_seen_signatures", func(map[string]any) {}, true},
		{"lookback은 1d~90d", "ips.first_seen_signatures", func(w map[string]any) { src(w)["time"] = map[string]any{"lookback": "91d"} }, false},
		{"lookback은 날 단위", "ips.first_seen_signatures", func(w map[string]any) { src(w)["time"] = map[string]any{"lookback": "720h"} }, false},
		{"anchor와 lookback을 함께 쓰지 않는다", "ips.first_seen_signatures", func(w map[string]any) {
			src(w)["time"] = map[string]any{"lookback": "30d", "anchor": map[string]any{"input": "a", "start": "s", "end": "e"}}
		}, false},
		{"time이 비면 거절", "ips.first_seen_signatures", func(w map[string]any) { src(w)["time"] = map[string]any{} }, false},
		{"within_range는 참만", "ips.first_seen_signatures", func(w map[string]any) {
			viz(w)["row_filter"] = map[string]any{"column": "first_seen", "within_range": false}
		}, false},
		{"within_range와 다른 비교를 함께 쓰지 않는다", "ips.first_seen_signatures", func(w map[string]any) {
			viz(w)["row_filter"] = map[string]any{"column": "first_seen", "within_range": true, "gte": 1}
		}, false},
		{"원천 entities", "ips.first_seen_signatures", func(w map[string]any) { src(w)["from"] = "entities" }, true},
		{"꼬리표 예제는 통과한다", "fw.scan_sources", func(map[string]any) {}, true},
		{"꼬리표 값 모양", "fw.scan_sources", func(w map[string]any) {
			s11Obj(s11Arr(s11Obj(viz(w)["tags"])["rules"])[0])["value"] = "Port Scan"
		}, false},
		{"꼬리표 규칙에 when이 없다", "fw.scan_sources", func(w map[string]any) {
			delete(s11Obj(s11Arr(s11Obj(viz(w)["tags"])["rules"])[0]), "when")
		}, false},
		{"꼬리표 tone 모르는 값", "fw.scan_sources", func(w map[string]any) {
			s11Obj(s11Arr(s11Obj(viz(w)["tags"])["rules"])[0])["tone"] = "danger"
		}, false},
		{"꼬리표 규칙은 6개까지", "fw.scan_sources", func(w map[string]any) {
			tags := s11Obj(viz(w)["tags"])
			rules := s11Arr(tags["rules"])
			tags["rules"] = append(append(rules, rules...), rules...)
		}, false},
		{"사건 띠 예제는 통과한다", "entity.ip_event_strip", func(map[string]any) {}, true},
		{"사건 띠에 lane이 없다", "entity.ip_event_strip", func(w map[string]any) { delete(viz(w), "lane") }, false},
		{"사건 띠 구간 막대", "entity.ip_event_strip", func(w map[string]any) {
			viz(w)["spans"] = map[string]any{"input": "attacks", "start": "attack_started_at", "end": "attack_last_seen",
				"open_when": map[string]any{"column": "attack_state", "equals": "open"}, "label": "zone", "lane_label": "DDoS 공격"}
		}, true},
		{"구간 막대에 줄 이름이 없다", "entity.ip_event_strip", func(w map[string]any) {
			viz(w)["spans"] = map[string]any{"input": "attacks", "start": "attack_started_at", "end": "attack_last_seen"}
		}, false},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			base, ok := ws[tc.base]
			if !ok {
				t.Fatalf("예제 %s가 없다", tc.base)
			}
			w := s11Clone(t, base)
			tc.mutate(w)
			err := widget.Validate(w)
			if tc.ok != (err == nil) {
				t.Errorf("기대 %v, 결과 %v", tc.ok, err)
			}
		})
	}
}

// TestS12ExamplesAgree는 V29·V31·V32 가운데 레지스트리 없이 볼 수 있는 것을 예제 전체에 대해 본다(생성기 A 후속의 견본).
func TestS12ExamplesAgree(t *testing.T) {
	seen := map[string]bool{}
	for id, w := range s11Widgets(t) {
		viz := s11Obj(w["viz"])
		src := s11Obj(w["source"])
		agg := s11Obj(src["aggregation"])
		metrics := map[string]map[string]any{}
		for _, m := range s11Arr(agg["metrics"]) {
			mo := s11Obj(m)
			if a := s11Str(mo["alias"]); a != "" {
				metrics[a] = mo
			}
		}

		// V29 되돌아보기.
		for qid, q := range s11Queries(w) {
			if s11Str(s11Obj(q["time"])["lookback"]) == "" {
				continue
			}
			seen["lookback"] = true
			if s11AggKind(q) == "time_series" || s11Str(q["compare"]) == "previous_period" || viz["baseline"] != nil {
				t.Errorf("%s: %s의 lookback은 time_series·compare·기준선과 쓰지 않는다(V29)", id, qid)
			}
		}
		if rf := s11Obj(viz["row_filter"]); rf != nil && rf["within_range"] == true {
			seen["within_range"] = true
			m := metrics[s11Str(rf["column"])]
			if m == nil || (s11Str(m["op"]) != "min" && s11Str(m["op"]) != "max") || s11Str(m["field"]) != "event_time" {
				t.Errorf("%s: within_range 칸 %v는 시각 지표(min·max(event_time))여야 한다(V29)", id, rf["column"])
			}
		}

		// V31 사건 띠.
		if s11Str(viz["kind"]) == "event_strip" {
			seen["event_strip"] = true
			var lim float64
			switch v := agg["limit"].(type) {
			case float64:
				lim = v
			case json.Number:
				lim, _ = v.Float64()
			}
			if s11AggKind(src) != "time_series" || !containsAny(s11Arr(agg["group_by"]), s11Str(viz["lane"])) || lim == 0 || lim > 8 {
				t.Errorf("%s: event_strip 원천은 time_series + group_by에 lane + limit ≤ 8(V31)", id)
			}
		}

		// V32 꼬리표.
		if tags := s11Obj(viz["tags"]); tags != nil {
			seen["tags"] = true
			name := s11Str(tags["name"])
			labels := map[string]string{}
			for _, r := range s11Arr(tags["rules"]) {
				ro := s11Obj(r)
				v, l := s11Str(ro["value"]), s11Str(ro["label"])+"/"+s11Str(ro["tone"])
				if prev, ok := labels[v]; ok && prev != l {
					t.Errorf("%s: 꼬리표 값 %s의 label·tone이 규칙마다 다르다(V32)", id, v)
				}
				labels[v] = l
				for _, c := range s11Arr(ro["when"]) {
					if s11Str(s11Obj(c)["column"]) == name {
						t.Errorf("%s: 꼬리표 조건이 꼬리표 칸 자신을 본다(V32)", id)
					}
				}
			}
			if containsAny(s11Arr(agg["fields"]), name) || metrics[name] != nil {
				t.Errorf("%s: 꼬리표 이름 %s가 원천 칸과 겹친다(V32)", id, name)
			}
		}
	}
	for _, k := range []string{"lookback", "within_range", "event_strip", "tags"} {
		if !seen[k] {
			t.Errorf("S12 예제에 %s가 없다", k)
		}
	}
}
