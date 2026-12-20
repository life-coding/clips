package main

import (
	"bufio"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
)

// run-bench.sh가 실제로 쓰는 단계 결과 형식을 리포트가 읽는지 본다.
//
// 다른 리포트 테스트는 결과 파일을 Go(writeJSON)로 만들어서, 셸이 쓰는 JSON이 깨져도
// 잡지 못했다. I1 WSL 재측정(2026-12-03)에서 write_step의 `$10`이 "$1 다음에 0"으로
// 풀려 파일 경로가 JSON에 들어갔고, 리포트는 그 파일을 조용히 버려 §3.1 적재 표와 D1
// 지속 최대 eps·유실률이 비었다. 여기서는 run-bench.sh의 write_step 함수를 그대로 떼어
// bash로 돌린다.

// stepScript는 run-bench.sh에서 write_step 함수 정의만 떼어 낸다.
func stepScript(t *testing.T) string {
	t.Helper()
	f, err := os.Open(filepath.Join("package", "run-bench.sh"))
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = f.Close() }() //nolint:errcheck // 읽기 전용
	var b strings.Builder
	in := false
	sc := bufio.NewScanner(f)
	for sc.Scan() {
		l := sc.Text()
		if strings.HasPrefix(l, "write_step()") {
			in = true
		}
		if in {
			b.WriteString(l + "\n")
			if l == "}" {
				return b.String()
			}
		}
	}
	t.Fatal("run-bench.sh에서 write_step()을 찾지 못했다")
	return ""
}

// runSteps는 write_step을 bash로 돌린다. 파일 이름은 dir 기준 상대 경로로 넘긴다 —
// Windows에서 bash가 Git bash든 WSL이든 경로를 바꾸지 않아도 되게.
func runSteps(t *testing.T, dir, calls string) {
	t.Helper()
	bash, err := exec.LookPath("bash")
	if err != nil {
		t.Skip("bash가 없다")
	}
	cmd := exec.Command(bash, "-s") //nolint:gosec // G204: 테스트가 정한 고정 스크립트
	cmd.Dir = dir
	cmd.Stdin = strings.NewReader("set -eu\n" + stepScript(t) + calls)
	if out, err := cmd.CombinedOutput(); err != nil {
		t.Fatalf("bash: %v\n%s", err, out)
	}
}

const streamFrag = `"failed_events": 0, "reconnects": 0, "retries": 0, "truncated_frames": 2, "slow_writes": 2`

// writeShellRun은 I1 WSL 재측정(2026-12-03) 숫자로 run-bench.sh 형식의 결과 폴더를 만든다.
func writeShellRun(t *testing.T, run string) {
	t.Helper()
	must := func(err error) {
		t.Helper()
		if err != nil {
			t.Fatal(err)
		}
	}
	for _, d := range []string{"d1/go", "d1/java", "d3/clickhouse"} {
		must(os.MkdirAll(filepath.Join(run, d), 0o755))
	}
	must(writeJSON(filepath.Join(run, "env.json"), EnvReport{OS: "Linux", CPUs: 12}))
	runSteps(t, run, `
DRAINED=true
DRAIN_SECONDS=80; STORED=2063912
write_step d1/go/max.result.json 60 2063912 0 0 0 0 0 0 '`+streamFrag+`'
DRAIN_SECONDS=13; STORED=2608837
write_step d1/go/steady.result.json 60 544925 2063912 20000 0 0 0 0 '`+streamFrag+`'
DRAIN_SECONDS=62; STORED=2666612
write_step d1/java/max.result.json 60 2666612 0 0 0 0 0 0 '`+streamFrag+`'
DRAIN_SECONDS=10; STORED=3866612
write_step d1/java/steady.result.json 60 1200000 2666612 20000 0 0 0 0 '`+streamFrag+`'
DRAIN_SECONDS=40; STORED=1000000
write_step d3/clickhouse/1d.load.json 13.217 1000000 0 0 223148993 1610866120 1000000 0 '`+streamFrag+`'
`)
	gen := `{"actual_eps": 8000, "generated_events_total": 500000, "send_errors_total": 0, "elapsed_seconds": 65,
 "stream": {"slow_writes_total": 0, "retries_total": 0, "reconnects_total": 0, "truncated_frames_total": 0, "failed_events_total": 0}}`
	// 실제 watch처럼 ingest 지표 계열을 둔다(GC·단계별 p99가 없으면 D1 표가 빈다).
	st := `{"n": 2, "max": 4, "median": 3}`
	watch := `{"procs": {"ingest": {"samples": 2, "rss_bytes": {"n": 2, "max": 104857600}, "cpu_percent": {"n": 2, "median": 50}}},
 "targets": {"ingest": {"series": {"go_gc_pause_p99_ms": ` + st + `, "jvm_gc_pause_p99_ms": ` + st + `,
  "stages[parse].p99_ms": ` + st + `, "stages[journal_append].p99_ms": ` + st + `, "stages[store_insert].p99_ms": ` + st + `}}}}`
	for _, lang := range []string{"go", "java"} {
		for _, ph := range []string{"max", "steady"} {
			must(os.WriteFile(filepath.Join(run, "d1", lang, ph+".gen-NGFW.json"), []byte(gen), 0o644))
			must(os.WriteFile(filepath.Join(run, "d1", lang, ph+".watch.json"), []byte(watch), 0o644))
		}
	}
	d3 := filepath.Join(run, "d3", "clickhouse")
	must(os.WriteFile(filepath.Join(d3, "1d.load.gen-NGFW.json"), []byte(gen), 0o644))
	for _, f := range []string{"1d.query.json", "1d.fresh.json", "1d.watch.json"} {
		must(os.WriteFile(filepath.Join(d3, f), []byte(`{}`), 0o644))
	}
}

