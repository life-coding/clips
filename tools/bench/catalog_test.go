package main

// 질의 목록 테스트: 목록 검사, 요청 본문이 spec 스키마(spec/openapi/data-query.yaml + spec/ir)에 맞는지,
// 셸 목록(queries.tsv)이 최신인지, run-catalog.sh가 루프백 가짜 서버로 끝까지 도는지, 리포트가 나오는지.
// 외부 네트워크를 쓰지 않는다(AGENTS.md §6).

import (
	"bytes"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"testing"

	"github.com/santhosh-tekuri/jsonschema/v6"
	"gopkg.in/yaml.v3"
)

// repoRoot는 이 테스트 파일 위치에서 저장소 루트를 찾는다(작업 디렉터리에 기대지 않는다).
func repoRoot(t *testing.T) string {
	t.Helper()
	// 다른 OS용으로 만든 테스트 실행 파일(GOOS=linux go test -c)을 돌릴 때는 소스 경로가 맞지 않아 직접 준다.
	if root := os.Getenv("BENCH_REPO_ROOT"); root != "" {
		return root
	}
	_, file, _, ok := runtime.Caller(0)
	if !ok {
		t.Fatal("테스트 파일 위치를 알 수 없다")
	}
	return filepath.Dir(filepath.Dir(filepath.Dir(file))) // <repo>/tools/bench/catalog_test.go
}

func mustCatalog(t *testing.T) *Catalog {
	t.Helper()
	c, err := ParseCatalog(embeddedCatalog)
	if err != nil {
		t.Fatalf("목록이 검사를 통과하지 못했다: %v", err)
	}
	return c
}

func TestCatalogValid(t *testing.T) {
	c := mustCatalog(t)
	seen := map[string]bool{}
	for _, v := range c.Variants() {
		k := v.Scenario.ID + " " + v.Name
		if seen[k] {
			t.Errorf("변형 이름이 겹친다: %s", k)
		}
		seen[k] = true
	}
	// 사용자 요구에 적힌 화면 시나리오가 빠지지 않았는지 본다.
	want := []string{"Q1.entry", "Q1.count", "Q1.next", "Q1.deep", "Q2", "Q3", "Q4", "Q5", "Q12", "Q6",
		"Q7.src", "Q7.sig", "Q8.5m", "Q8.1d", "Q9", "Q10", "Q11"}
	ids := map[string]bool{}
	for _, s := range c.Scenarios {
		ids[s.ID] = true
	}
	for _, id := range want {
		if !ids[id] {
			t.Errorf("시나리오 %s가 없다", id)
		}
	}
}

func TestCatalogRejectsMistakes(t *testing.T) {
	base := string(embeddedCatalog)
	cases := map[string]string{
		"ID 중복":        strings.Replace(base, `"id": "Q1.count"`, `"id": "Q1.entry"`, 1),
		"모르는 자리":       strings.Replace(base, `"to": "{{to}}"`, `"to": "{{until}}"`, 1),
		"없는 고르기":       strings.Replace(base, `{{pick:ip.src_ip}}`, `{{pick:ip.dst_ip}}`, 1),
		"페이지 크기 상한 넘음": strings.Replace(base, `"page_size": [100, 1000]`, `"page_size": [100, 5000]`, 1),
		"모르는 칸":        strings.Replace(base, `"version": 1,`, `"version": 1, "stages": [],`, 1),
	}
	for name, src := range cases {
		if src == base {
			t.Fatalf("%s: 바꿀 곳을 찾지 못했다(목록이 바뀌었다)", name)
		}
		if _, err := ParseCatalog([]byte(src)); err == nil {
			t.Errorf("%s: 거절해야 한다", name)
		}
	}
}

// specValidator는 data-query.yaml의 요청 스키마(SearchRequestIr·StatsRequestIr)와 그 ir이 가리키는
// spec/ir JSON Schema로 요청 본문을 검사한다. OpenAPI 쪽은 이 요청 형식이 쓰는 키워드(required,
// properties, additionalProperties: false, EngineName pattern)만 본다.
type specValidator struct {
	requests map[string]openAPIObject // api(search|stats) → 요청 스키마
	engine   *regexp.Regexp
	ir       map[string]*jsonschema.Schema
}

