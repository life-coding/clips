package main

import (
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"io/fs"
	"math"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
)

// `bench report`는 run-bench.sh가 남긴 결과 폴더를 I1 리포트(Markdown)로 묶는다.
// 폴더 구조는 tools/bench/package/run-bench.sh 머리말이 정한다. 같은 환경에서 두 번 돈
// 폴더를 함께 주면 재현성(변동폭) 절을 쓴다. 결과 표마다 붙는 쉬운 설명(한눈에 보기·지표
// 설명)은 explain.go가 만든다.
//
// 판정 점수는 계산하지 않는다. 가중치(docs/architecture.md §13.4)를 점수로 바꾸는 식이
// 정해져 있지 않아서, 항목별 근거 숫자만 나란히 놓고 점수 칸은 사람이 채운다.

// stepResult는 run-bench.sh가 적재·부하 단계마다 쓰는 결과다.
type stepResult struct {
	Seconds      float64 `json:"seconds"`       // 보낸 시간
	DrainSeconds float64 `json:"drain_seconds"` // 보내기가 끝난 뒤 저장소에 다 들어갈 때까지
	Drained      bool    `json:"drained"`       // 제한 시간 안에 다 들어갔는지
	Sent         int64   `json:"sent"`
	Stored       int64   `json:"stored"` // 단계 끝의 저장소 누적 건수
	StoredBefore int64   `json:"stored_before"`
	TargetEPS    int64   `json:"target_eps"`
	StoreBytes   int64   `json:"store_bytes"`   // 단계 끝의 저장소 디스크 사용량
	JournalBytes int64   `json:"journal_bytes"` // 단계 끝의 Journal 디스크 사용량
	Target       int64   `json:"target"`        // 적재 단계의 목표 건수. 0이면 목표가 없다(시간을 정해 돈 단계)
	SendErrors   int64   `json:"send_errors"`   // loggen 전송 실패 배치 수

	// 아래는 loggen TCP 전송의 기다림·재연결 기록(모든 장비 합, send.StreamStats)이다.
	// FailedEvents가 nil이면 기록이 없는 옛 결과다(그때는 SendErrors로 원인을 적는다).
	FailedEvents    *int64 `json:"failed_events"`    // 재연결·시간 상한을 넘겨 끝내 못 보낸 건수
	Reconnects      int64  `json:"reconnects"`       // 다시 연결에 성공한 횟수
	Retries         int64  `json:"retries"`          // 다시 연결을 시도한 횟수(실패 포함)
	TruncatedFrames int64  `json:"truncated_frames"` // 끊긴 연결에 앞부분만 나간 프레임 수(새 연결로 다시 보냄)
	SlowWrites      int64  `json:"slow_writes"`      // 수신이 밀려 쓰기 한 번이 5초를 넘긴 횟수
}

type loggenSummary struct {
	ActualEPS  *float64 `json:"actual_eps"`
	Generated  int64    `json:"generated_events_total"`
	SendErrors int64    `json:"send_errors_total"`
	Elapsed    float64  `json:"elapsed_seconds"`
	// Stream은 TCP 전송 기록이다(loggen --json의 stream). 옛 loggen이면 nil이다.
	Stream *loggenStream `json:"stream"`
}

type loggenStream struct {
	FailedEvents    int64 `json:"failed_events_total"`
	Reconnects      int64 `json:"reconnects_total"`
	Retries         int64 `json:"retries_total"`
	TruncatedFrames int64 `json:"truncated_frames_total"`
	SlowWrites      int64 `json:"slow_writes_total"`
}

// fillStream은 단계 결과에 loggen 전송 기록이 없으면 장비별 loggen 요약에서 더해 채운다.
// 단계 결과는 run-bench.sh가 loggen 요약을 더해 만든 사본이라 원본에서 다시 더해도 같다.
// 장비 하나라도 기록이 없으면 채우지 않는다(일부만 더한 값은 "0건 실패"로 오해된다).
func fillStream(s *stepResult, gs []loggenSummary) {
	if s == nil || s.FailedEvents != nil || len(gs) == 0 {
		return
	}
	var t loggenStream
	for _, g := range gs {
		if g.Stream == nil {
			return
		}
		t.FailedEvents += g.Stream.FailedEvents
		t.Reconnects += g.Stream.Reconnects
		t.Retries += g.Stream.Retries
		t.TruncatedFrames += g.Stream.TruncatedFrames
		t.SlowWrites += g.Stream.SlowWrites
	}
	s.FailedEvents = &t.FailedEvents
	s.Reconnects, s.Retries, s.TruncatedFrames, s.SlowWrites = t.Reconnects, t.Retries, t.TruncatedFrames, t.SlowWrites
}

type restartResult struct {
	Process         string  `json:"process"`
	UpSeconds       float64 `json:"up_seconds"`        // kill -9 뒤 재시작 → 지표 API 응답
	CaughtUpSeconds float64 `json:"caught_up_seconds"` // 재시작 → 검색 지연이 기준 아래로
	CaughtUp        bool    `json:"caught_up"`
}

func reportCommand(args []string, stderr *os.File) error {
	fs := flag.NewFlagSet("bench report", flag.ContinueOnError)
	fs.SetOutput(stderr)
	var dirs kvFlag
	fs.Var(&dirs, "results", "결과 폴더 (한두 번). 두 번 주면 재현성 절을 쓴다")
	out := fs.String("out", "", "Markdown 경로 (필수)")
	title := fs.String("title", "I1 측정 리포트", "제목")
	if err := fs.Parse(args); err != nil {
		return err
	}
	if len(dirs) == 0 || len(dirs) > 2 || *out == "" {
		return errors.New("-results 한두 개와 -out이 필요하다")
	}
	runs := make([]*runData, 0, len(dirs))
	for _, d := range dirs {
		r, err := loadRun(d)
		if err != nil {
			return err
		}
		runs = append(runs, r)
	}
	var buf strings.Builder
	if err := writeMarkdown(&buf, *title, runs); err != nil {
		return err
	}
	return os.WriteFile(*out, []byte(buf.String()), 0o600)
}

// runData는 결과 폴더 하나를 읽은 것이다. 없는 파일은 nil로 둔다 — 단계 일부만 돈
// 폴더(예: D1만)도 리포트를 만들 수 있게 한다.
//
// 다만 돈 단계(d1/<언어>, d3/<엔진> 폴더가 있다)의 결과 파일이 없거나 깨졌으면 Warnings에
// 적는다. 리포트는 그 칸을 —로 두되 "원자료 경고" 절에 까닭을 쓴다 — 조용히 —로 두면
// 측정을 안 한 것과 원자료가 깨진 것을 가를 수 없다(I1 WSL 재측정 2026-12-03).
type runData struct {
	Dir      string
	Env      *EnvReport
	Config   string
	D1       map[string]*d1Data // 언어 → 결과
	D3       map[string]*d3Data // 엔진 → 결과
	Warnings []string
}