func TestRunBenchStepFormatIsRead(t *testing.T) {
	run := filepath.Join(t.TempDir(), "r1")
	writeShellRun(t, run)
	r, err := loadRun(run)
	if err != nil {
		t.Fatal(err)
	}
	if len(r.Warnings) != 0 {
		t.Fatalf("run-bench.sh 형식을 읽지 못했다: %q", r.Warnings)
	}
	s := r.D3["clickhouse"].Spans[0].Load
	if s == nil || s.Stored != 1000000 || s.Target != 1000000 || s.FailedEvents == nil || s.TruncatedFrames != 2 {
		t.Fatalf("1d.load.json = %+v", s)
	}

	var md strings.Builder
	if err := writeMarkdown(&md, "t", []*runData{r}); err != nil {
		t.Fatal(err)
	}
	out := md.String()
	for _, want := range []string{
		"| clickhouse | 1d | 1000000 | 18791 | 212.8 MiB | 223.1 |",  // 1,000,000 / (13.217 + 40)
		"| " + metricDocs["d1.e2e_eps"].Label + " | 14742 | 21857 |", // 2,063,912 / (60 + 80), 2,666,612 / (60 + 62)
		"| " + metricDocs["d1.loss"].Label + " | 0.0000% | 0.0000% |",
	} {
		if !strings.Contains(out, want) {
			t.Errorf("리포트에 %q가 없다", want)
		}
	}
	if strings.Contains(out, "원자료 경고") {
		t.Error("온전한 원자료인데 경고가 있다")
	}
}

// 결과 파일이 깨지면 조용히 —로 두지 않고 경고와 "원자료 없음" 행을 남긴다.
func TestReportWarnsOnBrokenStepFile(t *testing.T) {
	run := filepath.Join(t.TempDir(), "r1")
	writeShellRun(t, run)
	// 고치기 전 write_step이 쓴 모양: `, <파일 경로>0}`
	for _, f := range []string{"d1/go/max.result.json", "d3/clickhouse/1d.load.json"} {
		p := filepath.Join(run, f)
		b, err := os.ReadFile(p)
		if err != nil {
			t.Fatal(err)
		}
		bad := strings.Replace(string(b), ", "+streamFrag+"}", ", "+p+"0}", 1)
		if err := os.WriteFile(p, []byte(bad), 0o644); err != nil {
			t.Fatal(err)
		}
	}
	r, err := loadRun(run)
	if err != nil {
		t.Fatal(err)
	}
	var md strings.Builder
	if err := writeMarkdown(&md, "t", []*runData{r}); err != nil {
		t.Fatal(err)
	}
	out := md.String()
	for _, want := range []string{
		"## ⚠ 원자료 경고",
		"`d1/go/max.result.json`가 올바른 JSON이 아니다",
		"`d3/clickhouse/1d.load.json`가 올바른 JSON이 아니다",
		"| clickhouse | 1d | — | — | — | — | — | **원자료 없음**",
		"**go: 원자료에 값이 없어 —로 둔 칸:** 지속 최대 eps",
	} {
		if !strings.Contains(out, want) {
			t.Errorf("리포트에 %q가 없다", want)
		}
	}
	if strings.Contains(out, "**java: 원자료에 값이 없어") {
		t.Error("온전한 java 결과에 빈 칸 경고가 붙었다")
	}
}

// 단계 결과에 전송 기록이 없으면 loggen 요약에서 더해 채운다. 장비 하나라도 기록이 없으면 채우지 않는다.
func TestFillStreamFromGens(t *testing.T) {
	g := func(failed, re int64) loggenSummary {
		return loggenSummary{Stream: &loggenStream{FailedEvents: failed, Reconnects: re, SlowWrites: 1}}
	}
	s := &stepResult{}
	fillStream(s, []loggenSummary{g(3, 1), g(4, 0)})
	if s.FailedEvents == nil || *s.FailedEvents != 7 || s.Reconnects != 1 || s.SlowWrites != 2 {
		t.Errorf("채운 값 = %+v", s)
	}
	s = &stepResult{}
	fillStream(s, []loggenSummary{g(3, 1), {}})
	if s.FailedEvents != nil {
		t.Error("기록이 없는 장비가 있으면 채우지 않는다")
	}
	keep := int64(9)
	s = &stepResult{FailedEvents: &keep}
	fillStream(s, []loggenSummary{g(3, 1)})
	if *s.FailedEvents != 9 {
		t.Error("단계 결과에 이미 있으면 그대로 둔다")
	}
}