type openAPIObject struct {
	Required             []string                  `yaml:"required"`
	AdditionalProperties *bool                     `yaml:"additionalProperties"`
	Properties           map[string]map[string]any `yaml:"properties"`
	Pattern              string                    `yaml:"pattern"`
	XJSONSchema          string                    `yaml:"x-json-schema"`
}

func newSpecValidator(t *testing.T) *specValidator {
	t.Helper()
	spec := filepath.Join(repoRoot(t), "spec")
	raw, err := os.ReadFile(filepath.Join(spec, "openapi", "data-query.yaml"))
	if err != nil {
		t.Fatal(err)
	}
	var doc struct {
		Components struct {
			Schemas map[string]openAPIObject `yaml:"schemas"`
		} `yaml:"components"`
	}
	if err := yaml.Unmarshal(raw, &doc); err != nil {
		t.Fatalf("data-query.yaml: %v", err)
	}
	s := doc.Components.Schemas
	v := &specValidator{requests: map[string]openAPIObject{"search": s["SearchRequestIr"], "stats": s["StatsRequestIr"]},
		ir: map[string]*jsonschema.Schema{}}
	v.engine = regexp.MustCompile(s["EngineName"].Pattern)

	c := jsonschema.NewCompiler()
	c.AssertFormat()
	ids := map[string]string{}
	for _, name := range []string{"common", "filter", "query", "aggregation"} {
		f, err := os.Open(filepath.Join(spec, "ir", name+".schema.json"))
		if err != nil {
			t.Fatal(err)
		}
		d, err := jsonschema.UnmarshalJSON(f)
		_ = f.Close()
		if err != nil {
			t.Fatal(err)
		}
		id, _ := d.(map[string]any)["$id"].(string)
		if err := c.AddResource(id, d); err != nil {
			t.Fatal(err)
		}
		ids[name+".schema.json"] = id
	}
	for api, req := range v.requests {
		if req.AdditionalProperties == nil || *req.AdditionalProperties {
			t.Fatalf("%s 요청 스키마가 닫혀 있지 않다(테스트 가정이 바뀌었다)", api)
		}
		ref, _ := req.Properties["ir"]["$ref"].(string)
		target := s[strings.TrimPrefix(ref, "#/components/schemas/")].XJSONSchema
		id := ids[filepath.Base(target)]
		if id == "" {
			t.Fatalf("%s: ir 스키마 위치를 찾지 못했다(%q → %q)", api, ref, target)
		}
		sch, err := c.Compile(id)
		if err != nil {
			t.Fatal(err)
		}
		v.ir[api] = sch
	}
	return v
}

func (v *specValidator) check(api, body string) error {
	req, ok := v.requests[api]
	if !ok {
		return fmt.Errorf("api %q", api)
	}
	var top map[string]json.RawMessage
	if err := json.Unmarshal([]byte(body), &top); err != nil {
		return err
	}
	for _, k := range req.Required {
		if _, ok := top[k]; !ok {
			return fmt.Errorf("필수 %s가 없다", k)
		}
	}
	for k := range top {
		if _, ok := req.Properties[k]; !ok {
			return fmt.Errorf("스키마에 없는 키 %s", k)
		}
	}
	if e, ok := top["engine"]; ok {
		var s string
		if err := json.Unmarshal(e, &s); err != nil || !v.engine.MatchString(s) {
			return fmt.Errorf("engine %s가 EngineName에 맞지 않는다", e)
		}
	}
	inst, err := jsonschema.UnmarshalJSON(bytes.NewReader(top["ir"]))
	if err != nil {
		return err
	}
	return v.ir[api].Validate(inst)
}

// fillSample은 실행할 때 채우는 자리를 그럴듯한 값으로 채운다(셸이 하는 일과 같은 모양).
func fillSample(c *Catalog, body, order string) string {
	r := strings.NewReplacer("{{from}}", "2026-12-02T00:00:00Z", "{{to}}", "2026-12-03T00:00:00Z",
		"{{recv_from}}", "2026-12-02T00:00:00Z", "{{recv_to}}", "2026-12-03T00:00:00Z",
		"{{interval}}", "1h", "{{order}}", order)
	body = r.Replace(body)
	for _, p := range c.Picks {
		for _, f := range p.Fields {
			body = strings.ReplaceAll(body, `"{{pick:`+p.ID+`.`+f.Name+`}}"`, string(f.Default))
		}
	}
	return body
}