func (r *runData) warnf(format string, a ...any) {
	r.Warnings = append(r.Warnings, fmt.Sprintf(format, a...))
}

// rel은 경고에 쓸 결과 폴더 안의 상대 경로다.
func (r *runData) rel(path string) string {
	if p, err := filepath.Rel(r.Dir, path); err == nil {
		return filepath.ToSlash(p)
	}
	return path
}

type d1Data struct {
	Max, Steady         *stepResult
	MaxGen, SteadyGen   []loggenSummary
	MaxWatch, SteadyWch *WatchReport
}

type d3Span struct {
	Span      string
	Load      *stepResult
	Query     *QueryReport
	Fresh     *FreshnessReport
	LoadWatch *WatchReport
}

type d3Data struct {
	Spans   []*d3Span
	Restart *restartResult
}

func loadRun(dir string) (*runData, error) {
	if fi, err := os.Stat(dir); err != nil || !fi.IsDir() {
		return nil, fmt.Errorf("결과 폴더가 아니다: %s", dir)
	}
	r := &runData{Dir: dir, D1: map[string]*d1Data{}, D3: map[string]*d3Data{}}
	r.Env = readOpt[EnvReport](filepath.Join(dir, "env.json"))
	if b, err := os.ReadFile(filepath.Join(dir, "bench.conf.used")); err == nil { //nolint:gosec // G304: 명령줄로 받은 결과 폴더 안의 고정 이름
		r.Config = string(b)
	}
	for _, lang := range []string{"go", "java"} {
		d := filepath.Join(dir, "d1", lang)
		if _, err := os.Stat(d); err != nil {
			continue
		}
		dd := &d1Data{
			Max: readWarn[stepResult](r, filepath.Join(d, "max.result.json"), true), MaxGen: readGens(r, d, "max"),
			MaxWatch: readWarn[WatchReport](r, filepath.Join(d, "max.watch.json"), true),
			Steady:   readWarn[stepResult](r, filepath.Join(d, "steady.result.json"), true), SteadyGen: readGens(r, d, "steady"),
			SteadyWch: readWarn[WatchReport](r, filepath.Join(d, "steady.watch.json"), true),
		}
		fillStream(dd.Max, dd.MaxGen)
		fillStream(dd.Steady, dd.SteadyGen)
		r.D1[lang] = dd
	}
	for _, eng := range []string{"clickhouse", "lucene"} {
		d := filepath.Join(dir, "d3", eng)
		if _, err := os.Stat(d); err != nil {
			continue
		}
		// 재시작 측정은 RESTART_TEST=0이면 없다. 없는 것은 경고하지 않고 깨진 것만 경고한다.
		dd := &d3Data{Restart: readWarn[restartResult](r, filepath.Join(d, "restart.json"), false)}
		ents, err := os.ReadDir(d)
		if err != nil {
			return nil, err
		}
		var spans []string
		for _, e := range ents {
			if s, ok := strings.CutSuffix(e.Name(), ".load.json"); ok {
				spans = append(spans, s)
			}
		}
		if len(spans) == 0 {
			r.warnf("`%s`에 적재 결과(`<기간>.load.json`)가 하나도 없다 — 이 엔진의 D3 표가 빈다", r.rel(d))
		}
		sort.Slice(spans, func(i, j int) bool { return spanDays(spans[i]) < spanDays(spans[j]) })
		for _, s := range spans {
			sp := &d3Span{Span: s,
				Load:      readWarn[stepResult](r, filepath.Join(d, s+".load.json"), true),
				Query:     readWarn[QueryReport](r, filepath.Join(d, s+".query.json"), true),
				Fresh:     readWarn[FreshnessReport](r, filepath.Join(d, s+".fresh.json"), true),
				LoadWatch: readWarn[WatchReport](r, filepath.Join(d, s+".watch.json"), true),
			}
			fillStream(sp.Load, readGens(r, d, s+".load"))
			dd.Spans = append(dd.Spans, sp)
		}
		r.D3[eng] = dd
	}
	return r, nil
}

func spanDays(s string) int {
	n, err := strconv.Atoi(strings.TrimSuffix(s, "d"))
	if err != nil {
		return 0
	}
	return n
}

// readOpt는 JSON 파일을 읽는다. 없거나 깨졌으면 nil이다(까닭을 남기지 않는다 — 있어도 되고
// 없어도 되는 파일에만 쓴다).
func readOpt[T any](path string) *T {
	b, err := os.ReadFile(path) //nolint:gosec // G304: 결과 폴더 안의 고정 이름
	if err != nil {
		return nil
	}
	var v T
	if json.Unmarshal(b, &v) != nil {
		return nil
	}
	return &v
}

// readWarn은 readOpt와 같되 읽지 못한 까닭을 r.Warnings에 남긴다. need가 참이면 파일이
// 없는 것도 경고다(그 단계를 돌았으면 있어야 하는 파일).
func readWarn[T any](r *runData, path string, need bool) *T {
	b, err := os.ReadFile(path) //nolint:gosec // G304: 결과 폴더 안의 고정 이름
	if err != nil {
		if need || !errors.Is(err, fs.ErrNotExist) {
			r.warnf("`%s`가 없다(또는 읽을 수 없다) — 이 파일에서 오는 칸은 —다", r.rel(path))
		}
		return nil
	}
	var v T
	if err := json.Unmarshal(b, &v); err != nil {
		r.warnf("`%s`가 올바른 JSON이 아니다(%v) — 이 파일에서 오는 칸은 —다", r.rel(path), err)
		return nil
	}
	return &v
}

func readGens(r *runData, dir, phase string) []loggenSummary {
	// Glob의 오류는 패턴이 잘못됐을 때뿐이고 패턴은 고정이다.
	m, err := filepath.Glob(filepath.Join(dir, phase+".gen-*.json"))
	if err != nil {
		return nil
	}
	if len(m) == 0 {
		r.warnf("`%s`에 loggen 요약(`%s.gen-<장비>.json`)이 없다 — 수신 eps 등 loggen에서 오는 칸은 —다", r.rel(dir), phase)
	}
	var out []loggenSummary
	for _, p := range m {
		if g := readWarn[loggenSummary](r, p, true); g != nil {
			out = append(out, *g)
		}
	}
	return out
}

// ---- 지표 계산 (리포트와 재현성 절이 같은 식을 쓴다) ----

func sumEPS(gs []loggenSummary) *float64 {
	if len(gs) == 0 {
		return nil
	}
	t := 0.0
	for _, g := range gs {
		if g.ActualEPS != nil {
			t += *g.ActualEPS
		}
	}
	return &t
}

// endToEndEPS는 저장소까지 들어간 건수 / (보낸 시간 + 밀린 것을 다 넣는 시간)이다.
// "지속 최대 eps"를 이 값으로 정의한 이유: 수신만 빠르고 저장이 못 따라가면 밀린 양이
// 끝없이 쌓여 지속할 수 없다. 받는 속도가 아니라 끝까지 들어간 속도를 본다.
func endToEndEPS(s *stepResult) *float64 {
	if s == nil || s.Seconds <= 0 {
		return nil
	}
	v := float64(s.Stored-s.StoredBefore) / (s.Seconds + s.DrainSeconds)
	return &v
}

