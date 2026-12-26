package app

import (
	"bytes"
	"context"
	"encoding/json"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	journal "github.com/life-coding/clips/journal/go"
	jv1 "github.com/life-coding/clips/journal/go/gen/journalv1alpha1"
	"github.com/life-coding/clips/services/forwarder/go/internal/internaltoken"
	"github.com/life-coding/clips/services/forwarder/go/internal/metrics"
	"github.com/life-coding/clips/services/forwarder/go/internal/snapshot"
	"github.com/life-coding/clips/services/forwarder/go/internal/testsink"
)

// fakeServer는 forwarding.yaml의 GET /internal/forwarding/snapshot·POST /internal/forwarding/applied를 **계약대로** 흉내 낸다:
// since 생략은 최신, 리비전 > since면 바로, 아니면 wait초 기다렸다 304, since > 리비전이면 X-Config-Revision-Reset과 최신.
type fakeServer struct {
	mu      sync.Mutex
	rev     uint64
	body    []byte
	changed chan struct{}
	reports []map[string]any
	polls   int
}

func newFakeServer() *fakeServer { return &fakeServer{changed: make(chan struct{})} }

// publish는 규칙 목록으로 새 리비전을 낸다.
func (f *fakeServer) publish(t *testing.T, rules []map[string]any) uint64 {
	t.Helper()
	f.mu.Lock()
	defer f.mu.Unlock()
	f.rev++
	m := map[string]any{
		"revision": f.rev, "created_at": time.Now().UTC().Format(time.RFC3339), "max_enabled_rules": 8,
		"rules":           rules,
		"devices":         []any{map[string]any{"id": 12, "tenant_id": 0, "name": "fw-01", "source_ip": "192.0.2.10"}},
		"device_types":    []any{map[string]any{"code": 1, "name": "NGFW"}},
		"log_type_fields": []any{},
	}
	body, err := json.Marshal(m)
	if err != nil {
		t.Fatal(err)
	}
	d, err := snapshot.Digest(body)
	if err != nil {
		t.Fatal(err)
	}
	m["digest"] = d
	if f.body, err = json.Marshal(m); err != nil {
		t.Fatal(err)
	}
	close(f.changed)
	f.changed = make(chan struct{})
	return f.rev
}

func (f *fakeServer) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	switch r.URL.Path {
	case snapshot.SnapshotPath:
		f.snapshot(w, r)
	case snapshot.AppliedPath:
		var rep map[string]any
		if err := json.NewDecoder(r.Body).Decode(&rep); err != nil {
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		f.mu.Lock()
		f.reports = append(f.reports, rep)
		f.mu.Unlock()
		w.WriteHeader(http.StatusNoContent)
	default:
		w.WriteHeader(http.StatusNotFound)
	}
}

func (f *fakeServer) snapshot(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query()
	wait, _ := strconv.Atoi(q.Get("wait"))
	f.mu.Lock()
	f.polls++
	f.mu.Unlock()
	deadline := time.After(time.Duration(wait) * time.Second)
	for {
		f.mu.Lock()
		rev, body, changed := f.rev, f.body, f.changed
		f.mu.Unlock()
		if rev == 0 {
			w.WriteHeader(http.StatusServiceUnavailable)
			return
		}
		sinceStr := q.Get("since")
		if sinceStr == "" {
			w.Header().Set("ETag", `"`+strconv.FormatUint(rev, 10)+`"`)
			_, _ = w.Write(body)
			return
		}
		since, _ := strconv.ParseUint(sinceStr, 10, 64)
		if since > rev {
			w.Header().Set("X-Config-Revision-Reset", "true")
			_, _ = w.Write(body)
			return
		}
		if rev > since {
			_, _ = w.Write(body)
			return
		}
		select {
		case <-changed:
		case <-deadline:
			w.WriteHeader(http.StatusNotModified)
			return
		case <-r.Context().Done():
			return
		}
	}
}

