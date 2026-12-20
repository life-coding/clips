// catalog_report.go — run-catalog.sh가 쓴 CSV를 쉬운 설명이 붙은 마크다운 표로 바꾼다(bench catalog report).
//
// 열의 뜻은 docs/poc/query-catalog.md §5. 서로 다른 환경(env)의 숫자는 한 표에 섞지 않는다(docs/poc/README.md).
package main

import (
	"encoding/csv"
	"errors"
	"fmt"
	"io"
	"sort"
	"strconv"
	"strings"
)

// catalogCSVHeader는 run-catalog.sh의 CSV_HEADER와 같아야 한다(테스트가 비교한다).
var catalogCSVHeader = []string{"ts", "env", "engine", "loaded_events", "ingest_eps", "scenario", "variant",
	"round", "user", "part", "client_ms", "took_ms", "store_took_ms", "rows", "count", "empty", "cache", "error"}

// 결과 CSV 한 파일의 줄 수 상한. 사람이 돌린 결과라 수만 줄이면 충분하다. 잘못된 파일이 메모리를 다 쓰지 않게 막는다.
const maxCatalogCSVRows = 2_000_000

// catalogRow는 CSV 한 줄이다. 숫자 칸이 비면 nil이다(0과 "모른다"를 섞지 않는다, spec/openapi/common.yaml §6).
type catalogRow struct {
	TS, Env, Engine, Loaded, EPS, Scenario, Variant, Round, User, Part string
	Client, Took, Store, Rows, Count                                   *float64
	Empty                                                              bool
	Cache, Error                                                       string
}

func (r catalogRow) warmup() bool { return strings.HasPrefix(r.Round, "w") }

// readCatalogCSV는 결과 CSV 하나를 읽는다. 머리글이 다르면 거절한다 — 열이 어긋난 채로 표를 만들지 않게.
func readCatalogCSV(path string) ([]catalogRow, error) {
	root, f, err := openConfined(path)
	if err != nil {
		return nil, err
	}
	rows, err := parseCatalogCSV(f, path)
	if cerr := closeBoth(root, f); err == nil {
		err = cerr
	}
	return rows, err
}

func parseCatalogCSV(r io.Reader, name string) ([]catalogRow, error) {
	cr := csv.NewReader(r)
	cr.FieldsPerRecord = len(catalogCSVHeader)
	head, err := cr.Read()
	if err != nil {
		return nil, fmt.Errorf("%s: 머리글을 읽지 못했다: %w", name, err)
	}
	if strings.Join(head, ",") != strings.Join(catalogCSVHeader, ",") {
		return nil, fmt.Errorf("%s: 머리글이 run-catalog.sh와 다르다: %s", name, strings.Join(head, ","))
	}
	var out []catalogRow
	for {
		rec, err := cr.Read()
		if errors.Is(err, io.EOF) {
			break
		}
		if err != nil {
			return nil, fmt.Errorf("%s: %w", name, err)
		}
		if len(out) >= maxCatalogCSVRows {
			return nil, fmt.Errorf("%s: 줄이 %d개를 넘는다", name, maxCatalogCSVRows)
		}
		out = append(out, catalogRow{
			TS: rec[0], Env: rec[1], Engine: rec[2], Loaded: rec[3], EPS: rec[4], Scenario: rec[5],
			Variant: rec[6], Round: rec[7], User: rec[8], Part: rec[9],
			Client: numCell(rec[10]), Took: numCell(rec[11]), Store: numCell(rec[12]),
			Rows: numCell(rec[13]), Count: numCell(rec[14]), Empty: rec[15] == "yes", Cache: rec[16], Error: rec[17],
		})
	}
	return out, nil
}

func numCell(s string) *float64 {
	if s == "" {
		return nil
	}
	v, err := strconv.ParseFloat(s, 64)
	if err != nil {
		return nil // 숫자가 아닌 칸은 "모른다"로 둔다. 오류 칸이 따로 있다
	}
	return &v
}

// catalogGroup은 (환경, 엔진, 시나리오, 변형, 부분) 하나의 측정 회차들이다.
type catalogGroup struct {
	client, took, store []float64
	rows, count         *float64
	first               *float64 // cache=cold|first 회차의 client_ms(워밍업이어도 넣는다)
	firstCache          string
	runs, empty, errs   int
	lastErr             string
}