func lossRatio(s *stepResult) *float64 {
	if s == nil || s.Sent <= 0 || !s.Drained {
		return nil
	}
	v := 1 - float64(s.Stored-s.StoredBefore)/float64(s.Sent)
	return &v
}

// series는 watch 결과에서 경로가 suffix로 끝나는 계열 중 첫 번째를 찾는다.
func series(w *WatchReport, target, suffix string) *SeriesStat {
	if w == nil {
		return nil
	}
	t := w.Targets[target]
	if t == nil {
		return nil
	}
	keys := make([]string, 0, len(t.Series))
	for k := range t.Series {
		keys = append(keys, k)
	}
	sort.Strings(keys)
	for _, k := range keys {
		if strings.HasSuffix(k, suffix) && t.Series[k].N > 0 {
			return t.Series[k]
		}
	}
	return nil
}

// storeCost는 §3.2의 저장 비용 세 칸(a 저장소, b ingest-go, c 합계)이다.
type storeCost struct {
	rss, cpu [3]*float64
	approx   bool // c가 표본별 합이 아니라 각자 값의 합이다
	legacy   bool // ClickHouse a를 watchdog 부모로 잰 이전 결과라 버렸다
}

// storeCostOf는 질의 중 watch에서 저장 비용을 고른다. 이전 형식(max_procs 없음)의
// ClickHouse store는 watchdog 부모를 쟀으므로(I1 WSL 1차) 쓰지 않는다.
func storeCostOf(w *WatchReport, eng string) storeCost {
	var c storeCost
	put := func(i int, rss, cpu *SeriesStat) {
		if v := maxOf(rss); v != nil {
			c.rss[i] = fv(*v / (1 << 20))
		}
		c.cpu[i] = medianOf(cpu)
	}
	store := procStat(w, "store")
	if store != nil && eng == "clickhouse" && store.MaxProcs == 0 && store.Samples > 0 {
		store, c.legacy = nil, true
	}
	if store != nil {
		put(0, store.RSSBytes, store.CPUPercent)
	}
	if in := procStat(w, "ingest"); in != nil {
		put(1, in.RSSBytes, in.CPUPercent)
	}
	if w != nil && w.Sums["storecost"] != nil {
		put(2, w.Sums["storecost"].RSSBytes, w.Sums["storecost"].CPUPercent)
		return c
	}
	if c.rss[0] != nil && c.rss[1] != nil {
		c.rss[2], c.approx = fv(*c.rss[0]+*c.rss[1]), true
	}
	if c.cpu[0] != nil && c.cpu[1] != nil {
		c.cpu[2], c.approx = fv(*c.cpu[0]+*c.cpu[1]), true
	}
	return c
}

func (c storeCost) cells(v [3]*float64) string {
	t := fmtF(v[2], 0)
	if c.approx && v[2] != nil {
		t = "≈" + t
	}
	return fmtF(v[0], 0) + " / " + fmtF(v[1], 0) + " / " + t
}

func (c storeCost) rssCell() string { return c.cells(c.rss) }
func (c storeCost) cpuCell() string { return c.cells(c.cpu) }

func (c storeCost) totalCell() string {
	r, u := fmtF(c.rss[2], 0), fmtF(c.cpu[2], 0)
	if c.approx {
		if c.rss[2] != nil {
			r = "≈" + r
		}
		if c.cpu[2] != nil {
			u = "≈" + u
		}
	}
	return r + " / " + u
}

func procStat(w *WatchReport, name string) *ProcSeries {
	if w == nil {
		return nil
	}
	return w.Procs[name]
}

func maxOf(s *SeriesStat) *float64 {
	if s == nil || s.N == 0 {
		return nil
	}
	v := s.Max
	return &v
}

func medianOf(s *SeriesStat) *float64 {
	if s == nil || s.N == 0 {
		return nil
	}
	v := s.Median
	return &v
}

func meanOf(s *SeriesStat) *float64 {
	if s == nil || s.N == 0 {
		return nil
	}
	v := s.Mean
	return &v
}

type d1Metrics struct {
	RecvEPS, E2EEPS, CPU, EPSPerCore, RSSMaxMB, GCp99, ParseP99, AppendP99, InsertP99, Loss, SteadyEPS *float64
}

func computeD1(lang string, d *d1Data) d1Metrics {
	var m d1Metrics
	m.RecvEPS = sumEPS(d.MaxGen)
	m.E2EEPS = endToEndEPS(d.Max)
	if p := procStat(d.MaxWatch, "ingest"); p != nil {
		m.CPU = medianOf(p.CPUPercent)
		if m.CPU != nil && *m.CPU > 0 && m.E2EEPS != nil {
			v := *m.E2EEPS / (*m.CPU / 100)
			m.EPSPerCore = &v
		}
	}
	// RSS·GC는 두 단계 중 큰 값. 최대 부하에서 메모리가 가장 크다.
	for _, w := range []*WatchReport{d.MaxWatch, d.SteadyWch} {
		if p := procStat(w, "ingest"); p != nil && p.RSSBytes != nil && p.RSSBytes.N > 0 {
			v := p.RSSBytes.Max / (1 << 20)
			if m.RSSMaxMB == nil || v > *m.RSSMaxMB {
				m.RSSMaxMB = &v
			}
		}
		gc := series(w, "ingest", "_gc_pause_p99_ms")
		if lang == "java" {
			gc = series(w, "ingest", "jvm_gc_pause_p99_ms")
		} else if s := series(w, "ingest", "go_gc_pause_p99_ms"); s != nil {
			gc = s
		}
		if v := maxOf(gc); v != nil && (m.GCp99 == nil || *v > *m.GCp99) {
			m.GCp99 = v
		}
	}
	// 처리 지연은 정속 단계의 단계별 p99 중앙값이다(최대 부하는 큐 대기가 지배한다).
	m.ParseP99 = medianOf(series(d.SteadyWch, "ingest", "[parse].p99_ms"))
	m.AppendP99 = medianOf(series(d.SteadyWch, "ingest", "[journal_append].p99_ms"))
	m.InsertP99 = medianOf(series(d.SteadyWch, "ingest", "[store_insert].p99_ms"))
	m.Loss = combinedLoss(d.Max, d.Steady)
	m.SteadyEPS = sumEPS(d.SteadyGen)
	return m
}

func combinedLoss(steps ...*stepResult) *float64 {
	var sent, stored int64
	for _, s := range steps {
		if s == nil || !s.Drained {
			return nil
		}
		sent += s.Sent
		stored += s.Stored - s.StoredBefore
	}
	if sent == 0 {
		return nil
	}
	v := 1 - float64(stored)/float64(sent)
	return &v
}

// ---- Markdown ----

