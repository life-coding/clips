package main

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestQuantileNearestRank(t *testing.T) {
	if quantile(nil, 0.5) != nil {
		t.Fatal("표본이 없으면 nil이어야 한다(0과 모른다를 섞지 않는다)")
	}
	v := []float64{5, 1, 4, 2, 3}
	if got := *quantile(v, 0.5); got != 3 {
		t.Errorf("p50 = %v", got)
	}
	if got := *quantile(v, 0.95); got != 5 {
		t.Errorf("p95 = %v", got)
	}
	if got := *quantile(v, 1); got != 5 {
		t.Errorf("max = %v", got)
	}
	if v[0] != 5 {
		t.Error("입력을 정렬해 버렸다")
	}
}

// flatten은 배열 원소를 id·stage 같은 이름으로 첨자를 단다(순서가 바뀌어도 같은 계열).
func TestFlattenNamesArrayElements(t *testing.T) {
	doc := `{"stages":[{"stage":"parse","p99_ms":1.5},{"stage":"store_insert","p99_ms":null}],
		"resources":{"rss_bytes":100,"ok":true},"x":[3]}`
	var v any
	dec := json.NewDecoder(strings.NewReader(doc))
	dec.UseNumber()
	if err := dec.Decode(&v); err != nil {
		t.Fatal(err)
	}
	got := map[string]float64{}
	flatten("", v, func(p string, x float64) { got[p] = x })
	want := map[string]float64{"stages[parse].p99_ms": 1.5, "resources.rss_bytes": 100, "resources.ok": 1, "x[0]": 3}
	for k, w := range want {
		if got[k] != w {
			t.Errorf("%s = %v, want %v (전체 %v)", k, got[k], w, got)
		}
	}
	if _, ok := got["stages[store_insert].p99_ms"]; ok {
		t.Error("null은 표본이 아니다")
	}
}

func TestLossAndEndToEnd(t *testing.T) {
	s := &stepResult{Seconds: 10, DrainSeconds: 10, Drained: true, Sent: 1000, Stored: 1990, StoredBefore: 1000}
	if got := *lossRatio(s); got < 0.0099 || got > 0.0101 {
		t.Errorf("유실률 = %v", got)
	}
	if got := *endToEndEPS(s); got != 49.5 {
		t.Errorf("저장 완료 eps = %v", got)
	}
	s.Drained = false
	if lossRatio(s) != nil {
		t.Error("밀림이 안 끝났으면 유실률을 모른다")
	}
}

// 최소 결과 폴더로 리포트가 끝까지 만들어지는지(빈 칸은 —) 본다.
func TestReportFromMinimalRun(t *testing.T) {
	dir := t.TempDir()
	run := filepath.Join(dir, "r1")
	must := func(err error) {
		t.Helper()
		if err != nil {
			t.Fatal(err)
		}
	}
	must(os.MkdirAll(filepath.Join(run, "d1", "go"), 0o755))
	must(os.MkdirAll(filepath.Join(run, "d3", "clickhouse"), 0o755))
	must(writeJSON(filepath.Join(run, "env.json"), EnvReport{OS: "Linux", CPUs: 4}))
	must(writeJSON(filepath.Join(run, "d1", "go", "max.result.json"),
		stepResult{Seconds: 10, Drained: true, Sent: 100, Stored: 100}))
	must(os.WriteFile(filepath.Join(run, "d1", "go", "max.gen-XTG.json"),
		[]byte(`{"actual_eps": 10, "generated_events_total": 100, "send_errors_total": 0}`), 0o644))
	p50 := 3.0
	must(writeJSON(filepath.Join(run, "d3", "clickhouse", "1d.load.json"),
		stepResult{Seconds: 5, Drained: true, Sent: 50, Stored: 50, StoreBytes: 5000}))
	must(writeJSON(filepath.Join(run, "d3", "clickhouse", "1d.query.json"), QueryReport{
		Queries: []QueryStat{{Name: "Q1", ID: "Q1", Samples: 3, ClientP50: &p50, ClientP95: &p50},
			{Name: "Q4", ID: "Q4", Errors: 3, LastError: "HTTP 422: x|y"}}}))
	out := filepath.Join(dir, "report.md")
	must(reportCommand([]string{"-results", run, "-results", run, "-out", out}, os.Stderr))
	b, err := os.ReadFile(out)
	must(err)
	md := string(b)
	for _, s := range []string{"## 2. ingest 언어", "| clickhouse | 1d | 50 |", "100.0", "Q4는 실행하지 못했다",
		"## 6. 재현성", "0.0%", "HTTP 422: x/y"} {
		if !strings.Contains(md, s) {
			t.Errorf("리포트에 %q가 없다", s)
		}
	}
}