type groupKey struct{ env, engine, scenario, variant, part string }

func groupCatalogRows(rows []catalogRow) map[groupKey]*catalogGroup {
	gs := map[groupKey]*catalogGroup{}
	for _, r := range rows {
		k := groupKey{r.Env, r.Engine, r.Scenario, r.Variant, r.Part}
		g := gs[k]
		if g == nil {
			g = &catalogGroup{}
			gs[k] = g
		}
		if (r.Cache == "cold" || r.Cache == "first") && g.first == nil && r.Client != nil {
			g.first, g.firstCache = r.Client, r.Cache
		}
		if r.warmup() {
			continue
		}
		g.runs++
		if r.Error != "" {
			g.errs++
			g.lastErr = r.Error
			continue
		}
		if r.Client != nil {
			g.client = append(g.client, *r.Client)
		}
		if r.Took != nil {
			g.took = append(g.took, *r.Took)
		}
		if r.Store != nil {
			g.store = append(g.store, *r.Store)
		}
		if r.Rows != nil {
			g.rows = r.Rows
		}
		if r.Count != nil {
			g.count = r.Count
		}
		if r.Empty {
			g.empty++
		}
	}
	return gs
}

// catalogMetricHelp는 리포트의 지표 설명이다. 모든 결과 표에 뜻과 읽는 법을 붙인다(사용자 요청).
var catalogMetricHelp = [][3]string{
	{"화면 p50 / p95", "화면 한 번이 다 뜨기까지 걸린 시간(ms)의 가운데 값 / 느린 쪽 5% 경계. 동시 화면은 가장 늦은 응답까지다", "사람이 느끼는 속도다. 작을수록 좋다. p95가 p50보다 훨씬 크면 가끔 크게 느려진다"},
	{"첫 실행", "그 변형을 처음 돌렸을 때의 화면 시간(ms). cold면 캐시를 비운 직후, first면 비우지 않은 채 처음", "디스크에서 읽는 비용이 드러난다. 반복 값(p50)과 차이가 크면 캐시 덕을 많이 보는 질의다"},
	{"took p50", "서버가 잰 엔진 실행 시간(ms) 가운데 값. 브라우저·네트워크 시간은 빠진다", "화면 시간에서 이 값을 빼면 전송·직렬화에 쓴 시간이다"},
	{"store p50", "저장소 프로세스 안에서 잰 시간(ms). server ↔ 저장소 네트워크도 빠진다. 엔진이 모르면 빈 칸", "엔진 자체의 속도다. took와 차이가 크면 server ↔ 저장소 사이 비용이 크다"},
	{"rows", "목록(또는 결과 표)에 실제로 담긴 행 수", "페이지 크기와 같으면 꽉 찼다. 0이면 빈 결과다"},
	{"건수", "같은 조건의 전체 건수('총 N건'). 고유값 개수(Q10)는 그 값", "결과량 축(흔한 값·드문 값)이 의도대로 갈렸는지 본다"},
	{"부분별 p50", "화면을 이루는 호출(list 목록, count 건수, histogram 막대그래프, scope 범위 트리, w1.. 위젯) 하나씩의 시간(ms)", "화면 시간을 누가 잡아먹는지 본다"},
	{"빈 결과", "측정 회차 중 0건이 나온 횟수", "0건 결과로 잰 시간은 엔진이 일을 덜 해서 빠르게 보인다. 엔진 비교에 쓰지 않는다"},
	{"오류", "실패한 회차 수와 마지막 오류", "오류가 있으면 그 줄의 시간은 성공한 회차만의 값이다"},
	{"결과 확인", "목록의 expect(그 호출의 행 수·건수가 최소 몇 이상) — 맞음/어긋남, 또는 그 엔진이 할 수 없다고 알린 원천의 미지원(예상)", "어긋난 변형의 시간은 믿지 않는다(빈 결과·틀린 결과로 빨리 끝났을 수 있다)"},
	{"엔진 건수 일치", "같은 변형에서 엔진들이 낸 건수(또는 행 수)가 같은 변형 수 / 둘 다 값을 낸 변형 수", "다르면 한쪽이 틀린 답을 낸 것이다 — 근사 지표(고유 수·근사 백분위)는 조금 다를 수 있다"},
}