func (f *fakeServer) lastReport() map[string]any {
	f.mu.Lock()
	defer f.mu.Unlock()
	if len(f.reports) == 0 {
		return nil
	}
	return f.reports[len(f.reports)-1]
}

func ruleJSON(id int64, port int, enabled bool) map[string]any {
	return map[string]any{
		"rule_id": id, "tenant_id": 0, "name": "siem-" + strconv.FormatInt(id, 10), "enabled": enabled, "stream": "received",
		"dest":  map[string]any{"host": "127.0.0.1", "port": port, "protocol": "tcp", "tls": nil},
		"scope": nil, "format": map[string]any{"kind": "raw"}, "framing": "lf", "max_message_bytes": 65536, "catchup_max_eps": 0,
	}
}

type harness struct {
	j      *testsink.Journal
	server *fakeServer
	app    *App
	client *snapshot.Client
	dir    string
	cancel context.CancelFunc
	done   chan struct{}
}

func startHarness(t *testing.T, j *testsink.Journal, srv *fakeServer, dir string) *harness {
	t.Helper()
	// 진짜 server 내부 포트처럼 내부 토큰(시험은 개발 기본값)을 요구한다(FX10).
	hs := httptest.NewServer(internaltoken.Token{}.OrDevelopment().Require(srv))
	t.Cleanup(hs.Close)
	ctx, cancel := context.WithCancel(context.Background())
	log := slog.New(slog.DiscardHandler)
	a := New(ctx, Options{JournalConfig: j.Config, Logger: log})
	c := snapshot.NewClient(snapshot.Options{Target: a, Logger: log, ServerURL: hs.URL, Dir: dir, Process: "forwarder",
		Wait: time.Second})
	h := &harness{j: j, server: srv, app: a, client: c, dir: dir, cancel: cancel, done: make(chan struct{})}
	c.Start(ctx)
	go func() {
		defer close(h.done)
		c.Run(ctx)
	}()
	t.Cleanup(h.stop)
	return h
}

func (h *harness) stop() {
	h.cancel()
	<-h.done
	h.app.Stop()
}

func waitUntil(t *testing.T, what string, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(10 * time.Second)
	for !cond() {
		if time.Now().After(deadline) {
			t.Fatalf("기다렸지만 오지 않았다: %s", what)
		}
		time.Sleep(20 * time.Millisecond)
	}
}

func raw(i int) *jv1.JournalRecord {
	now := time.Now().UnixMicro()
	return &jv1.JournalRecord{EventTimeUs: now, RecvTimeUs: now, DeviceId: 12, DeviceType: 1, Raw: []byte("line " + strconv.Itoa(i))}
}

func consumerFile(j *testsink.Journal, id int64) string {
	return filepath.Join(j.Root, "received", "consumers", snapshot.ConsumerName(id)+".offset")
}