func fmtF(p *float64, dec int) string {
	if p == nil || math.IsNaN(*p) || math.IsInf(*p, 0) {
		return "—"
	}
	return fmt.Sprintf("%.*f", dec, *p)
}

func fmtPct(p *float64) string {
	if p == nil {
		return "—"
	}
	return fmt.Sprintf("%.4f%%", *p*100)
}

func fmtBytes(n int64) string {
	if n <= 0 {
		return "—"
	}
	f := float64(n)
	for _, u := range []string{"B", "KiB", "MiB", "GiB"} {
		if f < 1024 {
			return fmt.Sprintf("%.1f %s", f, u)
		}
		f /= 1024
	}
	return fmt.Sprintf("%.1f TiB", f)
}

func fv(v float64) *float64 { return &v }

func writeMarkdown(w io.Writer, title string, runs []*runData) error {
	// w는 메모리 버퍼라 쓰기가 실패하지 않는다.
	p := func(format string, a ...any) { _, _ = fmt.Fprintf(w, format, a...) } //nolint:errcheck // 위 주석 참고
	r := runs[0]
	p("# %s\n\n", title)
	p("자동 생성: `bench report`. 결과 폴더: `%s`", filepath.Base(r.Dir))
	if len(runs) > 1 {
		p(", `%s`(재현성 비교)", filepath.Base(runs[1].Dir))
	}
	p("\n\n")
	p("> 이 리포트는 **근거 숫자**다. 판정(점수·ADR)은 사람이 한다. 같은 환경에서 잰 값끼리만 비교한다.\n\n")
	writeWarnings(p, runs)
	writeGuide(p)

	p("## 1. 환경\n\n")
	if e := r.Env; e != nil {
		rot := "—"
		if e.Rotational != nil {
			rot = map[bool]string{true: "HDD(회전)", false: "SSD(비회전)"}[*e.Rotational]
		}
		p("| 항목 | 값 |\n|---|---|\n")
		p("| OS / 커널 | %s / %s |\n| CPU | %s × %d |\n| 메모리 | %s |\n| 가상화 | %s |\n",
			e.OS, e.Kernel, e.CPUModel, e.CPUs, fmtBytes(e.MemTotalBytes), dash(e.Virtualized))
		p("| 데이터 디렉터리 | `%s` (%s, %s) |\n| 장치 | %s → %s %s, %s |\n| RAID(mdstat) | %s |\n\n",
			e.DataDir, e.FSType, e.Mount, e.Device, e.Disk, e.DiskModel, rot, mdSummary(e.MDStat))
		explainBlock(p, envSummary(e), envKeys...)
		if e.Lsblk != "" {
			p("<details><summary>lsblk</summary>\n\n```\n%s\n```\n</details>\n\n", e.Lsblk)
		}
	} else {
		p("env.json이 없다.\n\n")
	}
	if r.Config != "" {
		p("<details><summary>실행 조건 (bench.conf)</summary>\n\n```\n%s\n```\n</details>\n\n", strings.TrimSpace(r.Config))
	}

	p("## 2. ingest 언어 (D1): Go vs Java\n\n")
	if len(r.D1) == 0 {
		p("측정하지 않았다.\n\n")
	} else {
		p("같은 loggen 입력(TCP, 장비 종류별 리스너 4개)으로 잰다. 저장은 둘 다 내장 ClickHouse 소비자다.\n\n")
		p("| 지표 | Go | Java |\n|---|---|---|\n")
		mg, mj := d1For(r, "go"), d1For(r, "java")
		// 행 이름은 metricDocs에서 가져온다 — 표의 이름과 지표 설명이 어긋나지 않게.
		row := func(key string, f func(d1Metrics) string) {
			p("| %s | %s | %s |\n", metricDocs[key].Label, f(mg), f(mj))
		}
		row("d1.recv_eps", func(m d1Metrics) string { return fmtF(m.RecvEPS, 0) })
		row("d1.e2e_eps", func(m d1Metrics) string { return fmtF(m.E2EEPS, 0) })
		row("d1.cpu", func(m d1Metrics) string { return fmtF(m.CPU, 0) })
		row("d1.eps_per_core", func(m d1Metrics) string { return fmtF(m.EPSPerCore, 0) })
		row("d1.rss", func(m d1Metrics) string { return fmtF(m.RSSMaxMB, 0) })
		row("d1.gc_p99", func(m d1Metrics) string { return fmtF(m.GCp99, 1) })
		row("d1.steady_eps", func(m d1Metrics) string { return fmtF(m.SteadyEPS, 0) })
		row("d1.parse_p99", func(m d1Metrics) string { return fmtF(m.ParseP99, 2) })
		row("d1.append_p99", func(m d1Metrics) string { return fmtF(m.AppendP99, 2) })
		row("d1.insert_p99", func(m d1Metrics) string { return fmtF(m.InsertP99, 2) })
		row("d1.loss", func(m d1Metrics) string { return fmtPct(m.Loss) })
		p("\n")
		explainBlock(p, d1Summary(mg, mj), d1Keys...)
		for _, lang := range []string{"go", "java"} {
			if d := r.D1[lang]; d != nil && d.Max != nil && !d.Max.Drained {
				p("- %s: 최대 부하 뒤 제한 시간 안에 저장이 끝나지 않았다(밀림). 지속 최대 eps는 하한이다.\n", lang)
			}
		}
		for _, lang := range []string{"go", "java"} {
			if r.D1[lang] == nil {
				continue
			}
			if miss := d1Missing(lang, r.D1[lang], d1For(r, lang)); len(miss) > 0 {
				p("- **%s: 원자료에 값이 없어 —로 둔 칸:** %s (까닭은 맨 위 \"원자료 경고\")\n", lang, strings.Join(miss, ", "))
			}
		}
		p("- Java RSS에는 C3 runner 배치(약 400 MB 힙)가 들어 있다(E1). Go와 RSS를 비교할 때 이 몫을 감안한다.\n")
		p("- Go의 `store_insert` p99는 ingest가 내면 나오고, Java는 null이다(E1). 빈 칸은 \"모른다\"다.\n\n")
	}

	p("## 3. 저장소 (D3): ClickHouse vs Lucene\n\n")
	if len(r.D3) == 0 {
		p("측정하지 않았다.\n\n")
	} else {
		writeD3(p, r)
	}

	p("## 4. 판정 가중치 적용표 (docs/architecture.md §13.4)\n\n")
	writeWeights(p, r)

	p("## 5. capability 차이\n\n")
	writeCapability(p, r)

	p("## 6. 재현성\n\n")
	if len(runs) < 2 {
		p("결과 폴더가 하나라 변동폭을 내지 못했다. `run-bench.sh`는 기본으로 두 번 돈다(`REPEAT=2`).\n\n")
	} else {
		writeRepro(p, runs[0], runs[1])
	}

	p("## 7. 측정 한계\n\n")
	for _, l := range limits {
		p("- %s\n", l)
	}
	return nil
}

func dash(s string) string {
	if strings.TrimSpace(s) == "" {
		return "—"
	}
	return s
}