// writeCatalogReport는 결과를 마크다운으로 쓴다. cat이 있으면 시나리오 이름·목적을 함께 적는다.
func writeCatalogReport(w io.Writer, rows []catalogRow, cat *Catalog, sources []string) error {
	var b strings.Builder
	gs := groupCatalogRows(rows)
	scn := map[string]*CatalogScenario{}
	order := map[string]int{}
	if cat != nil {
		for i := range cat.Scenarios {
			scn[cat.Scenarios[i].ID] = &cat.Scenarios[i]
			order[cat.Scenarios[i].ID] = i
		}
	}
	b.WriteString("# 검색·통계 질의 측정 결과 (질의 목록)\n\n")
	fmt.Fprintf(&b, "결과 파일: %s. 목록과 실행 방법은 docs/poc/query-catalog.md에 있다.\n\n", strings.Join(sources, ", "))

	envs := distinct(rows, func(r catalogRow) string { return r.Env })
	writeCatalogSummary(&b, gs, envs)
	if cat != nil {
		for _, env := range envs {
			writeCatalogMatrix(&b, gs, filterRows(rows, func(r catalogRow) bool { return r.Env == env }), env, cat)
		}
	}
	b.WriteString("## 지표 설명\n\n| 칸 | 뜻 | 읽는 법 |\n|---|---|---|\n")
	for _, h := range catalogMetricHelp {
		fmt.Fprintf(&b, "| %s | %s | %s |\n", h[0], h[1], h[2])
	}
	b.WriteString("\n")

	for _, env := range envs {
		envRows := filterRows(rows, func(r catalogRow) bool { return r.Env == env })
		fmt.Fprintf(&b, "## 환경 %s\n\n", mdCell(env))
		writeCatalogConditions(&b, envRows)
		scenarios := distinct(envRows, func(r catalogRow) string { return r.Scenario })
		sort.SliceStable(scenarios, func(i, j int) bool { return scenarioRank(order, scenarios[i]) < scenarioRank(order, scenarios[j]) })
		for _, id := range scenarios {
			writeCatalogScenario(&b, gs, envRows, env, id, scn[id])
		}
	}
	_, err := io.WriteString(w, b.String())
	return err
}

func scenarioRank(order map[string]int, id string) int {
	if i, ok := order[id]; ok {
		return i
	}
	return len(order)
}

// writeCatalogSummary는 "한눈에 보기"다. 엔진이 둘 이상인 환경에서는 변형마다 화면 p50이 빠른 엔진을 센다.
func writeCatalogSummary(b *strings.Builder, gs map[groupKey]*catalogGroup, envs []string) {
	b.WriteString("## 한눈에 보기\n\n")
	compared := false
	for _, env := range envs {
		best := map[[2]string]struct {
			engine string
			p50    float64
		}{}
		engines := map[string]bool{}
		totalErr, totalEmpty := 0, 0
		for k, g := range gs {
			if k.env != env {
				continue
			}
			engines[k.engine] = true
			if k.part != "screen" {
				continue
			}
			totalErr += g.errs
			totalEmpty += g.empty
			p := quantile(g.client, 0.5)
			if p == nil || g.empty > 0 {
				continue // 빈 결과로 잰 시간은 엔진 비교에 쓰지 않는다
			}
			key := [2]string{k.scenario, k.variant}
			cur, ok := best[key]
			if !ok || *p < cur.p50 || (*p == cur.p50 && k.engine < cur.engine) {
				best[key] = struct {
					engine string
					p50    float64
				}{k.engine, *p}
			}
		}
		wins := map[string]int{}
		for _, v := range best {
			wins[v.engine]++
		}
		names := sortedKeys(engines)
		fmt.Fprintf(b, "- **%s**: 엔진 %s. 화면 오류 %d회, 빈 결과 %d회.", mdCell(env), strings.Join(names, ", "), totalErr, totalEmpty)
		if len(names) > 1 {
			var parts []string
			for _, e := range names {
				parts = append(parts, fmt.Sprintf("%s %d개", e, wins[e]))
			}
			fmt.Fprintf(b, " 변형 %d개 중 화면이 더 빨리 뜬 엔진: %s(빈 결과·오류가 난 변형은 뺐다).", len(best), strings.Join(parts, ", "))
			compared = true
		}
		b.WriteString("\n")
	}
	if !compared {
		b.WriteString("- 엔진 하나의 결과만 있어 비교하지 않았다. 다른 엔진으로 같은 목록을 돌린 CSV를 함께 주면 비교한다.\n")
	}
	b.WriteString("- 숫자는 ms이고 작을수록 빠르다. 워밍업 회차(w1..)는 통계에서 뺐다. 첫 실행 칸만 워밍업 회차를 쓴다.\n\n")
}

