package main

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// 리포트가 쓰는 모든 지표 키와 질의 이름에 설명이 있어야 한다.
func TestEveryMetricKeyHasDoc(t *testing.T) {
	var keys []string
	for _, ks := range [][]string{envKeys, d1Keys, d3LoadKeys, d3ResKeys, queryColKeys, stabilityKeys, weightKeys, reproKeys} {
		keys = append(keys, ks...)
	}
	// tools/internal/queryset의 cases와 Q11. 질의를 더하면 여기와 metricDocs에 함께 넣는다.
	for _, q := range []string{"Q1", "Q2", "Q3", "Q4", "Q5", "Q6", "Q7", "Q7.sig", "Q7.dev", "Q8.5m", "Q8.1d", "Q9", "Q10", "Q11", "Q12"} {
		keys = append(keys, queryDocKey(q))
	}
	for _, k := range keys {
		d, ok := metricDocs[k]
		if !ok {
			t.Errorf("%s: 설명이 없다", k)
			continue
		}
		if d.Label == "" || d.Stage == "" || d.Meaning == "" || d.Read == "" {
			t.Errorf("%s: 빈 칸이 있다: %+v", k, d)
		}
		if strings.Contains(d.Label+d.Meaning+d.Read, "|") {
			t.Errorf("%s: 표를 깨는 '|'가 있다", k)
		}
	}
}

// writeFullRun은 I1 WSL 1차 측정(2026-12-03)의 숫자를 본뜬 결과 폴더를 만든다.
func writeFullRun(t *testing.T, run string) {
	t.Helper()
	must := func(err error) {
		t.Helper()
		if err != nil {
			t.Fatal(err)
		}
	}
	rot := true
	must(os.MkdirAll(run, 0o755))
	must(writeJSON(filepath.Join(run, "env.json"), EnvReport{OS: "Ubuntu", Kernel: "6.18-microsoft-standard-WSL2",
		CPUs: 12, MemTotalBytes: 31 << 30, Rotational: &rot}))
	ingest := func(cpu, rssMiB float64) *WatchReport {
		return &WatchReport{Procs: map[string]*ProcSeries{"ingest": {
			CPUPercent: &SeriesStat{N: 1, Median: cpu, Mean: cpu, Max: cpu},
			RSSBytes:   &SeriesStat{N: 1, Max: rssMiB * (1 << 20)},
		}}}
	}
	for _, l := range []struct {
		lang          string
		recv, cpu, rs float64
		stored        int64
	}{{"go", 100046, 18, 277, 1310160}, {"java", 74691, 31, 1404, 1240020}} {
		d := filepath.Join(run, "d1", l.lang)
		must(os.MkdirAll(d, 0o755))
		must(writeJSON(filepath.Join(d, "max.result.json"),
			stepResult{Seconds: 60, Drained: true, Sent: l.stored, Stored: l.stored}))
		must(writeJSON(filepath.Join(d, "steady.result.json"), stepResult{Seconds: 60, Drained: true, Sent: 1000, Stored: 1000}))
		must(writeJSON(filepath.Join(d, "max.gen-NGFW.json"), loggenSummary{ActualEPS: fv(l.recv)}))
		must(writeJSON(filepath.Join(d, "max.watch.json"), ingest(l.cpu, l.rs)))
	}
	q := func(name, kind string, p50 float64, rows int64) QueryStat {
		return QueryStat{Name: name, ID: strings.Split(name, ".")[0], Kind: kind, Samples: 20,
			ClientP50: fv(p50), ClientP95: fv(p50 * 1.1), ReturnedRows: &rows}
	}
	for _, e := range []struct {
		eng            string
		stored, bytes  int64
		loadSec, fresh float64
		q1, q7, dash   float64
	}{{"clickhouse", 997737, 209737000, 67.9, 2148, 328.4, 84.1, 648}, {"lucene", 1000000, 607100000, 87.3, 2200, 123.9, 1832.3, 4853}} {
		d := filepath.Join(run, "d3", e.eng)
		must(os.MkdirAll(d, 0o755))
		must(writeJSON(filepath.Join(d, "1d.load.json"), stepResult{Seconds: e.loadSec, Drained: true,
			Sent: e.stored, Stored: e.stored, Target: 1000000, StoreBytes: e.bytes}))
		must(writeJSON(filepath.Join(d, "1d.fresh.json"), FreshnessReport{LagP50: fv(1200), LagP95: fv(e.fresh)}))
		must(writeJSON(filepath.Join(d, "1d.query.json"), QueryReport{
			Queries:   []QueryStat{q("Q1", "search", e.q1, 100), q("Q7", "stats", e.q7, 10)},
			Dashboard: &DashboardStat{Samples: 5, DashboardP50: fv(e.dash), DashboardP95: fv(e.dash * 1.1)}}))
		must(writeJSON(filepath.Join(d, "restart.json"), restartResult{Process: "x", UpSeconds: 1, CaughtUpSeconds: 2, CaughtUp: true}))
	}
}

