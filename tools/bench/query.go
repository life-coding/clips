package main

import (
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"sync"
	"time"

	"github.com/life-coding/clips/tools/internal/cli"
	"github.com/life-coding/clips/tools/internal/queryset"
)

// QueryReport는 `bench query` 한 번의 결과다. 엔진 하나, 데이터 기간 하나에 대한 Q1~Q12다.
type QueryReport struct {
	Label       string            `json:"label"`
	Engine      string            `json:"engine"`
	EventAnchor time.Time         `json:"event_anchor"`
	RecvAnchor  time.Time         `json:"recv_anchor"`
	Params      queryset.Params   `json:"params"`
	Iterations  int               `json:"iterations"`
	Queries     []QueryStat       `json:"queries"`
	Dashboard   *DashboardStat    `json:"dashboard,omitempty"`
	Notes       []string          `json:"notes,omitempty"`
	Extra       map[string]string `json:"extra,omitempty"`
}

// QueryStat은 변형 하나의 분위수다. 단위는 ms. Samples가 0이면 측정하지 못했다.
//
// Client는 bench가 잰 왕복(네트워크·직렬화 포함), Took은 서버의 took_ms, StoreTook은
// 저장소 안 시간 store_took_ms다(S2). 엔진이 모르는 값은 null이다.
type QueryStat struct {
	Name         string   `json:"name"`
	ID           string   `json:"id"`
	Kind         string   `json:"kind"`
	Samples      int      `json:"samples"`
	Errors       int      `json:"errors"`
	LastError    string   `json:"last_error,omitempty"`
	ClientP50    *float64 `json:"client_p50_ms"`
	ClientP95    *float64 `json:"client_p95_ms"`
	ClientMax    *float64 `json:"client_max_ms"`
	TookP50      *float64 `json:"took_p50_ms"`
	TookP95      *float64 `json:"took_p95_ms"`
	StoreTookP50 *float64 `json:"store_took_p50_ms"`
	StoreTookP95 *float64 `json:"store_took_p95_ms"`
	ReturnedRows *int64   `json:"returned_rows"`
	ScannedRows  *int64   `json:"scanned_rows"`
	Truncated    *bool    `json:"truncated"`
	FromRollup   *bool    `json:"from_rollup"`
}

// DashboardStat은 Q11이다. 사용자 Users명이 각자 위젯 Widgets개를 동시에 띄우는 일을
// Rounds번 반복한다. Dashboard*는 한 사용자의 위젯이 모두 끝날 때까지의 시간이다.
type DashboardStat struct {
	Users        int      `json:"users"`
	Widgets      int      `json:"widgets"`
	Rounds       int      `json:"rounds"`
	Samples      int      `json:"samples"`
	Errors       int      `json:"errors"`
	LastError    string   `json:"last_error,omitempty"`
	DashboardP50 *float64 `json:"dashboard_p50_ms"`
	DashboardP95 *float64 `json:"dashboard_p95_ms"`
	WidgetP50    *float64 `json:"widget_p50_ms"`
	WidgetP95    *float64 `json:"widget_p95_ms"`
}