// writeCatalogConditions는 측정 조건(적재 건수, 수신 부하, 시각)을 엔진별로 적는다.
func writeCatalogConditions(b *strings.Builder, rows []catalogRow) {
	b.WriteString("측정 조건 — 적재 건수는 시작할 때 센 값, 수신 eps는 사람이 적은 값이다(비면 적지 않았다).\n\n")
	b.WriteString("| 엔진 | 적재 건수 | 수신 eps | 측정 시각(UTC) | 변형 수 |\n|---|---|---|---|---|\n")
	for _, e := range distinct(rows, func(r catalogRow) string { return r.Engine }) {
		er := filterRows(rows, func(r catalogRow) bool { return r.Engine == e })
		loaded := distinct(er, func(r catalogRow) string { return r.Loaded })
		eps := distinct(er, func(r catalogRow) string { return r.EPS })
		ts := distinct(er, func(r catalogRow) string { return r.TS })
		sort.Strings(ts)
		variants := distinct(er, func(r catalogRow) string { return r.Scenario + " " + r.Variant })
		fmt.Fprintf(b, "| %s | %s | %s | %s ~ %s | %d |\n", mdCell(e), mdCell(strings.Join(loaded, " / ")),
			mdCell(strings.Join(eps, " / ")), mdCell(ts[0]), mdCell(ts[len(ts)-1]), len(variants))
	}
	b.WriteString("\n")
}

func writeCatalogScenario(b *strings.Builder, gs map[groupKey]*catalogGroup, rows []catalogRow, env, id string, s *CatalogScenario) {
	if s != nil {
		fmt.Fprintf(b, "### %s — %s\n\n%s 읽는 법: %s 검색 종류: %s.\n\n", mdCell(id), mdCell(s.Name), mdCell(s.Purpose),
			mdCell(s.Reads), mdCell(strings.Join(s.Types, ", ")))
	} else {
		fmt.Fprintf(b, "### %s\n\n(지금 목록에 없는 시나리오다)\n\n", mdCell(id))
	}
	b.WriteString("| 변형 | 엔진 | 화면 p50 / p95 | 첫 실행 | took p50 | store p50 | rows | 건수 | 부분별 p50 | 빈 결과 | 오류 | 결과 확인 |\n")
	b.WriteString("|---|---|---|---|---|---|---|---|---|---|---|---|\n")
	sr := filterRows(rows, func(r catalogRow) bool { return r.Scenario == id })
	for _, v := range distinct(sr, func(r catalogRow) string { return r.Variant }) {
		vr := filterRows(sr, func(r catalogRow) bool { return r.Variant == v })
		for _, e := range distinct(vr, func(r catalogRow) string { return r.Engine }) {
			g := gs[groupKey{env, e, id, v, "screen"}]
			if g == nil {
				continue
			}
			parts := distinct(filterRows(vr, func(r catalogRow) bool { return r.Engine == e && r.Part != "screen" }),
				func(r catalogRow) string { return r.Part })
			var ps []string
			if len(parts) > 1 {
				for _, p := range parts {
					if pg := gs[groupKey{env, e, id, v, p}]; pg != nil {
						ps = append(ps, p+" "+fmtMS(quantile(pg.client, 0.5)))
					}
				}
			}
			first := "–"
			if g.first != nil {
				first = fmtMS(g.first) + " (" + g.firstCache + ")"
			}
			errCell := "0"
			if g.errs > 0 {
				errCell = fmt.Sprintf("%d: %s", g.errs, g.lastErr)
			}
			emptyCell := "0"
			if g.empty > 0 {
				emptyCell = fmt.Sprintf("⚠️ %d/%d", g.empty, g.runs)
			}
			fmt.Fprintf(b, "| %s | %s | %s / %s | %s | %s | %s | %s | %s | %s | %s | %s | %s |\n",
				mdCell(v), mdCell(e), fmtMS(quantile(g.client, 0.5)), fmtMS(quantile(g.client, 0.95)), mdCell(first),
				fmtMS(quantile(g.took, 0.5)), fmtMS(quantile(g.store, 0.5)), fmtCount(g.rows), fmtCount(g.count),
				mdCell(strings.Join(ps, " · ")), emptyCell, mdCell(errCell), mdCell(expectCell(gs, env, e, id, v, s).text))
		}
	}
	b.WriteString("\n")
}

