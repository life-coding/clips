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

// I1 WSL 측정(2026-12-03) D3 clickhouse 1d 재현: 목표 1,000,000건 중 loggen 쓰기 제한 시간에
// 걸린 20배치의 뒷부분이 나가지 않아 997,737건만 들어갔다. 성공 배치만 센 sent(994,860)와
// 비교하면 "예"로 보였다. 목표와 비교해 모자람과 원인(전송 실패)을 드러내야 한다.
func TestLoadDoneComparesWithTarget(t *testing.T) {
	s := &stepResult{Drained: true, Sent: 994860, Stored: 997737, Target: 1000000, SendErrors: 20}
	if got, want := loadDone(s), "**아니오: 2263건 모자람** (loggen 전송 실패 20배치)"; got != want {
		t.Errorf("loadDone = %q, want %q", got, want)
	}
	s = &stepResult{Drained: true, Sent: 1000000, Stored: 1000000, Target: 1000000}
	if got := loadDone(s); got != "예" {
		t.Errorf("목표만큼 들어갔으면 예: %q", got)
	}
	// loggen 전송 기록이 있으면 배치 수 대신 건 단위로 원인을 적는다.
	failed := int64(300)
	s = &stepResult{Drained: true, Sent: 999700, Stored: 999700, Target: 1000000, SendErrors: 2,
		FailedEvents: &failed, Reconnects: 3}
	if got, want := loadDone(s), "**아니오: 300건 모자람** (loggen이 끝내 못 보낸 300건, 연결이 끊겨 다시 연결 3번)"; got != want {
		t.Errorf("loadDone = %q, want %q", got, want)
	}
	zero := int64(0)
	s = &stepResult{Drained: true, Sent: 1000000, Stored: 999990, Target: 1000000, FailedEvents: &zero}
	if got, want := loadDone(s), "**아니오: 10건 모자람** (loggen은 모두 보냈다 — 수신·저장 쪽을 본다)"; got != want {
		t.Errorf("loadDone = %q, want %q", got, want)
	}
	// 수신이 밀려 기다렸지만 다 들어갔으면 예다. 기다림은 한눈에 보기에서 따로 말한다.
	s = &stepResult{Drained: true, Sent: 1000000, Stored: 1000000, Target: 1000000, FailedEvents: &zero, SlowWrites: 20}
	if got := loadDone(s); got != "예" {
		t.Errorf("기다렸어도 다 들어갔으면 예: %q", got)
	}
	r := &runData{D3: map[string]*d3Data{"clickhouse": {Spans: []*d3Span{{Span: "1d", Load: s}}}}}
	if lines := loadCompleteness(r); len(lines) != 1 || !strings.Contains(lines[0], "5초 넘게 기다린 쓰기 20번") {
		t.Errorf("기다림 설명 = %q", lines)
	}
	// 목표가 없는 옛 결과(target 필드 없음)는 보낸 수와 비교한다.
	s = &stepResult{Drained: true, Sent: 100, Stored: 90}
	if got := loadDone(s); got != "**아니오: 10건 모자람**" {
		t.Errorf("목표 없음: %q", got)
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
	must(os.WriteFile(filepath.Join(run, "d1", "go", "max.gen-NGFW.json"),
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
