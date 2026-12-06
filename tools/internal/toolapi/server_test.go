package toolapi

import (
	"bytes"
	"encoding/json"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/life-coding/clips/tools/internal/allow"
	"github.com/life-coding/clips/tools/internal/library"
	"github.com/life-coding/clips/tools/internal/runctl"
	"github.com/life-coding/clips/tools/internal/scenario"
	"github.com/life-coding/clips/tools/internal/store"
	"github.com/life-coding/clips/tools/internal/verify"
)

const testToken = "dev-not-a-real-token-0123456789" // gitleaks:allow — 명백한 가짜 값

type fixture struct {
	srv  *httptest.Server
	st   *store.Store
	logs *bytes.Buffer
	now  time.Time
}

func newFixture(t *testing.T, allowSpec string) *fixture {
	t.Helper()
	st, err := store.Open(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	lib, err := library.Load("", st)
	if err != nil {
		t.Skipf("내장 원천을 찾지 못했다: %v", err)
	}
	al, err := allow.Parse(allowSpec)
	if err != nil {
		t.Fatal(err)
	}
	f := &fixture{st: st, logs: &bytes.Buffer{}, now: time.Now()}
	s := New(Config{
		Token: testToken, Listen: "127.0.0.1:0", TLSMode: "none", Version: "test", Lib: lib, Allow: al, // gitleaks:allow — 위 가짜 상수를 넘긴다
		Runs: runctl.New(runctl.Options{Store: st}), Log: slog.New(slog.NewTextHandler(f.logs, nil)),
		Now: func() time.Time { return f.now },
	})
	f.srv = httptest.NewServer(s)
	t.Cleanup(f.srv.Close)
	return f
}

// result는 응답의 상태·머리다. 본문은 do 안에서 다 읽고 닫는다.
type result struct {
	StatusCode int
	Header     http.Header
}

func (f *fixture) do(t *testing.T, method, path string, body any, token string) (*result, []byte) {
	t.Helper()
	var rd io.Reader
	switch b := body.(type) {
	case nil:
	case []byte:
		rd = bytes.NewReader(b)
	case string:
		rd = strings.NewReader(b)
	default:
		raw, _ := json.Marshal(b)
		rd = bytes.NewReader(raw)
	}
	req, _ := http.NewRequest(method, f.srv.URL+path, rd)
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	req.Header.Set("Content-Type", "application/json")
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	out, _ := io.ReadAll(resp.Body)
	_ = resp.Body.Close()
	return &result{StatusCode: resp.StatusCode, Header: resp.Header}, out
}

func problemType(b []byte) string {
	var p struct {
		Type string `json:"type"`
	}
	_ = json.Unmarshal(b, &p)
	return p.Type
}

func TestAuth(t *testing.T) {
	f := newFixture(t, "")
	if r, _ := f.do(t, "GET", api+"/info", nil, ""); r.StatusCode != 401 {
		t.Fatalf("토큰 없음: %d", r.StatusCode)
	}
	if r, _ := f.do(t, "GET", api+"/info", nil, testToken); r.StatusCode != 200 {
		t.Fatalf("맞는 토큰: %d", r.StatusCode)
	}
	if r, _ := f.do(t, "GET", "/", nil, ""); r.StatusCode != 200 {
		t.Fatalf("정적 화면은 토큰 없이: %d", r.StatusCode)
	}
	for i := 0; i < authFailLimit; i++ {
		f.do(t, "GET", api+"/info", nil, "wrong-token-value")
	}
	r, _ := f.do(t, "GET", api+"/info", nil, testToken)
	if r.StatusCode != 429 {
		t.Fatalf("실패 %d번 뒤: %d (429여야 한다)", authFailLimit, r.StatusCode)
	}
	f.now = f.now.Add(2 * time.Minute)
	if later, _ := f.do(t, "GET", api+"/info", nil, testToken); later.StatusCode != 200 {
		t.Fatalf("1분 뒤: %d", later.StatusCode)
	}
	if strings.Contains(f.logs.String(), "wrong-token-value") || strings.Contains(f.logs.String(), testToken) {
		t.Fatal("토큰 값이 로그에 찍혔다")
	}
	if r.Header.Get("Content-Security-Policy") == "" || r.Header.Get("Access-Control-Allow-Origin") != "" {
		t.Fatal("보안 머리가 틀렸다(CSP 있어야, CORS 없어야)")
	}
}

func TestBodyLimitAndStrictJSON(t *testing.T) {
	f := newFixture(t, "")
	big := `{"name":"` + strings.Repeat("a", MaxBodyBytes) + `"}`
	if r, b := f.do(t, "POST", api+"/targets", big, testToken); r.StatusCode != 413 {
		t.Fatalf("1 MiB 초과: %d %s", r.StatusCode, b)
	}
	if r, _ := f.do(t, "POST", api+"/targets", `{"name":"x","protocol":"tcp","host":"127.0.0.1","port":1,"bogus":1}`, testToken); r.StatusCode != 400 {
		t.Fatalf("모르는 필드: %d", r.StatusCode)
	}
	if r, _ := f.do(t, "GET", api+"/scenarios/..%2f..%2fetc", nil, testToken); r.StatusCode != 400 && r.StatusCode != 404 {
		t.Fatalf("경로 조작 ID: %d", r.StatusCode)
	}
	if r, _ := f.do(t, "GET", api+"/scenarios/BAD_ID", nil, testToken); r.StatusCode != 400 {
		t.Fatalf("규칙 밖 ID: %d", r.StatusCode)
	}
}

func TestTargetsAndAllowlist(t *testing.T) {
	f := newFixture(t, "192.0.2.0/24:5514")
	r, b := f.do(t, "POST", api+"/targets", map[string]any{"name": "Lab Ingest", "protocol": "tcp", "host": "192.0.2.10", "port": 5514}, testToken)
	if r.StatusCode != 201 || !strings.Contains(string(b), `"allowed":true`) || !strings.Contains(string(b), `"id":"lab-ingest"`) {
		t.Fatalf("허용된 대상 저장: %d %s", r.StatusCode, b)
	}
	r, b = f.do(t, "POST", api+"/targets", map[string]any{"name": "other", "protocol": "tcp", "host": "192.0.2.10", "port": 6514}, testToken)
	if r.StatusCode != 201 || !strings.Contains(string(b), `"allowed":false`) {
		t.Fatalf("포트가 다른 대상은 저장은 되고 허용되지 않아야 한다: %s", b)
	}
	sc := map[string]any{"scenario": map[string]any{
		"format_version": 1, "name": "x",
		"targets": []any{map[string]any{"target_id": "other"}},
		"mix":     []any{map[string]any{"template": "builtin:traffic_allow", "weight": 1}},
		"rate":    map[string]any{"mode": "constant", "eps": 10},
	}}
	r, b = f.do(t, "POST", api+"/runs", sc, testToken)
	if r.StatusCode != 403 || problemType(b) != ProblemTargetNotAllowed {
		t.Fatalf("허용 밖 실행: %d %s", r.StatusCode, b)
	}
}

func TestLoopbackOnlyWithoutAllowlist(t *testing.T) {
	f := newFixture(t, "")
	sc := map[string]any{"format_version": 1, "name": "x",
		"targets": []any{map[string]any{"name": "t", "protocol": "udp", "host": "10.0.0.5", "port": 514}},
		"mix":     []any{map[string]any{"template": "builtin:traffic_allow", "weight": 1}},
		"rate":    map[string]any{"mode": "constant", "eps": 10}}
	r, b := f.do(t, "POST", api+"/scenarios/validate", sc, testToken)
	if r.StatusCode != 200 || !strings.Contains(string(b), `"ok":false`) || !strings.Contains(string(b), "루프백") {
		t.Fatalf("허용 목록 없으면 루프백만: %d %s", r.StatusCode, b)
	}
}

func TestTemplates(t *testing.T) {
	f := newFixture(t, "")
	if r, b := f.do(t, "PUT", api+"/templates/builtin:traffic_allow", map[string]any{}, testToken); r.StatusCode != 409 || problemType(b) != ProblemBuiltinReadonly {
		t.Fatalf("내장 고치기: %d %s", r.StatusCode, b)
	}
	bad := map[string]any{"id": "user:bad", "name": "bad", "format": map[string]any{"kind": "csv"},
		"fields": []any{map[string]any{"name": "a", "generator": map[string]any{"kind": "int_range", "min": 5, "max": 1}}}}
	r, b := f.do(t, "POST", api+"/templates", bad, testToken)
	if r.StatusCode != 422 || problemType(b) != ProblemTemplateInvalid || !strings.Contains(string(b), "fields[0].generator.max") {
		t.Fatalf("컴파일 실패: %d %s", r.StatusCode, b)
	}
	good := map[string]any{"id": "user:fw", "name": "fw", "format": map[string]any{"kind": "kv"},
		"header": map[string]any{"kind": "rfc3164"},
		"fields": []any{
			map[string]any{"name": "src", "generator": map[string]any{"kind": "ip", "cidr": []string{"10.0.0.0/24"}, "cardinality": 5}},
			map[string]any{"name": "act", "generator": map[string]any{"kind": "enum", "values": []any{map[string]any{"value": "allow", "weight": 1}}}},
		}}
	if r, b := f.do(t, "POST", api+"/templates", good, testToken); r.StatusCode != 201 {
		t.Fatalf("저장: %d %s", r.StatusCode, b)
	}
	if r, _ := f.do(t, "POST", api+"/templates", good, testToken); r.StatusCode != 409 {
		t.Fatalf("같은 ID: %d", r.StatusCode)
	}
	prev := map[string]any{"template": good, "seed": 11, "count": 3}
	_, b1 := f.do(t, "POST", api+"/templates/preview", prev, testToken)
	_, b2 := f.do(t, "POST", api+"/templates/preview", prev, testToken)
	if string(b1) != string(b2) || !strings.Contains(string(b1), `"seed":11`) || !strings.Contains(string(b1), "act=allow") {
		t.Fatalf("미리보기 재현: %s / %s", b1, b2)
	}
	_, exp := f.do(t, "GET", api+"/templates/export", nil, testToken)
	if r, b := f.do(t, "POST", api+"/templates/import?on_conflict=rename", exp, testToken); r.StatusCode != 200 || !strings.Contains(string(b), `"user:fw":"user:fw-2"`) {
		t.Fatalf("가져오기(이름 바꾸기): %d %s", r.StatusCode, b)
	}
}

// 저장 건수 대조: 가짜 stats server로 판정을 본다. 장비 미등록은 loss가 아니라 unverifiable이다.
func TestVerify(t *testing.T) {
	var deviceCount, unregCount int64
	stats := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != verify.StatsPath || r.Header.Get("Authorization") != "Bearer dev-not-a-real-query-token" {
			w.WriteHeader(401)
			return
		}
		raw, _ := io.ReadAll(r.Body)
		n := deviceCount
		if strings.Contains(string(raw), `"value":{"type":"int64","value":0}`) {
			n = unregCount
		}
		w.Header().Set("Content-Type", "application/json")
		if strings.Contains(string(raw), "group_by") {
			_, _ = io.WriteString(w, `{"meta":{},"result":{"columns":[{"name":"module_id","role":"dimension"},{"name":"events","role":"metric"}],"rows":[[2101,`+itoa(n)+`]]}}`)
			return
		}
		_, _ = io.WriteString(w, `{"meta":{},"result":{"columns":[{"name":"count","role":"metric"}],"rows":[[`+itoa(n)+`]]}}`)
	}))
	defer stats.Close()

	f := newFixture(t, "")
	sent := int64(1000)
	mod := int64(2101)
	ended := f.now.Add(-time.Minute).UTC().Format(time.RFC3339)
	rec := runctl.RunRecord{
		Summary:  runctl.RunSummary{RunID: "run-1", StartedAt: f.now.Add(-2 * time.Minute).UTC().Format(time.RFC3339), EndedAt: &ended, State: "finished"},
		Scenario: &scenario.Scenario{FormatVersion: 1, Name: "v"},
		Totals:   runctl.RunCounters{SentEvents: &sent},
		Modules:  []runctl.ModuleStatus{{Template: "builtin:traffic_allow", ModuleID: &mod, SentEvents: &sent}},
	}
	if err := f.st.Put(store.KindRuns, "run-1", rec); err != nil {
		t.Fatal(err)
	}
	q := map[string]any{"base_url": stats.URL, "token": "dev-not-a-real-query-token"} // gitleaks:allow — 명백한 가짜 값
	check := func(body map[string]any, want, reason string) {
		t.Helper()
		r, b := f.do(t, "POST", api+"/runs/run-1/verify", body, testToken)
		if r.StatusCode != 200 || !strings.Contains(string(b), `"verdict":"`+want+`"`) || (reason != "" && !strings.Contains(string(b), reason)) {
			t.Fatalf("판정 %s(%s)이어야 한다: %d %s", want, reason, r.StatusCode, b)
		}
	}
	check(map[string]any{"query": q}, "unverifiable", "no_device_ids")
	deviceCount, unregCount = 0, 1000
	check(map[string]any{"query": q, "device_ids": []int{9001}}, "unverifiable", "sender_unregistered")
	deviceCount, unregCount = 0, 0
	check(map[string]any{"query": q, "device_ids": []int{9001}}, "unverifiable", "no_records")
	deviceCount = 1000
	check(map[string]any{"query": q, "device_ids": []int{9001}}, "match", "")
	deviceCount = 990
	check(map[string]any{"query": q, "device_ids": []int{9001}}, "loss", `"loss_ratio":0.01`)
	deviceCount = 1500
	check(map[string]any{"query": q, "device_ids": []int{9001}}, "contaminated", "")

	// module_id가 없는 템플릿(사용자 템플릿)이 섞이면 partial
	rec.Modules = append(rec.Modules, runctl.ModuleStatus{Template: "user:x", SentEvents: &sent})
	if err := f.st.Put(store.KindRuns, "run-1", rec); err != nil {
		t.Fatal(err)
	}
	deviceCount = 1000
	check(map[string]any{"query": q, "device_ids": []int{9001}}, "partial", `"not_comparable":true`)
	// 질의 server가 실패하면 판정을 지어내지 않고 502
	if r, b := f.do(t, "POST", api+"/runs/run-1/verify", map[string]any{"query": map[string]any{"base_url": stats.URL, "token": "wrong"}, "device_ids": []int{9001}}, testToken); r.StatusCode != 502 || problemType(b) != ProblemQueryFailed {
		t.Fatalf("질의 실패: %d %s", r.StatusCode, b)
	}

	r, b := f.do(t, "POST", api+"/runs/run-1/verify", map[string]any{"query": map[string]any{"base_url": "http://10.9.9.9:8080"}, "device_ids": []int{1}}, testToken)
	if r.StatusCode != 403 || problemType(b) != ProblemTargetNotAllowed {
		t.Fatalf("허용 밖 질의 주소: %d %s", r.StatusCode, b)
	}
	if strings.Contains(f.logs.String(), "dev-not-a-real-query-token") {
		t.Fatal("질의 토큰이 로그에 찍혔다")
	}
	var saved runctl.RunRecord
	_ = f.st.Get(store.KindRuns, "run-1", &saved)
	raw, _ := json.Marshal(saved)
	if strings.Contains(string(raw), "dev-not-a-real-query-token") {
		t.Fatal("질의 토큰이 실행 기록에 저장됐다")
	}
}

func itoa(n int64) string {
	b, _ := json.Marshal(n)
	return string(b)
}

func TestSelfSignedCertReused(t *testing.T) {
	dir := t.TempDir()
	crt, key := filepath.Join(dir, "s.crt"), filepath.Join(dir, "s.key")
	now := time.Now()
	_, fp1, created1, err := LoadOrCreateCert(crt, key, []string{"127.0.0.1", "localhost"}, now)
	if err != nil || !created1 {
		t.Fatalf("처음: %v %v", err, created1)
	}
	_, fp2, created2, err := LoadOrCreateCert(crt, key, []string{"127.0.0.1"}, now)
	if err != nil || created2 || fp1 != fp2 {
		t.Fatalf("다시 쓰기: %v created=%v %s %s", err, created2, fp1, fp2)
	}
	_, fp3, created3, _ := LoadOrCreateCert(crt, key, []string{"127.0.0.1"}, now.Add(400*24*time.Hour))
	if !created3 || fp3 == fp1 {
		t.Fatal("만료된 인증서를 새로 만들지 않았다")
	}
}