func fmtMS(v *float64) string {
	if v == nil {
		return "–"
	}
	return strconv.FormatFloat(*v, 'f', 1, 64)
}

func fmtCount(v *float64) string {
	if v == nil {
		return "–"
	}
	return strconv.FormatFloat(*v, 'f', -1, 64)
}

// mdCell은 표 칸을 깨는 글자(|, 줄바꿈)를 바꾼다. 오류 칸에는 서버 응답 조각이 들어온다.
func mdCell(s string) string {
	return strings.NewReplacer("|", "\\|", "\n", " ", "\r", " ").Replace(s)
}

// distinct는 처음 나온 순서대로 겹치지 않는 값을 돌려준다.
func distinct(rows []catalogRow, key func(catalogRow) string) []string {
	seen := map[string]bool{}
	var out []string
	for _, r := range rows {
		k := key(r)
		if !seen[k] {
			seen[k] = true
			out = append(out, k)
		}
	}
	return out
}

func filterRows(rows []catalogRow, keep func(catalogRow) bool) []catalogRow {
	var out []catalogRow
	for _, r := range rows {
		if keep(r) {
			out = append(out, r)
		}
	}
	return out
}

func sortedKeys(m map[string]bool) []string {
	out := make([]string, 0, len(m))
	for k := range m {
		out = append(out, k)
	}
	sort.Strings(out)
	return out
}

// expectResult는 변형 하나·엔진 하나의 결과 확인이다.
type expectResult struct {
	text  string
	state string // ok, bad, unsupported, none
	value *float64
}

// expectCell은 시나리오의 expect를 결과에 대 본다(I3). 목록에 expect가 없거나 그 호출을 재지 않았으면 "–"다.
func expectCell(gs map[groupKey]*catalogGroup, env, engine, id, variant string, s *CatalogScenario) expectResult {
	if s == nil || s.Expect == nil {
		return expectResult{"–", "none", nil}
	}
	x := s.Expect
	g := gs[groupKey{env, engine, id, variant, x.Part}]
	if g == nil {
		return expectResult{"–", "none", nil}
	}
	for _, u := range x.Unsupported {
		if u == engine && g.errs > 0 && strings.Contains(g.lastErr, "unsupported-capability") {
			return expectResult{"미지원(예상)", "unsupported", nil}
		}
	}
	if g.errs > 0 && g.errs == g.runs {
		return expectResult{"⚠️ 오류", "bad", nil}
	}
	v := g.rows
	what := "rows"
	if x.Field == "count" {
		v, what = g.count, "건수"
	}
	if v == nil {
		return expectResult{"–", "none", nil}
	}
	if *v >= float64(x.Min) {
		return expectResult{fmt.Sprintf("맞음(%s %s ≥ %d)", what, fmtCount(v), x.Min), "ok", v}
	}
	return expectResult{fmt.Sprintf("⚠️ 어긋남(%s %s < %d)", what, fmtCount(v), x.Min), "bad", v}
}