func queryCommand(args []string, stderr *os.File) error {
	fs := flag.NewFlagSet("bench query", flag.ContinueOnError)
	fs.SetOutput(stderr)
	server := fs.String("server", "http://127.0.0.1:8080", "clips-server 주소")
	engine := fs.String("engine", "", "엔진 이름(clickhouse, lucene). 비면 서버 기본값")
	examples := fs.String("examples", "", "spec/ir/examples 경로 (기본: 상위 디렉터리에서 찾는다)")
	eventAnchor := fs.String("event-anchor", "now", "event_time 범위의 끝. RFC 3339 또는 now")
	iterations := fs.Int("iterations", 20, "변형마다 측정 횟수")
	warmup := fs.Int("warmup", 2, "변형마다 버리는 첫 실행 횟수(캐시 데우기)")
	users := fs.Int("q11-users", 5, "Q11 동시 사용자 수")
	widgets := fs.Int("q11-widgets", 10, "Q11 사용자당 위젯 수")
	rounds := fs.Int("q11-rounds", 5, "Q11 반복 횟수")
	pick := fs.Bool("pick-params", true, "Q3 IP·Q12 session_id를 적재 데이터에서 고른다")
	devField := fs.String("dev-field", "host_name", "Q7.dev의 장비 고유 필드(비우면 Q7.dev를 건너뛴다)")
	devModule := fs.Int64("dev-module", 2101, "Q7.dev를 좁힐 module_id")
	timeout := fs.Duration("timeout", 120*time.Second, "질의 하나의 제한 시간")
	label := fs.String("label", "", "리포트에 적을 이름(예: clickhouse-30d)")
	out := fs.String("out", "", "결과 JSON 경로 (필수)")
	if err := fs.Parse(args); err != nil {
		return err
	}
	if *out == "" {
		return errors.New("-out이 필요하다")
	}
	if *iterations < 1 || *iterations > 10000 || *warmup < 0 || *users < 1 || *widgets < 1 || *rounds < 1 {
		return errors.New("횟수 값이 범위 밖이다")
	}
	at := queryset.Anchors{Recv: time.Now().UTC()}
	if *eventAnchor == "now" {
		at.Event = at.Recv
	} else {
		t, err := time.Parse(time.RFC3339, *eventAnchor)
		if err != nil {
			return fmt.Errorf("-event-anchor: %w", err)
		}
		at.Event = t.UTC()
	}
	dir := *examples
	if dir == "" {
		d, err := findUp("spec/ir/examples")
		if err != nil {
			return err
		}
		dir = d
	}
	client, err := queryset.NewClient(*server, *engine, *timeout)
	if err != nil {
		return err
	}
	ctx, stop := signalContext()
	defer stop()

	rep := QueryReport{Label: *label, Engine: *engine, EventAnchor: at.Event, RecvAnchor: at.Recv,
		Iterations: *iterations}
	rep.Params = queryset.Params{DevField: *devField, DevModule: *devModule}
	if *devField == "" {
		rep.Params.DevModule = 0
	}
	if *pick {
		rep.Notes = append(rep.Notes, pickParams(ctx, client, at, &rep.Params)...)
	}
	cs, err := queryset.LoadCases(dir, at, rep.Params)
	if err != nil {
		return err
	}
	byName := map[string]queryset.Case{}
	for _, c := range cs {
		byName[c.Name] = c
		if c.Name == "Q11.w" {
			continue
		}
		cli.Logf(stderr, "bench query: %s %s\n", *label, c.Name)
		rep.Queries = append(rep.Queries, measureCase(ctx, client, c, *warmup, *iterations))
		if ctx.Err() != nil {
			return ctx.Err()
		}
	}
	cli.Logf(stderr, "bench query: %s Q11 (%d×%d, %d회)\n", *label, *users, *widgets, *rounds)
	rep.Dashboard = measureDashboard(ctx, client, byName, *users, *widgets, *rounds)
	return writeJSON(*out, rep)
}

// pickParams는 Q3·Q12의 값을 데이터에서 가장 흔한 값으로 고른다. 실패하면 예제 값을 쓰고
// 그 사실을 노트로 남긴다 — 0건 결과로 잰 응답 시간은 다른 엔진과 비교할 수 없다.
func pickParams(ctx context.Context, c *queryset.Client, at queryset.Anchors, p *queryset.Params) []string {
	var notes []string
	top := func(field string, span time.Duration) (string, error) {
		rows, _, err := c.Stats(ctx, map[string]any{
			"version":    "v0",
			"time_range": queryset.TimeRange("", at.Event.Add(-span), at.Event),
			// 필드가 없는 모듈의 행이 null 그룹으로 1등이 되지 않게 있는 것만 센다.
			"filter":      map[string]any{"op": "exists", "field": field},
			"aggregation": map[string]any{"kind": "top_n", "field": field, "limit": 3},
		})
		if err != nil {
			return "", err
		}
		for _, r := range rows {
			if len(r) > 0 {
				if s, ok := r[0].(string); ok && s != "" {
					return s, nil
				}
			}
		}
		return "", errors.New("값이 없다")
	}
	if ip, err := top("src_ip", 30*24*time.Hour); err == nil {
		p.IP = ip
	} else {
		notes = append(notes, "Q3 IP를 고르지 못해 예제 값을 썼다: "+err.Error())
	}
	if sid, err := top("session_id", 12*time.Hour); err == nil {
		p.SessionID = sid
	} else {
		notes = append(notes, "Q12 session_id를 고르지 못해 예제 값을 썼다: "+err.Error())
	}
	return notes
}