func buildReport(t *testing.T, runs ...string) string {
	t.Helper()
	out := filepath.Join(t.TempDir(), "report.md")
	args := []string{}
	for _, r := range runs {
		args = append(args, "-results", r)
	}
	if err := reportCommand(append(args, "-out", out), os.Stderr); err != nil {
		t.Fatal(err)
	}
	b, err := os.ReadFile(out)
	if err != nil {
		t.Fatal(err)
	}
	return string(b)
}

// 리포트의 모든 결과 표 바로 아래(다음 제목·다음 결과 표 전)에 지표 설명이 있어야 한다.
func TestEveryResultTableIsExplained(t *testing.T) {
	dir := t.TempDir()
	r1, r2 := filepath.Join(dir, "r1"), filepath.Join(dir, "r2")
	writeFullRun(t, r1)
	writeFullRun(t, r2)
	md := buildReport(t, r1, r2)
	if strings.Contains(md, missingDoc) {
		t.Errorf("설명이 없는 지표가 있다:\n%s", md)
	}
	explainHead := strings.SplitN(explainHeader, "\n", 2)[0]
	lines := strings.Split(md, "\n")
	tables := 0
	for i := 0; i < len(lines); i++ {
		if !strings.HasPrefix(lines[i], "|") || (i > 0 && strings.HasPrefix(lines[i-1], "|")) {
			continue
		}
		if lines[i] == explainHead {
			continue
		}
		tables++
		explained := false
		for j := i + 1; j < len(lines); j++ {
			l := lines[j]
			if l == "**지표 설명**" {
				explained = true
				break
			}
			if strings.HasPrefix(l, "#") || (strings.HasPrefix(l, "|") && !strings.HasPrefix(lines[j-1], "|") && l != explainHead) {
				break
			}
		}
		if !explained {
			t.Errorf("결과 표에 지표 설명이 없다: %s", lines[i])
		}
	}
	// 환경, D1, 적재, 자원, 질의(1d), 안정성, 판정, 재현성
	if tables != 8 {
		t.Errorf("결과 표 %d개, 8개를 기대했다", tables)
	}
	for _, s := range []string{
		"## 0. 이 리포트 읽는 법", "① loggen",
		"같은 양을 저장하는 데 디스크를 ClickHouse가 Lucene보다 약 2.9배 적게 쓴다",
		"언어보다 저장 단계(ClickHouse)가 병목이기 때문일 수 있다",
		"코어 하나로 처리하는 양(코어당 eps)은 Go가 Java보다 약 1.8배 많다",
		"두 언어 모두 보낸 로그를 하나도 잃지 않았다",
		"clickhouse 1d는 목표 건수만큼 다 들어가지 않았다",
		"검색 질의 1개 중 Lucene이 1개, ClickHouse가 0개에서 빨랐다",
		"근거 숫자로 더 나은 쪽: 검색 응답 Lucene, 통계 응답 ClickHouse",
		"모든 지표의 변동폭이 10% 안이다",
		"WSL(윈도 안에서 도는 리눅스)에서 쟀다",
	} {
		if !strings.Contains(md, s) {
			t.Errorf("리포트에 %q가 없다", s)
		}
	}
}

// 값이 없거나 비교 상대가 없으면 비교 문장을 내지 않는다.
func TestSummarySkipsWithoutValues(t *testing.T) {
	if got := compareSentence("ClickHouse", nil, "Lucene", fv(1), true, "", "적다"); got != "" {
		t.Errorf("값이 없으면 빈 문장: %q", got)
	}
	if got := compareSentence("ClickHouse", fv(100), "Lucene", fv(105), true, "", "적다"); got != "비슷하다" {
		t.Errorf("10%% 안의 차이는 비슷하다: %q", got)
	}
	if got := d1Summary(d1Metrics{E2EEPS: fv(1)}, d1Metrics{}); len(got) != 0 {
		t.Errorf("한쪽만 있으면 비교하지 않는다: %v", got)
	}
	r := &runData{D3: map[string]*d3Data{"clickhouse": {Spans: []*d3Span{{Span: "1d"}}}, "lucene": {Spans: []*d3Span{{Span: "30d"}}}}}
	if got := d3LoadSummary(r); len(got) != 0 {
		t.Errorf("기간이 다르면 비교하지 않는다: %v", got)
	}
	if got := commas(1234567); got != "1,234,567" {
		t.Errorf("commas = %q", got)
	}
}