func mdSummary(s string) string {
	var lines []string
	for _, l := range strings.Split(s, "\n") {
		if strings.HasPrefix(l, "md") {
			lines = append(lines, strings.TrimSpace(l))
		}
	}
	if len(lines) == 0 {
		return "없음(소프트웨어 RAID 아님 — 하드웨어 RAID면 lsblk·컨트롤러로 확인)"
	}
	return strings.Join(lines, "; ")
}

func d1For(r *runData, lang string) d1Metrics {
	if d := r.D1[lang]; d != nil {
		return computeD1(lang, d)
	}
	return d1Metrics{}
}

// writeWarnings는 결과 폴더를 읽으며 모은 경고를 리포트 맨 앞에 적는다. 경고가 없으면 아무것도
// 쓰지 않는다. 표의 —가 "측정 안 함"인지 "원자료가 깨짐"인지 읽는 사람이 가를 수 있게 한다.
func writeWarnings(p func(string, ...any), runs []*runData) {
	n := 0
	for _, r := range runs {
		n += len(r.Warnings)
	}
	if n == 0 {
		return
	}
	p("## ⚠ 원자료 경고\n\n")
	p("아래 결과 파일을 읽지 못해 관련 칸을 —로 두었다. 숫자를 쓰기 전에 원자료를 확인한다.\n\n")
	for _, r := range runs {
		for _, w := range r.Warnings {
			if len(runs) > 1 {
				p("- `%s`: %s\n", filepath.Base(r.Dir), w)
			} else {
				p("- %s\n", w)
			}
		}
	}
	p("\n")
}

// d1Missing은 D1 표에서 값이 없어 —로 남는 지표 이름이다. 원래 없는 값(Java store_insert p99,
// E1)과 밀림이 안 끝나 모르는 유실률(아래 "밀림" 줄이 따로 적는다)은 빼고, 원자료가 모자라
// 비는 것만 센다.
func d1Missing(lang string, d *d1Data, m d1Metrics) []string {
	lossUnknown := d.Max != nil && d.Steady != nil && (!d.Max.Drained || !d.Steady.Drained)
	var out []string
	for _, c := range []struct {
		key string
		v   *float64
	}{
		{"d1.recv_eps", m.RecvEPS}, {"d1.e2e_eps", m.E2EEPS}, {"d1.cpu", m.CPU}, {"d1.eps_per_core", m.EPSPerCore},
		{"d1.rss", m.RSSMaxMB}, {"d1.gc_p99", m.GCp99}, {"d1.steady_eps", m.SteadyEPS},
		{"d1.parse_p99", m.ParseP99}, {"d1.append_p99", m.AppendP99}, {"d1.insert_p99", m.InsertP99}, {"d1.loss", m.Loss},
	} {
		if c.v != nil || (lang == "java" && c.key == "d1.insert_p99") || (lossUnknown && c.key == "d1.loss") {
			continue
		}
		out = append(out, plainLabel(metricDocs[c.key].Label))
	}
	return out
}

var engines = []string{"clickhouse", "lucene"}