func measureCase(ctx context.Context, c *queryset.Client, cs queryset.Case, warmup, n int) QueryStat {
	st := QueryStat{Name: cs.Name, ID: string(cs.ID), Kind: string(cs.Kind)}
	var client, took, store []float64
	for i := 0; i < warmup+n && ctx.Err() == nil; i++ {
		s, err := c.Do(ctx, cs)
		if err != nil {
			if i >= warmup {
				st.Errors++
			}
			st.LastError = err.Error()
			continue
		}
		if i < warmup {
			continue
		}
		client = append(client, ms(s.Client))
		if s.Meta.TookMS != nil {
			took = append(took, *s.Meta.TookMS)
		}
		if s.Meta.StoreTookMS != nil {
			store = append(store, *s.Meta.StoreTookMS)
		}
		st.ReturnedRows, st.ScannedRows = s.Meta.ReturnedRows, s.Meta.ScannedRows
		st.Truncated, st.FromRollup = s.Meta.Truncated, s.Meta.FromRollup
	}
	st.Samples = len(client)
	st.ClientP50, st.ClientP95, st.ClientMax = quantile(client, 0.5), quantile(client, 0.95), quantile(client, 1)
	st.TookP50, st.TookP95 = quantile(took, 0.5), quantile(took, 0.95)
	st.StoreTookP50, st.StoreTookP95 = quantile(store, 0.5), quantile(store, 0.95)
	return st
}

func measureDashboard(ctx context.Context, c *queryset.Client, byName map[string]queryset.Case,
	users, widgets, rounds int) *DashboardStat {
	d := &DashboardStat{Users: users, Widgets: widgets, Rounds: rounds}
	var ws []queryset.Case
	for i := 0; len(ws) < widgets; i++ {
		cs, ok := byName[queryset.DashboardWidgets[i%len(queryset.DashboardWidgets)]]
		if !ok {
			d.LastError = "위젯 질의가 없다"
			return d
		}
		ws = append(ws, cs)
	}
	var mu sync.Mutex
	var dash, widget []float64
	for r := 0; r < rounds && ctx.Err() == nil; r++ {
		var ug sync.WaitGroup
		for u := 0; u < users; u++ {
			ug.Add(1)
			go func() {
				defer ug.Done()
				start := time.Now()
				var wg sync.WaitGroup
				failed := false
				for _, cs := range ws {
					wg.Add(1)
					go func() {
						defer wg.Done()
						s, err := c.Do(ctx, cs)
						mu.Lock()
						defer mu.Unlock()
						if err != nil {
							d.Errors++
							d.LastError = err.Error()
							failed = true
							return
						}
						widget = append(widget, ms(s.Client))
					}()
				}
				wg.Wait()
				mu.Lock()
				if !failed {
					dash = append(dash, ms(time.Since(start)))
				}
				mu.Unlock()
			}()
		}
		ug.Wait()
	}
	d.Samples = len(dash)
	d.DashboardP50, d.DashboardP95 = quantile(dash, 0.5), quantile(dash, 0.95)
	d.WidgetP50, d.WidgetP95 = quantile(widget, 0.5), quantile(widget, 0.95)
	return d
}

// FreshnessReport는 `bench freshness`의 결과다. 수신 부하(event_time = 지금)가 걸린 동안
// 주기적으로 가장 최근 이벤트를 검색해 "지금 - 보이는 최신 event_time"을 잰다. 이 값이
// 수신 → 검색 가능 지연이다(수신·파싱·Journal·저장·인덱스 새로 고침 포함).
type FreshnessReport struct {
	Label    string   `json:"label"`
	Engine   string   `json:"engine"`
	Samples  int      `json:"samples"`
	Misses   int      `json:"misses"`
	LagP50   *float64 `json:"lag_p50_ms"`
	LagP95   *float64 `json:"lag_p95_ms"`
	LagMax   *float64 `json:"lag_max_ms"`
	LastErr  string   `json:"last_error,omitempty"`
	Interval string   `json:"interval"`
	// -until-lag를 주면: 지연이 그 값 아래로 처음 내려간 때까지 걸린 시간(재시작 회복 측정).
	Reached        bool    `json:"reached"`
	ElapsedSeconds float64 `json:"elapsed_seconds"`
}