// writeCatalogMatrix는 검색 종류 행렬이다(I3, 사용자 요청 "검색 종류마다 두 엔진"). 줄 = 검색 종류, 칸 = 뜻·읽는 법·시나리오·
// 엔진마다 화면 p50의 가운데 값·결과 확인·엔진 건수 일치. gap 종류는 "IR v0에 없음"으로 남겨 비교에서 빠진 것을 숨기지 않는다.
func writeCatalogMatrix(b *strings.Builder, gs map[groupKey]*catalogGroup, rows []catalogRow, env string, cat *Catalog) {
	engines := distinct(rows, func(r catalogRow) string { return r.Engine })
	sort.Strings(engines)
	fmt.Fprintf(b, "## 검색 종류 행렬 — 환경 %s\n\n", mdCell(env))
	b.WriteString("한 줄이 검색 종류 하나다. 엔진 칸은 그 종류를 재는 변형들의 화면 p50(ms)의 가운데 값과 변형 수다(빈 결과·오류 변형은 뺐다).\n\n")
	b.WriteString("| 검색 종류 | 뜻 | 읽는 법 | 시나리오 |")
	for _, e := range engines {
		fmt.Fprintf(b, " %s 화면 p50 |", mdCell(e))
	}
	b.WriteString(" 결과 확인 | 엔진 건수 일치 |\n|---|---|---|---|")
	for range engines {
		b.WriteString("---|")
	}
	b.WriteString("---|---|\n")
	byType := map[string][]*CatalogScenario{}
	for i := range cat.Scenarios {
		for _, t := range cat.Scenarios[i].Types {
			byType[t] = append(byType[t], &cat.Scenarios[i])
		}
	}
	variants := map[string][]string{}
	for _, r := range rows {
		if !containsString(variants[r.Scenario], r.Variant) {
			variants[r.Scenario] = append(variants[r.Scenario], r.Variant)
		}
	}
	for _, t := range cat.SearchTypes {
		if t.Status == "gap" {
			fmt.Fprintf(b, "| %s | %s | IR v0에 없음 — %s | – |", mdCell(t.Name), mdCell(t.Meaning), mdCell(t.Gap))
			for range engines {
				b.WriteString(" – |")
			}
			b.WriteString(" – | – |\n")
			continue
		}
		var ids []string
		p50s := map[string][]float64{}
		ok, checked, agree, both := 0, 0, 0, 0
		for _, s := range byType[t.ID] {
			if len(variants[s.ID]) == 0 {
				continue
			}
			ids = append(ids, s.ID)
			for _, v := range variants[s.ID] {
				var vals []float64
				for _, e := range engines {
					g := gs[groupKey{env, e, s.ID, v, "screen"}]
					if g != nil && g.empty == 0 && g.errs == 0 {
						if p := quantile(g.client, 0.5); p != nil {
							p50s[e] = append(p50s[e], *p)
						}
					}
					x := expectCell(gs, env, e, s.ID, v, s)
					switch x.state {
					case "ok", "unsupported":
						ok++
						checked++
					case "bad":
						checked++
					}
					if x.value != nil {
						vals = append(vals, *x.value)
					}
				}
				if len(vals) >= 2 {
					both++
					if vals[0] == vals[len(vals)-1] {
						agree++
					}
				}
			}
		}
		if len(ids) == 0 {
			ids = []string{"(이 결과에 없음)"}
		}
		fmt.Fprintf(b, "| %s | %s | %s | %s |", mdCell(t.Name), mdCell(t.Meaning), mdCell(t.Reads), mdCell(strings.Join(ids, ", ")))
		for _, e := range engines {
			if p := quantile(p50s[e], 0.5); p != nil {
				fmt.Fprintf(b, " %s (%d) |", fmtMS(p), len(p50s[e]))
			} else {
				b.WriteString(" – |")
			}
		}
		check, same := "–", "–"
		if checked > 0 {
			check = fmt.Sprintf("%d/%d 맞음", ok, checked)
			if ok < checked {
				check = "⚠️ " + check
			}
		}
		if both > 0 {
			same = fmt.Sprintf("%d/%d", agree, both)
			if agree < both {
				same = "⚠️ " + same
			}
		}
		fmt.Fprintf(b, " %s | %s |\n", check, same)
	}
	b.WriteString("\n")
}

func containsString(list []string, v string) bool {
	for _, x := range list {
		if x == v {
			return true
		}
	}
	return false
}