func writeD3(p func(string, ...any), r *runData) {
	p("### 3.1 적재와 디스크\n\n")
	p("과거 구간을 채워 넣은(backfill) 단계다. 기간은 누적이다(30d = 1d + 29일 더).\n\n")
	p("| 엔진 | 기간 | 누적 건수 | 적재 eps(저장 완료) | 저장소 디스크 | 이벤트당 바이트 | Journal 디스크 | 다 들어갔나 |\n|---|---|---|---|---|---|---|---|\n")
	for _, eng := range engines {
		d := r.D3[eng]
		if d == nil {
			continue
		}
		for _, s := range d.Spans {
			if s.Load == nil {
				// 행을 빼면 측정을 안 한 것처럼 보인다. 기간이 있었다는 것과 원자료가 없다는 것을 남긴다.
				p("| %s | %s | — | — | — | — | — | **원자료 없음** (맨 위 \"원자료 경고\") |\n", eng, s.Span)
				continue
			}
			bpe := "—"
			if s.Load.Stored > 0 && s.Load.StoreBytes > 0 {
				bpe = fmt.Sprintf("%.1f", float64(s.Load.StoreBytes)/float64(s.Load.Stored))
			}
			p("| %s | %s | %d | %s | %s | %s | %s | %v |\n", eng, s.Span, s.Load.Stored, fmtF(endToEndEPS(s.Load), 0),
				fmtBytes(s.Load.StoreBytes), bpe, fmtBytes(s.Load.JournalBytes), loadDone(s.Load))
		}
	}
	p("\n")
	explainBlock(p, d3LoadSummary(r), d3LoadKeys...)
	p("일 사용량 추정 = 이벤트당 바이트 × 하루 이벤트 수. 마지막 기간의 이벤트당 바이트를 쓴다(병합·압축이 가장 진행된 값).\n\n")

	p("### 3.2 수신 부하 중 자원·수신 → 검색 가능 지연\n\n")
	legacy := false
	p("질의 측정 동안 걸어 둔 수신 부하(정속)에서 잰다.\n\n")
	p("| 엔진 | 기간 | 수신 eps | 검색 가능 지연 p50 / p95 (ms) | 디스크 쓰기 MB/s 평균 / 최대 | 쓰기 IOPS 평균 | RSS 최대 (MiB) (a) 저장소 / (b) ingest-go / (c) 합계 | CPU %% 중앙값 (a) / (b) / (c) |\n|---|---|---|---|---|---|---|---|\n")
	for _, eng := range engines {
		d := r.D3[eng]
		if d == nil {
			continue
		}
		for _, s := range d.Spans {
			fresh := "—"
			if s.Fresh != nil {
				fresh = fmtF(s.Fresh.LagP50, 0) + " / " + fmtF(s.Fresh.LagP95, 0)
			}
			var wmb, wmx, iops *float64
			if s.LoadWatch != nil && s.LoadWatch.Disk != nil {
				wmb, wmx, iops = meanOf(s.LoadWatch.Disk.WriteMBps), maxOf(s.LoadWatch.Disk.WriteMBps), meanOf(s.LoadWatch.Disk.WriteIOPS)
			}
			sc := storeCostOf(s.LoadWatch, eng)
			legacy = legacy || sc.legacy
			var eps *float64
			if s.LoadWatch != nil {
				eps = meanOf(series(s.LoadWatch, "ingest", "[recv].eps"))
			}
			p("| %s | %s | %s | %s | %s / %s | %s | %s | %s |\n", eng, s.Span, fmtF(eps, 0), fresh,
				fmtF(wmb, 1), fmtF(wmx, 1), fmtF(iops, 0), sc.rssCell(), sc.cpuCell())
		}
	}
	p("\n")
	explainBlock(p, d3ResSummary(r), d3ResKeys...)
	p("저장 비용을 같은 형식으로 나눠 적는다. (a) 저장소: ClickHouse는 clickhouse 서버 프로세스, Lucene은 store-lucene(Journal 소비 포함). (b) ingest-go: 수신·파싱·Journal 쓰기 — ClickHouse 쪽은 저장 소비자(ClickHouse INSERT)도 이 안에 있어 그 몫만 떼어 낼 수 없다. (c) 합계 = (a)+(b)를 표본마다 더한 값의 최대·중앙값(각자 최대의 합이 아니다). `≈`는 표본별 합이 없는 이전 결과라 각자 값을 더한 근사다. server(질의 API)는 두 엔진 공통이라 넣지 않는다. 프로세스는 자손까지 합친다.\n\n")
	if legacy {
		p("**주의:** ClickHouse (a)가 `—`인 행은 자손을 세기 전 형식의 결과다. 그때는 ClickHouse watchdog 부모(서버의 부모 프로세스)를 쟀으므로 값을 버렸다 — 재측정이 필요하다.\n\n")
	}

	p("### 3.3 질의 Q1~Q12 (수신 부하 중)\n\n")
	p("`client`는 bench가 잰 왕복(네트워크·직렬화 포함), `server`는 서버가 낸 `took_ms`, 대괄호 안은 `store_took_ms`(저장소 안, 네트워크 제외 — 엔진이 낼 때만)다(S2). 단위 ms. `rows`는 반환 행 수다 — 엔진끼리 다르면 같은 일을 했는지 먼저 본다. Q1의 `client`는 다음 페이지 요청까지 포함한다(페이지 이동). 수신 부하가 걸려 있어 \"지금\"을 포함하는 기간은 엔진끼리 행 수가 조금 다를 수 있다.\n\n")
	spans := map[string]bool{}
	var spanList []string
	for _, eng := range engines {
		if d := r.D3[eng]; d != nil {
			for _, s := range d.Spans {
				if !spans[s.Span] {
					spans[s.Span] = true
					spanList = append(spanList, s.Span)
				}
			}
		}
	}
	sort.Slice(spanList, func(i, j int) bool { return spanDays(spanList[i]) < spanDays(spanList[j]) })
	for _, span := range spanList {
		p("**데이터 %s**\n\n", span)
		p("| 질의 | CH client p50 / p95 | CH server p50 / p95 [store] | CH rows | Lucene client p50 / p95 | Lucene server p50 / p95 [store] | Lucene rows | 비고 |\n|---|---|---|---|---|---|---|---|\n")
		ch, lu := querySpan(r, "clickhouse", span), querySpan(r, "lucene", span)
		for _, name := range queryNames(ch, lu) {
			a, b := findQ(ch, name), findQ(lu, name)
			p("| %s | %s | %s | %s | %s | %s | %s | %s |\n", name, qClient(a), qStore(a), qRows(a),
				qClient(b), qStore(b), qRows(b), qNote(a, b))
		}
		da, db := dash11(ch), dash11(lu)
		p("| Q11 (대시보드) | %s | — | — | %s | — | — | 사용자×위젯 동시. 대시보드 하나가 다 뜨는 시간 |\n\n", da, db)
		keys := append([]string(nil), queryColKeys...)
		for _, name := range append(queryNames(ch, lu), "Q11") {
			keys = append(keys, queryDocKey(name))
		}
		explainBlock(p, querySummary(ch, lu), keys...)
	}

	p("### 3.4 안정성\n\n")
	p("| 엔진 | 재시작 → 지표 응답 (s) | 재시작 → 검색 지연 회복 (s) | 질의 변동(p95/p50, 최대 기간 중앙값) |\n|---|---|---|---|\n")
	for _, eng := range engines {
		d := r.D3[eng]
		if d == nil {
			continue
		}
		up, cu := "—", "—"
		if d.Restart != nil {
			up = fmt.Sprintf("%.1f", d.Restart.UpSeconds)
			cu = fmt.Sprintf("%.1f", d.Restart.CaughtUpSeconds)
			if !d.Restart.CaughtUp {
				cu += " (제한 시간 안에 못 따라잡음)"
			}
			cu += " (" + d.Restart.Process + ")"
		}
		p("| %s | %s | %s | %s |\n", eng, up, cu, fmtF(variationOf(d), 2))
	}
	p("\n")
	explainBlock(p, stabilitySummary(r), stabilityKeys...)
	p("병합 중 응답 변동은 수신 부하(병합이 계속 도는 상태)에서 잰 p95/p50 비로 대신한다. 보관 삭제 영향·RAID rebuild는 §7을 본다.\n\n")
}

func querySpan(r *runData, eng, span string) *QueryReport {
	if d := r.D3[eng]; d != nil {
		for _, s := range d.Spans {
			if s.Span == span {
				return s.Query
			}
		}
	}
	return nil
}

func queryNames(rs ...*QueryReport) []string {
	seen := map[string]bool{}
	var out []string
	for _, r := range rs {
		if r == nil {
			continue
		}
		for _, q := range r.Queries {
			if !seen[q.Name] {
				seen[q.Name] = true
				out = append(out, q.Name)
			}
		}
	}
	return out
}

func findQ(r *QueryReport, name string) *QueryStat {
	if r == nil {
		return nil
	}
	for i := range r.Queries {
		if r.Queries[i].Name == name {
			return &r.Queries[i]
		}
	}
	return nil
}

func qClient(q *QueryStat) string {
	if q == nil {
		return "—"
	}
	if q.Samples == 0 {
		return "실패"
	}
	return fmtF(q.ClientP50, 1) + " / " + fmtF(q.ClientP95, 1)
}

func qStore(q *QueryStat) string {
	if q == nil || q.Samples == 0 {
		return "—"
	}
	s := fmtF(q.TookP50, 1) + " / " + fmtF(q.TookP95, 1)
	if q.StoreTookP50 != nil {
		s += " [" + fmtF(q.StoreTookP50, 1) + " / " + fmtF(q.StoreTookP95, 1) + "]"
	}
	return s
}

func qRows(q *QueryStat) string {
	if q == nil || q.ReturnedRows == nil {
		return "—"
	}
	s := fmt.Sprint(*q.ReturnedRows)
	if q.Truncated != nil && *q.Truncated {
		s += " (잘림)"
	}
	return s
}

func qNote(a, b *QueryStat) string {
	var n []string
	for _, x := range []struct {
		eng string
		q   *QueryStat
	}{{"CH", a}, {"Lucene", b}} {
		if x.q == nil {
			continue
		}
		if x.q.Errors > 0 {
			msg := x.q.LastError
			if len(msg) > 80 {
				msg = msg[:80] + "…"
			}
			n = append(n, fmt.Sprintf("%s 오류 %d: %s", x.eng, x.q.Errors, strings.ReplaceAll(msg, "|", "/")))
		}
		if x.q.FromRollup != nil && *x.q.FromRollup {
			n = append(n, x.eng+" 롤업")
		}
	}
	if a != nil && b != nil && a.ReturnedRows != nil && b.ReturnedRows != nil && *a.ReturnedRows != *b.ReturnedRows {
		n = append(n, "행 수 다름")
	}
	return strings.Join(n, "; ")
}