func freshnessCommand(args []string, stderr *os.File) error {
	fs := flag.NewFlagSet("bench freshness", flag.ContinueOnError)
	fs.SetOutput(stderr)
	server := fs.String("server", "http://127.0.0.1:8080", "clips-server 주소")
	engine := fs.String("engine", "", "엔진 이름")
	duration := fs.Duration("duration", 60*time.Second, "측정 시간")
	interval := fs.Duration("interval", time.Second, "표본 간격")
	window := fs.Duration("window", 10*time.Minute, "최신 이벤트를 찾을 범위(지금 기준 과거)")
	untilLag := fs.Duration("until-lag", 0, "주면 지연이 이 값 이하인 표본이 처음 나올 때 끝낸다(-duration은 제한 시간)")
	newerThan := fs.String("newer-than", "", "-until-lag와 함께: event_time이 이 시각(RFC 3339)보다 뒤인 표본만 회복으로 센다(재시작 전 데이터 제외)")
	label := fs.String("label", "", "리포트에 적을 이름")
	out := fs.String("out", "", "결과 JSON 경로 (필수)")
	if err := fs.Parse(args); err != nil {
		return err
	}
	if *out == "" || *interval <= 0 || *duration <= 0 {
		return errors.New("-out, 양수 -duration·-interval이 필요하다")
	}
	var after time.Time
	if *newerThan != "" {
		t, err := time.Parse(time.RFC3339Nano, *newerThan)
		if err != nil {
			return fmt.Errorf("-newer-than: %w", err)
		}
		after = t
	}
	client, err := queryset.NewClient(*server, *engine, 30*time.Second)
	if err != nil {
		return err
	}
	ctx, stop := signalContext()
	defer stop()
	rep := FreshnessReport{Label: *label, Engine: *engine, Interval: interval.String()}
	var lags []float64
	begin := time.Now()
	deadline := time.Now().Add(*duration)
	for time.Now().Before(deadline) && ctx.Err() == nil {
		now := time.Now().UTC()
		rows, err := client.Search(ctx, map[string]any{
			"version":    "v0",
			"time_range": queryset.TimeRange("event_time", now.Add(-*window), now.Add(time.Minute)),
			"sort":       []any{map[string]any{"field": "event_time", "order": "desc"}},
			"fields":     []any{"event_time"},
			"limit":      1,
		})
		switch {
		case err != nil:
			rep.Misses++
			rep.LastErr = err.Error()
		case len(rows) == 0:
			rep.Misses++
		default:
			s, isStr := rows[0]["event_time"].(string)
			t, perr := time.Parse(time.RFC3339Nano, s)
			if !isStr || perr != nil {
				rep.Misses++
				rep.LastErr = "event_time 해석 실패"
				break
			}
			lag := now.Sub(t)
			if lag < 0 {
				lag = 0 // 생성기와 같은 시계라 음수는 시계 해상도 오차다
			}
			lags = append(lags, ms(lag))
			if *untilLag > 0 && lag <= *untilLag && t.After(after) {
				rep.Reached = true
			}
		}
		if rep.Reached {
			break
		}
		sleepCtx(ctx, *interval)
	}
	rep.ElapsedSeconds = time.Since(begin).Seconds()
	rep.Samples = len(lags)
	rep.LagP50, rep.LagP95, rep.LagMax = quantile(lags, 0.5), quantile(lags, 0.95), quantile(lags, 1)
	return writeJSON(*out, rep)
}

// quantile은 표본의 q 분위수(nearest-rank)다. 표본이 없으면 nil — 0과 "모른다"를 섞지 않는다.
func quantile(v []float64, q float64) *float64 {
	if len(v) == 0 {
		return nil
	}
	s := append([]float64(nil), v...)
	sort.Float64s(s)
	i := int(q*float64(len(s))+0.999999) - 1
	if i < 0 {
		i = 0
	}
	if i >= len(s) {
		i = len(s) - 1
	}
	x := s[i]
	return &x
}

func ms(d time.Duration) float64 { return float64(d.Microseconds()) / 1000 }

// findUp은 작업 디렉터리에서 위로 올라가며 rel을 찾는다(패키지와 저장소 양쪽에서 쓰기 위해).
func findUp(rel string) (string, error) {
	dir, err := os.Getwd()
	if err != nil {
		return "", err
	}
	for {
		p := filepath.Join(dir, filepath.FromSlash(rel))
		if fi, err := os.Stat(p); err == nil && fi.IsDir() {
			return p, nil
		}
		parent := filepath.Dir(dir)
		if parent == dir {
			return "", fmt.Errorf("%s를 찾지 못했다. 경로를 직접 준다", rel)
		}
		dir = parent
	}
}

func writeJSON(path string, v any) error {
	b, err := json.MarshalIndent(v, "", "  ")
	if err != nil {
		return err
	}
	if dir := filepath.Dir(path); dir != "" {
		if err := os.MkdirAll(dir, 0o750); err != nil {
			return err
		}
	}
	return os.WriteFile(path, append(b, '\n'), 0o600)
}