// 스냅샷을 적용해 규칙을 시작하고, 새 리비전으로 규칙을 더하고 지운다(forwarding.md §4.9 "적용"). 지운 규칙은 offset 파일도 지운다.
func TestSnapshotAddAndRemoveRules(t *testing.T) {
	j := testsink.NewJournal(t)
	a, err := testsink.StartTCP(nil, false)
	if err != nil {
		t.Fatal(err)
	}
	defer a.Close()
	b, err := testsink.StartTCP(nil, false)
	if err != nil {
		t.Fatal(err)
	}
	defer b.Close()

	srv := newFakeServer()
	rev1 := srv.publish(t, []map[string]any{ruleJSON(1, a.Port(), true)})
	h := startHarness(t, j, srv, t.TempDir())
	waitUntil(t, "규칙 1 위치 파일", func() bool { _, err := os.Stat(consumerFile(j, 1)); return err == nil })
	if rep := srv.lastReport(); rep == nil || rep["result"] != "applied" || rep["applied_revision"] != float64(rev1) || rep["source"] != "server" {
		t.Fatalf("적용 보고: %v", rep)
	}
	j.Append(t, raw(0))
	a.WaitFor(1, 5*time.Second)

	// 규칙 2를 더한다(long-poll이 바로 받는다).
	srv.publish(t, []map[string]any{ruleJSON(1, a.Port(), true), ruleJSON(2, b.Port(), true)})
	waitUntil(t, "규칙 2 위치 파일", func() bool { _, err := os.Stat(consumerFile(j, 2)); return err == nil })
	j.Append(t, raw(1))
	if got := b.WaitFor(1, 5*time.Second); len(got) != 1 || got[0] != "line 1" {
		t.Fatalf("규칙 2: %q", got)
	}
	a.WaitFor(2, 5*time.Second)

	// 규칙 1을 지운다 → 러너 멈춤 + offset 파일 삭제.
	rev3 := srv.publish(t, []map[string]any{ruleJSON(2, b.Port(), true)})
	waitUntil(t, "규칙 1 위치 파일 삭제", func() bool { _, err := os.Stat(consumerFile(j, 1)); return os.IsNotExist(err) })
	waitUntil(t, "리비전 3 적용", func() bool { r, _ := h.client.AppliedRevision(); return r == rev3 })
	j.Append(t, raw(2))
	b.WaitFor(2, 5*time.Second)
	time.Sleep(200 * time.Millisecond)
	for _, m := range a.Messages() {
		if m == "line 2" {
			t.Fatal("지운 규칙이 계속 보냈다")
		}
	}

	// 지표: 규칙 2만 있고 sending.
	h.app.refreshMetrics(time.Second)
	var p metrics.Process
	if err := json.Unmarshal(*h.app.metrics.Load(), &p); err != nil {
		t.Fatal(err)
	}
	if p.Forwarding == nil || len(p.Forwarding.Rules) != 1 || p.Forwarding.Rules[0].RuleID != 2 || *p.Forwarding.AppliedRevision != rev3 {
		t.Fatalf("지표: %+v", p.Forwarding)
	}
}

// 꺼 둔 규칙은 멈추되 위치 파일을 지킨다(FW-R13). 다시 켜면 그 위치부터 이어 보낸다. 잘못된 규칙은 그 규칙만 실패로 보고한다.
func TestDisableKeepsOffsetAndBadRuleFailsAlone(t *testing.T) {
	j := testsink.NewJournal(t)
	a, err := testsink.StartTCP(nil, false)
	if err != nil {
		t.Fatal(err)
	}
	defer a.Close()
	srv := newFakeServer()
	srv.publish(t, []map[string]any{ruleJSON(1, a.Port(), true)})
	h := startHarness(t, j, srv, t.TempDir())
	waitUntil(t, "위치 파일", func() bool { _, err := os.Stat(consumerFile(j, 1)); return err == nil })
	j.Append(t, raw(0))
	a.WaitFor(1, 5*time.Second)
	time.Sleep(1500 * time.Millisecond) // 확정 주기(1초)를 지나게 한다

	bad := ruleJSON(3, a.Port(), true)
	bad["scope"] = map[string]any{"op": "regex", "field": "user", "pattern": "a.*"}
	rev := srv.publish(t, []map[string]any{ruleJSON(1, a.Port(), false), bad})
	waitUntil(t, "적용 보고", func() bool {
		r := srv.lastReport()
		return r != nil && r["applied_revision"] == float64(rev)
	})
	rep := srv.lastReport()
	rules := rep["rules"].([]any)
	if len(rules) != 2 || rules[0].(map[string]any)["result"] != "applied" || rules[1].(map[string]any)["result"] != "failed" ||
		!strings.Contains(rules[1].(map[string]any)["reason"].(string), "regex") {
		t.Fatalf("규칙별 결과: %v", rules)
	}
	if _, err := os.Stat(consumerFile(j, 1)); err != nil {
		t.Fatalf("꺼 둔 규칙의 위치 파일이 없다: %v", err)
	}
	j.Append(t, raw(1), raw(2)) // 꺼 둔 동안 들어온 로그
	time.Sleep(300 * time.Millisecond)
	if len(a.Messages()) != 1 {
		t.Fatalf("꺼 둔 규칙이 보냈다: %q", a.Messages())
	}
	h.app.refreshMetrics(time.Second)
	var p metrics.Process
	_ = json.Unmarshal(*h.app.metrics.Load(), &p)
	states := map[int64]string{}
	for _, r := range p.Forwarding.Rules {
		states[r.RuleID] = r.State
	}
	if states[1] != metrics.StatePaused || states[3] != metrics.StateError {
		t.Fatalf("상태: %v", states)
	}

	srv.publish(t, []map[string]any{ruleJSON(1, a.Port(), true)})
	got := a.WaitFor(3, 5*time.Second)
	if len(got) < 3 || got[len(got)-1] != "line 2" {
		t.Fatalf("다시 켠 뒤 꺼 둔 동안의 로그를 이어 보내지 않았다: %q", got)
	}
}