func dash11(r *QueryReport) string {
	if r == nil || r.Dashboard == nil {
		return "—"
	}
	d := r.Dashboard
	if d.Samples == 0 {
		return "실패"
	}
	s := fmtF(d.DashboardP50, 0) + " / " + fmtF(d.DashboardP95, 0)
	if d.Errors > 0 {
		s += fmt.Sprintf(" (오류 %d)", d.Errors)
	}
	return s
}

// lastSpan은 엔진의 가장 긴 기간 결과다(판정표는 이 값으로 적는다).
func lastSpan(r *runData, eng string) *d3Span {
	if d := r.D3[eng]; d != nil && len(d.Spans) > 0 {
		return d.Spans[len(d.Spans)-1]
	}
	return nil
}

func medianClient(q *QueryReport, ids map[string]bool, p95 bool) *float64 {
	if q == nil {
		return nil
	}
	var v []float64
	for _, s := range q.Queries {
		if !ids[s.ID] {
			continue
		}
		x := s.ClientP50
		if p95 {
			x = s.ClientP95
		}
		if x != nil {
			v = append(v, *x)
		}
	}
	return quantile(v, 0.5)
}

var searchIDs = map[string]bool{"Q1": true, "Q2": true, "Q3": true, "Q4": true, "Q5": true, "Q6": true}
var statsIDs = map[string]bool{"Q7": true, "Q8": true, "Q9": true, "Q10": true}

func writeWeights(p func(string, ...any), r *runData) {
	p("점수는 비워 둔다 — 숫자를 점수로 바꾸는 식은 정해지지 않았다(사람 판정). 근거 칸은 가장 긴 데이터 기간의 값이다.\n\n")
	p("| 항목 | 가중치 | 근거 지표 | ClickHouse | Lucene | 점수(사람) |\n|---|---|---|---|---|---|\n")
	ch, lu := lastSpan(r, "clickhouse"), lastSpan(r, "lucene")
	q := func(s *d3Span) *QueryReport {
		if s == nil {
			return nil
		}
		return s.Query
	}
	p("| 검색 응답 (Q1~Q6) | 25%% | client p50 / p95 중앙값 (ms) | %s / %s | %s / %s | |\n",
		fmtF(medianClient(q(ch), searchIDs, false), 1), fmtF(medianClient(q(ch), searchIDs, true), 1),
		fmtF(medianClient(q(lu), searchIDs, false), 1), fmtF(medianClient(q(lu), searchIDs, true), 1))
	p("| 통계 응답 (Q7~Q11) | 25%% | Q7~Q10 client p50 / p95 중앙값 (ms); Q11 대시보드 p95 | %s / %s; %s | %s / %s; %s | |\n",
		fmtF(medianClient(q(ch), statsIDs, false), 1), fmtF(medianClient(q(ch), statsIDs, true), 1), dash11(q(ch)),
		fmtF(medianClient(q(lu), statsIDs, false), 1), fmtF(medianClient(q(lu), statsIDs, true), 1), dash11(q(lu)))
	ld := func(s *d3Span) (string, string) {
		if s == nil {
			return "—", "—"
		}
		fr := "—"
		if s.Fresh != nil {
			fr = fmtF(s.Fresh.LagP95, 0)
		}
		return fmtF(endToEndEPS(s.Load), 0), fr
	}
	ce, cf := ld(ch)
	le, lf := ld(lu)
	p("| 수신 성능·동시 부하 시 안정성 | 20%% | 적재 eps; 검색 가능 지연 p95 (ms); 재시작 회복 §3.4 | %s; %s | %s; %s | |\n", ce, cf, le, lf)
	cost := func(s *d3Span, eng string) string {
		if s == nil {
			return "—"
		}
		c := storeCostOf(s.LoadWatch, eng)
		return c.totalCell()
	}
	p("| (참고) 저장 비용 | — | 수신 부하 중 (c) 합계 RSS 최대 MiB / CPU %% 중앙값 (§3.2) | %s | %s | |\n", cost(ch, "clickhouse"), cost(lu, "lucene"))
	p("| 디스크 효율 | 15%% | 이벤트당 바이트 | %s | %s | |\n", fmtF(bytesPerEvent(ch), 1), fmtF(bytesPerEvent(lu), 1))
	p("| 확장성, 멀티테넌시, 개발 비용 | 15%% | 측정 밖(설계 검토) | — | — | |\n\n")
	explainBlock(p, weightSummary(r), weightKeys...)
}

var staticCapability = []string{
	"Lucene에는 롤업이 없다. 통계 응답의 `from_rollup`이 비어 있다(ClickHouse는 롤업으로 답하면 true).",
	"Lucene의 `contains`(Q4)는 term 사전 전체를 훑는다. 데이터가 늘면 비용이 기간보다 어휘 수에 따라 는다.",
	"`scanned_rows`의 뜻이 다르다: ClickHouse는 읽은 행, Lucene은 방문한 문서 수다(G1). 두 값을 직접 비교하지 않는다.",
	"Q6은 스트리밍 응답(JSON)으로 잰다. CSV 형식은 아직 없다(data-query README §4).",
	"Q12는 JOIN 없이 session_id 단일 질의로 여러 장비 로그를 모은다(data-query README §4).",
	"다중 타입·목록 필드 16개는 두 엔진 모두 정렬·차원·지표로 거절한다. 빈 시계열 버킷은 두 엔진 모두 행으로 오지 않는다.",
	"`/api/v1/query/compare` 값은 판정 근거로 쓰지 않는다(H1). 이 리포트의 질의 값은 엔진마다 따로 잰 것이다.",
}

func writeCapability(p func(string, ...any), r *runData) {
	for _, s := range staticCapability {
		p("- %s\n", s)
	}
	for _, eng := range engines {
		d := r.D3[eng]
		if d == nil {
			continue
		}
		for _, s := range d.Spans {
			if s.Query == nil {
				continue
			}
			for _, q := range s.Query.Queries {
				if q.Samples == 0 {
					p("- **%s %s %s는 실행하지 못했다**: %s\n", eng, s.Span, q.Name, strings.ReplaceAll(q.LastError, "\n", " "))
				}
			}
			for _, n := range s.Query.Notes {
				p("- %s %s: %s\n", eng, s.Span, n)
			}
		}
	}
	p("\n")
}