func TestCatalogBodiesMatchSpec(t *testing.T) {
	c := mustCatalog(t)
	v := newSpecValidator(t)
	n := 0
	for _, vr := range c.Variants() {
		for _, call := range vr.Scenario.Calls {
			body, err := vr.RenderBody(call)
			if err != nil {
				t.Fatal(err)
			}
			ir := fillSample(c, body, "desc")
			if strings.Contains(ir, "{{") {
				t.Errorf("%s %s %s: 채우지 못한 자리: %s", vr.Scenario.ID, vr.Name, call.Part, ir)
				continue
			}
			if call.Page > 1 { // 셸이 커서를 붙인 모양도 맞아야 한다
				ir = `{"page":{"cursor":"c2"},` + strings.TrimPrefix(ir, "{")
			}
			if err := v.check(call.API, `{"ir":`+ir+`,"engine":"clickhouse"}`); err != nil {
				t.Errorf("%s %s %s: spec에 맞지 않는다: %v\n%s", vr.Scenario.ID, vr.Name, call.Part, err, ir)
			}
			n++
		}
	}
	for _, p := range c.Picks {
		q, err := p.PickQuery()
		if err != nil {
			t.Fatal(err)
		}
		for _, order := range []string{"asc", "desc"} {
			if err := v.check("stats", `{"ir":`+fillSample(c, q, order)+`}`); err != nil {
				t.Errorf("고르기 %s(%s): spec에 맞지 않는다: %v", p.ID, order, err)
			}
		}
	}
	if n == 0 {
		t.Fatal("검사한 요청이 없다")
	}
}

func TestCatalogTSVUpToDate(t *testing.T) {
	var buf bytes.Buffer
	if err := mustCatalog(t).WriteTSV(&buf); err != nil {
		t.Fatal(err)
	}
	got, err := os.ReadFile(filepath.Join(repoRoot(t), "tools", "bench", "catalog", "queries.tsv"))
	if err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(got, buf.Bytes()) {
		t.Fatal("queries.tsv가 queries.json과 다르다. bench catalog export -out tools/bench/catalog/queries.tsv로 다시 만든다")
	}
}

func TestCatalogCSVHeaderMatchesScript(t *testing.T) {
	src, err := os.ReadFile(filepath.Join(repoRoot(t), "tools", "bench", "catalog", "run-catalog.sh"))
	if err != nil {
		t.Fatal(err)
	}
	want := "readonly CSV_HEADER='" + strings.Join(catalogCSVHeader, ",") + "'"
	if !strings.Contains(string(src), want) {
		t.Fatalf("run-catalog.sh의 CSV_HEADER가 bench와 다르다. 기대: %s", want)
	}
}

// fakeQueryServer는 clips-server 질의 API 흉내다. 받은 요청을 spec으로 검사하고(어긋나면 기록),
// 드문 값("v-asc")으로 거른 질의는 0건을 돌려준다. 커서는 c<다음 페이지 번호>이고 12쪽에서 끝난다.
type fakeQueryServer struct {
	v   *specValidator
	mu  sync.Mutex
	bad []string
}