// server에 닿지 못하면 로컬에 남긴 마지막 스냅샷(digest가 맞을 때)으로 시작한다. 둘 다 없으면 아무것도 보내지 않는다(§4.9).
func TestStartupRestoresLocalSnapshot(t *testing.T) {
	j := testsink.NewJournal(t)
	a, err := testsink.StartTCP(nil, false)
	if err != nil {
		t.Fatal(err)
	}
	defer a.Close()
	dir := t.TempDir()
	srv := newFakeServer()
	srv.publish(t, []map[string]any{ruleJSON(1, a.Port(), true)})
	h := startHarness(t, j, srv, dir)
	waitUntil(t, "적용", func() bool { _, ok := h.client.AppliedRevision(); return ok })
	h.stop()

	// server 없이 다시 기동.
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	log := slog.New(slog.DiscardHandler)
	app2 := New(ctx, Options{JournalConfig: j.Config, Logger: log})
	defer app2.Stop()
	c2 := snapshot.NewClient(snapshot.Options{Target: app2, Logger: log, ServerURL: "http://127.0.0.1:1", Dir: dir, Wait: time.Second})
	c2.Start(ctx)
	if !app2.Ready() {
		t.Fatal("로컬 스냅샷으로 시작하지 않았다")
	}
	// 로컬 파일이 바뀌었으면(digest 불일치) 쓰지 않는다.
	path := filepath.Join(dir, "forwarding-snapshot.json")
	body, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, bytes.Replace(body, []byte(`"siem-1"`), []byte(`"evil"`), 1), 0o600); err != nil {
		t.Fatal(err)
	}
	app3 := New(ctx, Options{JournalConfig: j.Config, Logger: log})
	defer app3.Stop()
	c3 := snapshot.NewClient(snapshot.Options{Target: app3, Logger: log, Dir: dir, Wait: time.Second})
	c3.Start(ctx)
	if app3.Ready() {
		t.Fatal("digest가 틀린 로컬 스냅샷을 적용했다")
	}
}