// writeRepro는 두 실행의 주요 숫자를 나란히 놓고 변동폭 |a-b| / 평균을 적는다.
func writeRepro(p func(string, ...any), a, b *runData) {
	p("같은 패키지를 두 번 돈 결과다. 변동폭 = |1회 - 2회| / 평균.\n\n")
	p("| 지표 | 1회 | 2회 | 변동폭 |\n|---|---|---|---|\n")
	var rows []reproRow
	row := func(name string, x, y *float64) {
		rr := reproRow{name, x, y}
		rows = append(rows, rr)
		v := "—"
		if d := rr.variation(); d != nil {
			v = fmt.Sprintf("%.1f%%", *d*100)
		}
		p("| %s | %s | %s | %s |\n", name, fmtF(x, 1), fmtF(y, 1), v)
	}
	for _, lang := range []string{"go", "java"} {
		ma, mb := d1For(a, lang), d1For(b, lang)
		row("D1 "+lang+" 지속 최대 eps", ma.E2EEPS, mb.E2EEPS)
		row("D1 "+lang+" 코어당 eps", ma.EPSPerCore, mb.EPSPerCore)
		row("D1 "+lang+" RSS 최대 MiB", ma.RSSMaxMB, mb.RSSMaxMB)
	}
	for _, eng := range engines {
		sa, sb := lastSpan(a, eng), lastSpan(b, eng)
		if sa == nil || sb == nil {
			continue
		}
		var la, lb *float64
		if sa.Load != nil {
			la = endToEndEPS(sa.Load)
		}
		if sb.Load != nil {
			lb = endToEndEPS(sb.Load)
		}
		row("D3 "+eng+" 적재 eps ("+sa.Span+")", la, lb)
		if sa.Query != nil && sb.Query != nil {
			for _, q := range sa.Query.Queries {
				if o := findQ(sb.Query, q.Name); o != nil {
					row("D3 "+eng+" "+q.Name+" client p50 ("+sa.Span+")", q.ClientP50, o.ClientP50)
				}
			}
		}
	}
	p("\n")
	explainBlock(p, reproSummary(rows), reproKeys...)
}

var limits = []string{
	"**보관 삭제 영향은 재지 않았다.** ClickHouse는 파티션 DROP으로, Lucene은 보관 기간 경과로 지우는데 Lucene에는 즉시 삭제를 거는 API가 없어 같은 조건을 만들 수 없다. 단계 2에서 보관 작업 API가 생기면 넣는다.",
	"**RAID rebuild 중 성능은 자동화하지 않았다.** 어플라이언스에서 사람이 rebuild를 건 상태로 `run-bench.sh`를 한 번 더 돌려 비교한다(docs/poc/appliance-guide.md).",
	"데이터 규모는 `EVENTS_PER_DAY`로 줄여서 잰다. 운영 규모의 하루 건수를 그대로 채우면 90일 적재에 며칠이 걸린다. 기간별 질의 시간은 건수에 따라 늘므로 절대값보다 엔진 간 비율과 기간에 따른 증가 경향을 본다.",
	"메모리 상한은 ClickHouse `max_server_memory_usage`와 Lucene JVM `-Xmx`를 같은 값(`STORE_MEM_MB`)으로 맞춘다. 두 엔진 모두 OS 페이지 캐시는 상한 밖이다.",
	"D3의 수신은 ingest-go 하나로 건다(Lucene은 Journal을 store-lucene이 읽는다). 수신 경로는 같고 저장 소비자만 다르다.",
	"수신 → 검색 가능 지연은 \"지금 - 검색으로 보이는 최신 event_time\"으로 잰다. loggen이 event_time을 생성 시각으로 찍으므로 수신·파싱·Journal·저장·새로 고침을 모두 포함한다. 표본 간격(기본 1초)보다 작은 차이는 구분하지 못한다.",
	"재시작 회복은 저장 프로세스를 `kill -9` 한 뒤(ClickHouse 쪽은 저장 소비자가 든 ingest-go, Lucene은 store-lucene) 다시 띄워, kill 뒤에 들어온 이벤트가 검색되고 검색 가능 지연이 처음 5초 이하가 될 때까지의 시간이다(재기동 시간은 따로 적는다). 5초는 이 패키지가 정한 기준이다.",
	"`store_took_ms`는 엔진이 내는 경우에만 있다. 비어 있으면(—) 엔진이 모른다는 뜻이고, 그때는 `client`와 서버 `took_ms`(JSON 결과에 있다)로 본다.",
	"측정 기계 하나에서 loggen·bench·측정 대상이 함께 돈다. CPU를 나눠 쓰므로 절대 eps는 전용 송신기를 둔 경우보다 낮게 나온다.",
	"Q3 IP·Q12 session_id는 적재 데이터에서 가장 흔한 값을 골라 쓴다(0건 결과로 잰 시간은 비교할 수 없어서). Q5의 장비·정책·국가 값은 예제 그대로라 0건일 수 있다 — `rows` 칸을 본다.",
}

// loadDone은 적재 단계가 목표만큼 다 저장됐는지 적는다. 모자라면 건수를 적는다 — 저장
// 소비자가 멈추거나 거절해도 건수가 멈춰 "밀림 해소"로 보일 수 있어서 기대 건수와 맞춰 본다.
//
// 기대 건수는 목표(Target)다. 보낸 수(Sent)는 끝까지 나간 건만 세므로 보내기가 실패하면 Sent도
// 같이 줄어 모자람이 보이지 않는다. 모자란 원인이 보내는 쪽인지 저장 쪽인지 가를 수 있게
// loggen 기록(loadCause)을 함께 적는다.
func loadDone(s *stepResult) string {
	if s == nil {
		return "—"
	}
	got := s.Stored - s.StoredBefore
	want := s.Sent
	if s.Target > 0 {
		want = s.Target
	}
	cause := ""
	if c := loadCause(s); c != "" {
		cause = " (" + c + ")"
	}
	switch {
	case !s.Drained:
		return fmt.Sprintf("**아니오: 제한 시간 안에 %d / %d건**%s", got, want, cause)
	case got < want:
		return fmt.Sprintf("**아니오: %d건 모자람**%s", want-got, cause)
	default:
		return "예"
	}
}

// loadCause는 모자랄 때 원인을 가르는 loggen 쪽 기록을 쉬운 말로 적는다. 없으면 빈 문자열이다.
//
//   - 끝내 못 보낸 건수가 있으면 보내는 쪽 원인이다.
//   - 재연결이 있었으면 끊긴 순간 버퍼에 있던 건이 대상에 닿지 못했을 수 있다(TCP는 받았다는
//     응답이 없다).
//   - 둘 다 0이면 loggen은 모두 보냈으므로 수신·저장 쪽을 본다.
//   - 기록이 없는 옛 결과는 전송 실패 배치 수만 적는다.
func loadCause(s *stepResult) string {
	if s.FailedEvents == nil {
		if s.SendErrors > 0 {
			return fmt.Sprintf("loggen 전송 실패 %d배치", s.SendErrors)
		}
		return ""
	}
	var parts []string
	if *s.FailedEvents > 0 {
		parts = append(parts, fmt.Sprintf("loggen이 끝내 못 보낸 %d건", *s.FailedEvents))
	}
	if s.Reconnects > 0 {
		parts = append(parts, fmt.Sprintf("연결이 끊겨 다시 연결 %d번", s.Reconnects))
	}
	if len(parts) == 0 {
		return "loggen은 모두 보냈다 — 수신·저장 쪽을 본다"
	}
	return strings.Join(parts, ", ")
}