func (f *fakeQueryServer) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	api := map[string]string{"/api/v1/logs/search": "search", "/api/v1/stats/query": "stats"}[r.URL.Path]
	raw, _ := io.ReadAll(r.Body)
	body := string(raw)
	f.mu.Lock()
	if api == "" {
		f.bad = append(f.bad, "경로 "+r.URL.Path)
	} else if err := f.v.check(api, body); err != nil {
		f.bad = append(f.bad, fmt.Sprintf("%s: %v: %s", api, err, body))
	}
	f.mu.Unlock()
	var req struct {
		IR struct {
			Limit int `json:"limit"`
			Page  struct {
				Cursor string `json:"cursor"`
			} `json:"page"`
			Sort []struct {
				Order string `json:"order"`
			} `json:"sort"`
			Aggregation struct {
				Kind   string   `json:"kind"`
				Fields []string `json:"fields"`
				Sort   []struct {
					Order string `json:"order"`
				} `json:"sort"`
			} `json:"aggregation"`
		} `json:"ir"`
		Engine string `json:"engine"`
	}
	if err := json.Unmarshal(raw, &req); err != nil || api == "" {
		w.WriteHeader(http.StatusBadRequest)
		_, _ = io.WriteString(w, `{"type":"urn:problem:common.bad-request","detail":"bad, \"x\"\nline"}`)
		return
	}
	rare := strings.Contains(body, "v-asc")
	meta := func(rows int) string {
		return fmt.Sprintf(`"meta":{"engine":%q,"took_ms":7,"store_took_ms":null,"returned_rows":%d,"truncated":false}`, req.Engine, rows)
	}
	w.Header().Set("Content-Type", "application/json")
	ir := req.IR
	if api == "search" {
		n := ir.Limit
		if n == 0 {
			n = 100
		}
		if rare {
			n = 0
		}
		page := 1
		if ir.Page.Cursor != "" {
			page, _ = strconv.Atoi(strings.TrimPrefix(ir.Page.Cursor, "c"))
		}
		next := "null"
		if n > 0 && page < 12 {
			next = fmt.Sprintf(`"c%d"`, page+1)
		}
		// 행 하나만 넣는다. 기준 시각 찾기가 event_time을 읽는다. msg는 행 안의 "took_ms" 글자가
		// meta 읽기를 속이지 않는지 본다.
		edge := "2026-12-03T10:00:00.250Z"
		if len(ir.Sort) > 0 && ir.Sort[0].Order == "asc" {
			edge = "2026-12-01T00:00:00Z"
		}
		rows := ""
		if n > 0 {
			rows = `{"fields":{"event_time":"` + edge + `","msg":"\"took_ms\":999"}}`
		}
		_, _ = fmt.Fprintf(w, `{"rows":[%s],%s,"page":{"has_more":%v,"next_cursor":%s}}`, rows, meta(n), next != "null", next)
		return
	}
	var row string
	switch ir.Aggregation.Kind {
	case "count", "distinct_count":
		c := 1234
		if rare {
			c = 0
		}
		row = strconv.Itoa(c)
	case "group_by":
		if len(ir.Aggregation.Sort) == 1 && strings.Contains(body, `"alias":"n"`) {
			// 값 고르기: 필드마다 그럴듯한 값 + 건수.
			order := ir.Aggregation.Sort[0].Order
			var vals []string
			for _, fld := range ir.Aggregation.Fields {
				switch fld {
				case "dst_port", "device_id":
					vals = append(vals, "7")
				case "src_ip":
					vals = append(vals, `"10.0.0.1"`)
				case "src_country":
					vals = append(vals, `"KR"`)
				case "url":
					vals = append(vals, `"/login.php?id=`+order+`"`)
				default:
					vals = append(vals, `"v-`+order+`"`)
				}
			}
			row = strings.Join(vals, ",") + ",3"
			if order == "asc" && strings.Contains(body, `"url"`) {
				row = `"/v-asc/page",1`
			}
		} else {
			row = `"traffic","allow",10`
		}
	default:
		row = `"2026-12-03T00:00:00Z",5`
	}
	_, _ = fmt.Fprintf(w, `{%s,"result":{"columns":[{"name":"x","role":"metric"}],"rows":[[%s]]}}`, meta(1), row)
}

