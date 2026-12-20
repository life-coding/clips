package verify

// S13 계약 검사: 집계 뒤 조건 having, 지표 percentile, 원천 attacks의 time_series(spec/ir/README.md §3.3·§3.5·§3.6, §4 4.13·4.16·4.17).
// 모양과 예제끼리의 일치만 본다. 필드 타입이 필요한 검사(4.16 리터럴 타입, 4.17 필드 타입)는 실행 계층(H)이 한다.

import (
	"encoding/json"
	"fmt"
	"path/filepath"
	"strings"
	"testing"
)

const s13Range = `"time_range":{"from":"2026-12-08T00:00:00Z","to":"2026-12-09T00:00:00Z"}`

func s13Agg(body string) string {
	return `{"version":"v0",` + s13Range + `,"aggregation":` + body + `}`
}

func TestS13SchemaShapes(t *testing.T) {
	c := newIRCompiler(t)
	agg, err := c.Compile(schemaID(t, "aggregation.schema.json"))
	if err != nil {
		t.Fatal(err)
	}
	groupBy := func(metrics, extra string) string {
		return s13Agg(`{"kind":"group_by","fields":["src_ip"],"metrics":` + metrics + extra + `,"limit":10}`)
	}
	having := func(cond string) string {
		return groupBy(`[{"op":"distinct_count","field":"dst_port","alias":"ports"}]`, `,"having":[`+cond+`]`)
	}
	cases := []struct {
		name string
		doc  string
		ok   bool
	}{
		{"having 수 비교", having(`{"key":"ports","op":"gte","value":{"type":"int64","value":20}}`), true},
		{"having 시각 비교", having(`{"key":"first","op":"gte","value":{"type":"timestamp","value":"2026-12-08T00:00:00Z"}}`), true},
		{"having 조건 4개까지", having(strings.Repeat(`{"key":"ports","op":"gt","value":{"type":"int64","value":1}},`, 4) +
			`{"key":"ports","op":"gt","value":{"type":"int64","value":1}}`), false},
		{"having 비어 있음", groupBy(`[{"op":"count"}]`, `,"having":[]`), false},
		{"having op는 비교만", having(`{"key":"ports","op":"in","value":{"type":"int64","value":20}}`), false},
		{"having 값은 타입 있는 리터럴", having(`{"key":"ports","op":"gte","value":20}`), false},
		{"having key가 없다", having(`{"op":"gte","value":{"type":"int64","value":20}}`), false},
		{"having은 group_by에만(time_series)", s13Agg(`{"kind":"time_series","interval":"1h","metrics":[{"op":"count"}],` +
			`"having":[{"key":"count","op":"gt","value":{"type":"int64","value":1}}]}`), false},
		{"having은 group_by에만(top_n)", s13Agg(`{"kind":"top_n","field":"src_ip","limit":10,` +
			`"having":[{"key":"count","op":"gt","value":{"type":"int64","value":1}}]}`), false},
		{"percentile", groupBy(`[{"op":"percentile","field":"bytes","p":95}]`, ``), true},
		{"percentile 정확·별칭", groupBy(`[{"op":"percentile","field":"bytes","p":50,"approximate":false,"alias":"median"}]`, ``), true},
		{"percentile p는 1~99", groupBy(`[{"op":"percentile","field":"bytes","p":100}]`, ``), false},
		{"percentile p는 정수", groupBy(`[{"op":"percentile","field":"bytes","p":99.9}]`, ``), false},
		{"percentile에 p가 없다", groupBy(`[{"op":"percentile","field":"bytes"}]`, ``), false},
		{"percentile에 field가 없다", groupBy(`[{"op":"percentile","p":95}]`, ``), false},
		{"p는 percentile에만", groupBy(`[{"op":"avg","field":"bytes","p":95}]`, ``), false},
		{"옛 지표는 그대로", groupBy(`[{"op":"count"},{"op":"distinct_count","field":"src_ip","approximate":false},{"op":"avg","field":"bytes"}]`, ``), true},
		{"count에 field 금지는 그대로", groupBy(`[{"op":"count","field":"bytes"}]`, ``), false},
		{"top_n 순위 지표로 percentile", s13Agg(`{"kind":"top_n","field":"app","limit":5,"metric":{"op":"percentile","field":"bytes","p":95}}`), true},
		{"attacks 시계열", `{"version":"v0","source":"attacks",` + s13Range + `,"aggregation":{"kind":"time_series","interval":"1d","metrics":[{"op":"count"}]}}`, true},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			var doc any
			if err := json.Unmarshal([]byte(tc.doc), &doc); err != nil {
				t.Fatalf("JSON: %v", err)
			}
			err := agg.Validate(doc)
			if tc.ok != (err == nil) {
				t.Errorf("기대 %v, 결과 %v", tc.ok, err)
			}
		})
	}
}

// s13MetricName은 지표의 결과 칸 이름(README §5)이다.
func s13MetricName(m map[string]any) string {
	if a := s11Str(m["alias"]); a != "" {
		return a
	}
	f := s11Str(m["field"])
	switch op := s11Str(m["op"]); op {
	case "count":
		return "count"
	case "distinct_count":
		return "distinct_" + f
	case "percentile":
		return fmt.Sprintf("p%v_%s", m["p"], f)
	default:
		return op + "_" + f
	}
}

// TestS13ExamplesAgree는 IR 예제의 having key가 지표 칸이고(차원 아님, 4.16), 정렬 키가 결과 칸이며,
// percentile 기본 이름 규칙(p<p>_<field>)으로 정렬할 수 있는지 본다. having·percentile·attacks 시계열 예제가 하나씩 있어야 한다.
func TestS13ExamplesAgree(t *testing.T) {
	paths, err := filepath.Glob(filepath.Join(irDir(), "examples", "*", "*.json"))
	if err != nil {
		t.Fatal(err)
	}
	seen := map[string]bool{}
	for _, p := range paths {
		var doc map[string]any
		dec := json.NewDecoder(strings.NewReader(string(readFileT(t, p))))
		if err := dec.Decode(&doc); err != nil {
			t.Fatal(err)
		}
		agg := s11Obj(doc["aggregation"])
		if agg == nil {
			continue
		}
		name := filepath.Base(p)
		dims := map[string]bool{}
		for _, f := range s11Arr(agg["fields"]) {
			dims[s11Str(f)] = true
		}
		metrics := map[string]bool{}
		for _, m := range s11Arr(agg["metrics"]) {
			mo := s11Obj(m)
			metrics[s13MetricName(mo)] = true
			if s11Str(mo["op"]) == "percentile" {
				seen["percentile"] = true
			}
		}
		for _, h := range s11Arr(agg["having"]) {
			seen["having"] = true
			key := s11Str(s11Obj(h)["key"])
			if dims[key] || !metrics[key] {
				t.Errorf("%s: having key %q는 지표 칸이어야 한다(4.16)", name, key)
			}
		}
		for _, k := range s11Arr(agg["sort"]) {
			key := s11Str(s11Obj(k)["key"])
			if !dims[key] && !metrics[key] {
				t.Errorf("%s: 정렬 키 %q가 결과 칸이 아니다", name, key)
			}
		}
		if doc["source"] == "attacks" && s11Str(agg["kind"]) == "time_series" {
			seen["attacks_time_series"] = true
		}
	}
	for _, k := range []string{"having", "percentile", "attacks_time_series"} {
		if !seen[k] {
			t.Errorf("S13 예제에 %s가 없다", k)
		}
	}
}