func TestPreviewAndTestSend(t *testing.T) {
	j := testsink.NewJournal(t)
	sink, err := testsink.StartTCP(nil, false)
	if err != nil {
		t.Fatal(err)
	}
	defer sink.Close()
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	a := New(ctx, Options{JournalConfig: j.Config, Logger: slog.New(slog.DiscardHandler)})
	defer a.Stop()
	// 이름 표는 적용한 스냅샷의 것을 쓴다(ForwardDraftCommand). 규칙 없는 스냅샷을 먼저 적용한다.
	src := "192.0.2.10"
	a.Apply(&snapshot.Snapshot{Revision: 1, MaxEnabledRules: 8,
		Devices:     []snapshot.Device{{ID: 12, Name: "fw-01", SourceIP: &src}},
		DeviceTypes: []snapshot.DeviceType{{Code: 1, Name: "NGFW"}}})
	other := raw(99)
	other.DeviceType = 4
	j.Append(t, raw(0), raw(1), other, raw(2), raw(3))
	srv := httptest.NewServer(a.Handler())
	defer srv.Close()
	for _, p := range []string{"/health", "/ready"} {
		resp, getErr := http.Get(srv.URL + p)
		if getErr != nil {
			t.Fatal(getErr)
		}
		_ = resp.Body.Close()
		if resp.StatusCode != http.StatusOK {
			t.Fatalf("%s: %d", p, resp.StatusCode)
		}
	}

	draft := map[string]any{"tenant_id": 0, "rule": ruleJSON(1, sink.Port(), true)}
	draft["rule"].(map[string]any)["format"] = map[string]any{"kind": "syslog"}
	draft["rule"].(map[string]any)["scope"] = map[string]any{"op": "eq", "field": "device_type", "value": map[string]any{"type": "int64", "value": 1}}
	body, _ := json.Marshal(draft)
	// FX10: 토큰이 없거나 틀리면 미리 보기·테스트 전송 모두 401이다(Journal을 읽거나 대상에 보내지 않는다).
	for _, path := range []string{PreviewPath, TestPath} {
		for _, token := range []string{"", "wrong-token-but-long-enough-0123456789abcdef"} {
			if code := postInternal(t, srv.URL+path, token, body); code != http.StatusUnauthorized {
				t.Fatalf("%s 토큰 %q: %d", path, token, code)
			}
		}
	}
	resp, err := postWithToken(srv.URL+PreviewPath, internaltoken.DevelopmentDefault, body)
	if err != nil {
		t.Fatal(err)
	}
	var pr previewResult
	if err = json.NewDecoder(resp.Body).Decode(&pr); err != nil {
		t.Fatal(err)
	}
	_ = resp.Body.Close()
	if resp.StatusCode != http.StatusOK || pr.ScannedRecords != 5 || pr.MatchedRecords != 4 || len(pr.Samples) != 3 ||
		!strings.Contains(pr.Samples[0].Message, "fw-01 NGFW") || pr.EstimatedEPS == nil {
		t.Fatalf("미리 보기: status=%d %+v", resp.StatusCode, pr)
	}
	if !contains(pr.Notices, "lf_sanitizes") || contains(pr.Notices, "source_is_appliance") {
		t.Fatalf("안내: %v", pr.Notices)
	}
	if _, statErr := os.Stat(filepath.Join(j.Root, "received", "consumers", "preview.offset")); !os.IsNotExist(statErr) {
		t.Fatal("미리 보기가 위치를 확정했다(offset 파일이 생겼다)")
	}

	resp, err = postWithToken(srv.URL+TestPath, internaltoken.DevelopmentDefault, body)
	if err != nil {
		t.Fatal(err)
	}
	var tr testResult
	_ = json.NewDecoder(resp.Body).Decode(&tr)
	_ = resp.Body.Close()
	if tr.Result != "ok" || tr.MessagesSent != 4 {
		t.Fatalf("테스트 전송: %+v", tr)
	}
	got := sink.WaitFor(4, 5*time.Second)
	if len(got) != 4 || got[0] != "forward test rule=siem-1" {
		t.Fatalf("받은 것: %q", got)
	}

	// 닫힌 포트: 분류만 준다.
	closed := ruleJSON(1, 1, true)
	body, _ = json.Marshal(map[string]any{"tenant_id": 0, "rule": closed, "max_messages": 0})
	resp, err = postWithToken(srv.URL+TestPath, internaltoken.DevelopmentDefault, body)
	if err != nil {
		t.Fatal(err)
	}
	tr = testResult{}
	_ = json.NewDecoder(resp.Body).Decode(&tr)
	_ = resp.Body.Close()
	if tr.Result != "failed" || tr.Category == nil || *tr.Category != "connect_refused" {
		t.Fatalf("닫힌 포트: %+v", tr)
	}

	// 지원하지 않는 범위 → 422 unsupported-filter.
	bad := ruleJSON(1, sink.Port(), true)
	bad["scope"] = map[string]any{"op": "wildcard", "field": "user", "pattern": "a*"}
	body, _ = json.Marshal(map[string]any{"tenant_id": 0, "rule": bad})
	resp, err = postWithToken(srv.URL+PreviewPath, internaltoken.DevelopmentDefault, body)
	if err != nil {
		t.Fatal(err)
	}
	var prob map[string]any
	_ = json.NewDecoder(resp.Body).Decode(&prob)
	_ = resp.Body.Close()
	if resp.StatusCode != http.StatusUnprocessableEntity || prob["type"] != "urn:problem:data.forwarding.unsupported-filter" {
		t.Fatalf("거절: %d %v", resp.StatusCode, prob)
	}
}