// findBash는 테스트에 쓸 bash를 찾는다. BENCH_TEST_BASH로 줄 수 있다. Windows의 System32\bash.exe는
// WSL로 넘어가 루프백 서버에 닿지 못할 수 있어 쓰지 않는다.
func findBash(t *testing.T) string {
	t.Helper()
	if p := os.Getenv("BENCH_TEST_BASH"); p != "" {
		return p
	}
	p, err := exec.LookPath("bash")
	if err != nil || strings.Contains(strings.ToLower(p), `\system32\`) {
		t.Skip("bash가 없다(BENCH_TEST_BASH로 줄 수 있다)")
	}
	for _, tool := range []string{"curl", "awk"} {
		if _, err := exec.LookPath(tool); err != nil {
			t.Skip(tool + "이 없다")
		}
	}
	return p
}

func TestRunCatalogScript(t *testing.T) {
	bash := findBash(t)
	fake := &fakeQueryServer{v: newSpecValidator(t)}
	srv := httptest.NewServer(fake)
	defer srv.Close()
	dir := t.TempDir()
	out := filepath.ToSlash(filepath.Join(dir, "r.csv"))
	script := filepath.ToSlash(filepath.Join(repoRoot(t), "tools", "bench", "catalog", "run-catalog.sh"))
	cmd := exec.Command(bash, script, "--server", srv.URL, "--engine", "lucene", "--env", "test-loop",
		"--eps", "2000", "--repeat", "2", "--warmup", "1", "--out", out,
		"--only", "Q1.entry,Q1.deep,Q2,Q4,Q11,Q10", "--periods", "1h,all")
	var stderr bytes.Buffer
	cmd.Stderr = &stderr
	if err := cmd.Run(); err != nil {
		t.Fatalf("run-catalog.sh 실패: %v\n%s", err, stderr.String())
	}
	if len(fake.bad) > 0 {
		t.Fatalf("스크립트가 spec에 맞지 않는 요청을 보냈다:\n%s", strings.Join(fake.bad, "\n"))
	}
	rows, err := readCatalogCSV(out)
	if err != nil {
		t.Fatal(err)
	}
	get := func(scn, variant, round, user, part string) *catalogRow {
		for i := range rows {
			r := &rows[i]
			if r.Scenario == scn && r.Variant == variant && r.Round == round && r.User == user && r.Part == part {
				return r
			}
		}
		t.Fatalf("줄이 없다: %s %s %s %s %s", scn, variant, round, user, part)
		return nil
	}
	// 첫 진입: 화면 줄 + 호출 4개, 적재 건수는 서버에 물은 값, 첫 회차는 워밍업(first).
	s := get("Q1.entry", "1h.p1000", "w1", "1", "screen")
	if s.Cache != "first" || s.Loaded != "1234" || s.EPS != "2000" || s.Client == nil || s.Count == nil || *s.Count != 1234 ||
		s.Rows == nil || *s.Rows != 1000 || s.Took == nil || *s.Took != 7 || s.Store != nil || s.Error != "" {
		t.Errorf("Q1.entry 화면 줄이 이상하다: %+v", *s)
	}
	for _, p := range []string{"list", "count", "histogram", "scope"} {
		if r := get("Q1.entry", "1h.p100", "2", "1", p); r.Cache != "warm" || r.Client == nil {
			t.Errorf("Q1.entry %s 줄이 이상하다: %+v", p, *r)
		}
	}
	// 깊은 페이지: 10쪽까지 따라간다(가짜 서버는 12쪽까지 있다).
	if r := get("Q1.deep", "all.p100", "1", "1", "screen"); r.Error != "" || r.Rows == nil || *r.Rows != 100 {
		t.Errorf("Q1.deep이 이상하다: %+v", *r)
	}
	// 드문 값은 0건이고 빈 결과로 표시한다. 흔한 값은 아니다.
	if r := get("Q2", "1h.rare", "1", "1", "screen"); !r.Empty {
		t.Errorf("Q2 드문 값이 빈 결과로 표시되지 않았다: %+v", *r)
	}
	if r := get("Q2", "1h.common", "1", "1", "screen"); r.Empty || r.Error != "" {
		t.Errorf("Q2 흔한 값이 이상하다: %+v", *r)
	}
	// 대시보드는 사용자 5명 × 위젯 10개.
	for u := 1; u <= 5; u++ {
		get("Q11", "1h", "1", strconv.Itoa(u), "screen")
		get("Q11", "1h", "1", strconv.Itoa(u), "w10")
	}
	if r := get("Q10", "all", "1", "1", "screen"); r.Count == nil || *r.Count != 1234 {
		t.Errorf("Q10 값이 count 칸에 없다: %+v", *r)
	}
	notes, err := os.ReadFile(out + ".notes")
	if err != nil || !strings.Contains(string(notes), `q2.action(1h, common) = "v-desc"`) ||
		!strings.Contains(string(notes), `url.url(1h, common) = "login.ph"`) {
		t.Errorf("고른 값 기록이 이상하다: %v\n%s", err, notes)
	}

	// 사람이 복사해 쓸 curl 명령: 고른 값이 채워지고, 셸 문법이 맞아야 한다.
	pc := exec.Command(bash, script, "--server", srv.URL, "--engine", "lucene", "--print-curl", "Q2", "24h.common")
	printed, err := pc.Output()
	if err != nil {
		t.Fatalf("--print-curl 실패: %v", err)
	}
	if strings.Count(string(printed), "curl -sS") != 3 || !strings.Contains(string(printed), `"value":"v-desc"`) ||
		!strings.Contains(string(printed), "wait;") {
		t.Errorf("--print-curl 출력이 이상하다:\n%s", printed)
	}
	syntax := exec.Command(bash, "-n")
	syntax.Stdin = bytes.NewReader(printed)
	if b, err := syntax.CombinedOutput(); err != nil {
		t.Errorf("--print-curl 출력이 셸 문법에 맞지 않는다: %v %s\n%s", err, b, printed)
	}

	// 같은 결과로 리포트를 만든다.
	md := filepath.Join(dir, "r.md")
	if err := catalogCommand([]string{"report", "-in", out, "-out", md}, os.Stdout, os.Stderr); err != nil {
		t.Fatal(err)
	}
	b, _ := os.ReadFile(md)
	for _, want := range []string{"## 한눈에 보기", "## 지표 설명", "## 환경 test-loop", "### Q1.entry — 검색 화면 첫 진입", "⚠️", "list "} {
		if !strings.Contains(string(b), want) {
			t.Errorf("리포트에 %q가 없다", want)
		}
	}
	if dump := os.Getenv("BENCH_TEST_DUMP"); dump != "" { // 사람이 눈으로 볼 때만 쓴다
		_ = os.WriteFile(filepath.Join(dump, "print-curl.txt"), printed, 0o600)
		_ = os.WriteFile(filepath.Join(dump, "report.md"), b, 0o600)
	}
}

func TestRunCatalogScriptReportsHTTPError(t *testing.T) {
	bash := findBash(t)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusUnprocessableEntity)
		_, _ = io.WriteString(w, `{"title":"limit, exceeded","detail":"a\nb"}`)
	}))
	defer srv.Close()
	out := filepath.ToSlash(filepath.Join(t.TempDir(), "e.csv"))
	script := filepath.ToSlash(filepath.Join(repoRoot(t), "tools", "bench", "catalog", "run-catalog.sh"))
	cmd := exec.Command(bash, script, "--server", srv.URL, "--engine", "clickhouse", "--env", "e",
		"--repeat", "1", "--warmup", "0", "--out", out, "--only", "Q1.count", "--periods", "1h",
		"--anchor", "2026-12-03T00:00:00Z", "--data-from", "2026-12-01T00:00:00Z", "--loaded", "5")
	if b, err := cmd.CombinedOutput(); err != nil {
		t.Fatalf("run-catalog.sh 실패: %v\n%s", err, b)
	}
	rows, err := readCatalogCSV(out) // 오류 본문의 쉼표·줄바꿈이 CSV를 깨지 않아야 읽힌다
	if err != nil {
		t.Fatal(err)
	}
	if len(rows) != 2 || rows[0].Part != "screen" || !strings.Contains(rows[0].Error, "HTTP 422") ||
		!strings.HasPrefix(rows[1].Error, "HTTP 422") {
		t.Fatalf("오류 줄이 이상하다: %+v", rows)
	}
}

func TestCatalogReportTwoEngines(t *testing.T) {
	csvText := strings.Join(catalogCSVHeader, ",") + "\n" +
		"2026-12-03T00:00:00Z,wsl,clickhouse,100,,Q7.src,1h,w1,1,screen,90,,,,,,first,\n" +
		"2026-12-03T00:00:00Z,wsl,clickhouse,100,,Q7.src,1h,w1,1,stats,90,80,,10,,,first,\n" +
		"2026-12-03T00:00:01Z,wsl,clickhouse,100,,Q7.src,1h,1,1,screen,10,8,,10,,,warm,\n" +
		"2026-12-03T00:00:01Z,wsl,clickhouse,100,,Q7.src,1h,1,1,stats,10,8,,10,,,warm,\n" +
		"2026-12-03T00:00:02Z,wsl,lucene,100,,Q7.src,1h,1,1,screen,30,25,20,10,,,warm,\n" +
		"2026-12-03T00:00:02Z,wsl,lucene,100,,Q7.src,1h,1,1,stats,30,25,20,10,,,warm,\n"
	rows, err := parseCatalogCSV(strings.NewReader(csvText), "t")
	if err != nil {
		t.Fatal(err)
	}
	var b bytes.Buffer
	if err := writeCatalogReport(&b, rows, mustCatalog(t), []string{"t.csv"}); err != nil {
		t.Fatal(err)
	}
	md := b.String()
	for _, want := range []string{"clickhouse 1개, lucene 0개", "| 1h | clickhouse | 10.0 / 10.0 | 90.0 (first) | 8.0 | – | 10 |",
		"| 1h | lucene | 30.0 / 30.0 | – | 25.0 | 20.0 |"} {
		if !strings.Contains(md, want) {
			t.Errorf("리포트에 %q가 없다:\n%s", want, md)
		}
	}
}

// TestCatalogReportMatrix는 검색 종류 행렬(I3): 결과 확인(맞음·어긋남·미지원 예상), 엔진 건수 일치, gap 줄을 본다.
func TestCatalogReportMatrix(t *testing.T) {
	h := strings.Join(catalogCSVHeader, ",") + "\n"
	row := func(engine, scn, variant, part, client, rows, count, errText string) string {
		return "2026-12-10T00:00:00Z,live," + engine + ",100,," + scn + "," + variant + ",1,1," + part + "," + client +
			",,," + rows + "," + count + ",,warm," + errText + "\n"
	}
	csvText := h +
		row("clickhouse", "M.attacks", "24h", "screen", "12", "3", "", "") +
		row("clickhouse", "M.attacks", "24h", "table", "12", "3", "", "") +
		row("lucene", "M.attacks", "24h", "screen", "5", "", "", "HTTP 422 urn:problem:data.query.unsupported-capability") +
		row("lucene", "M.attacks", "24h", "table", "5", "", "", "HTTP 422 urn:problem:data.query.unsupported-capability") +
		row("clickhouse", "M.in", "1h", "screen", "20", "", "", "") +
		row("clickhouse", "M.in", "1h", "count", "8", "", "40", "") +
		row("lucene", "M.in", "1h", "screen", "30", "", "", "") +
		row("lucene", "M.in", "1h", "count", "9", "", "41", "") +
		row("clickhouse", "M.cidr", "1h", "screen", "7", "", "", "") +
		row("clickhouse", "M.cidr", "1h", "count", "7", "", "0", "")
	rows, err := parseCatalogCSV(strings.NewReader(csvText), "t")
	if err != nil {
		t.Fatal(err)
	}
	var b bytes.Buffer
	if err := writeCatalogReport(&b, rows, mustCatalog(t), []string{"t.csv"}); err != nil {
		t.Fatal(err)
	}
	md := b.String()
	for _, want := range []string{
		"## 검색 종류 행렬 — 환경 live",
		"| 공격 단위 원천 |", // 지원 종류 줄
		"미지원(예상)",      // lucene이 원천 attacks를 못 한다고 알린 것은 실패가 아니다
		"맞음(rows 3 ≥ 1)",
		"⚠️ 어긋남(건수 0 < 1)", // CIDR이 0건 — 시간을 믿지 않는다
		"⚠️ 0/1",           // IN 목록: 두 엔진 건수 40 ≠ 41
		"IR v0에 없음 — 원문(raw)에 전문 색인이 없고", // gap 줄(끝 일치·와일드카드·정규식은 S15·I4에서 지원으로 옮겼다)
		"| 결과 확인 |",
	} {
		if !strings.Contains(md, want) {
			t.Errorf("리포트에 %q가 없다", want)
		}
	}
}