func contains(s []string, v string) bool {
	for _, x := range s {
		if x == v {
			return true
		}
	}
	return false
}

// 지운 규칙은 performance 모드의 소비자 위치 사본(segment-format.md §9.1)까지 지운다 — 원본만 지우면 전원 장애 뒤 writer가
// 사본에서 소비자를 되살려 보류가 다시 잡힌다(§9.2, journal.DeleteConsumerOffset).
func TestDeletedRuleRemovesOffsetCopy(t *testing.T) {
	j := testsink.NewJournalWith(t, func(c *journal.Config) {
		c.Mode = journal.ModePerformance
		c.PrimaryMaxBytes, c.SpillMaxBytes = 64<<20, 64<<20 // 시험 머신 디스크 사용률과 무관하게
	})
	cfg, err := j.Config("received")
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	a := New(ctx, Options{JournalConfig: j.Config, Logger: slog.New(slog.DiscardHandler)})
	defer a.Stop()
	framing := "lf"
	rule := snapshot.Rule{
		RuleID: 31, Name: "t", Enabled: true, Stream: "received",
		Dest:   snapshot.Dest{Host: "127.0.0.1", Port: 9, Protocol: "tcp"},
		Format: snapshot.Format{Kind: "raw"}, Framing: &framing, MaxMessageBytes: 65536,
	}
	if res := a.Apply(&snapshot.Snapshot{Revision: 1, Rules: []snapshot.Rule{rule}}); res.Rules[0].Result != "applied" {
		t.Fatalf("적용: %+v", res.Rules[0])
	}
	primary := filepath.Join(cfg.Root, "received", "consumers", "forward-31.offset")
	replica := filepath.Join(cfg.SpillRoot, "received", "consumers", "forward-31.offset")
	waitUntil(t, "위치 파일과 사본", func() bool {
		_, e1 := os.Stat(primary)
		_, e2 := os.Stat(replica)
		return e1 == nil && e2 == nil
	})
	a.Apply(&snapshot.Snapshot{Revision: 2})
	for _, p := range []string{primary, replica} {
		if _, err := os.Stat(p); !os.IsNotExist(err) {
			t.Fatalf("지운 규칙의 위치 파일이 남았다: %s (%v)", p, err)
		}
	}
}

// postWithToken은 내부 토큰 헤더를 단 JSON POST다(비면 헤더 없이).
func postWithToken(url, token string, body []byte) (*http.Response, error) {
	req, err := http.NewRequest(http.MethodPost, url, bytes.NewReader(body))
	if err != nil {
		return nil, err
	}
	req.Header.Set("Content-Type", "application/json")
	if token != "" {
		req.Header.Set(internaltoken.Header, token)
	}
	return http.DefaultClient.Do(req)
}

func postInternal(t *testing.T, url, token string, body []byte) int {
	t.Helper()
	resp, err := postWithToken(url, token, body)
	if err != nil {
		t.Fatal(err)
	}
	_ = resp.Body.Close()
	return resp.StatusCode
}
