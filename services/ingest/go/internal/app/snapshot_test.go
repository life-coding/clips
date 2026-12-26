// 설정 스냅샷 왕복 시험: 목 스냅샷 server(H9 대신) ↔ ingest. ingest-config.yaml의 long-poll·적용 보고·격리 내부 경로를 본다.
package app

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	journalv1alpha1 "github.com/life-coding/clips/journal/go/gen/journalv1alpha1"
	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
	"github.com/life-coding/clips/services/ingest/go/internal/confsync"
	"github.com/life-coding/clips/services/ingest/go/internal/internaltoken"
	"github.com/life-coding/clips/services/ingest/go/internal/parse"
)

// mockServer는 H9의 /internal/config/snapshot·/internal/config/applied를 흉내 낸다.
type mockServer struct {
	t   *testing.T
	srv *httptest.Server

	mu       sync.Mutex
	rev      uint64
	body     []byte
	changed  chan struct{}
	reports  []map[string]any
	polls    int
	reportCh chan map[string]any
}

func newMockServer(t *testing.T) *mockServer {
	m := &mockServer{t: t, changed: make(chan struct{}), reportCh: make(chan map[string]any, 256)}
	mux := http.NewServeMux()
	mux.HandleFunc(confsync.SnapshotPath, m.snapshot)
	mux.HandleFunc(confsync.AppliedPath, m.applied)
	// 진짜 server 내부 포트처럼 내부 토큰(시험은 개발 기본값)을 요구한다(FX10). ingest가 헤더를 빠뜨리면 따라가기가 멈춘다.
	m.srv = httptest.NewServer(internaltoken.Token{}.OrDevelopment().Require(mux))
	t.Cleanup(m.srv.Close)
	return m
}

func (m *mockServer) url() string { return m.srv.URL }

// publish는 스냅샷 객체에 digest를 붙여 새 판으로 내건다. long-poll을 깨운다.
func (m *mockServer) publish(snap map[string]any) {
	m.t.Helper()
	m.publishRaw(uint64(snap["revision"].(int)), withDigest(m.t, snap))
}

func (m *mockServer) publishRaw(rev uint64, body []byte) {
	m.mu.Lock()
	m.rev, m.body = rev, body
	close(m.changed)
	m.changed = make(chan struct{})
	m.mu.Unlock()
}

func withDigest(t *testing.T, snap map[string]any) []byte {
	t.Helper()
	delete(snap, "digest")
	body, err := json.Marshal(snap)
	if err != nil {
		t.Fatal(err)
	}
	d, err := confsync.Digest(body)
	if err != nil {
		t.Fatal(err)
	}
	snap["digest"] = d
	body, err = json.Marshal(snap)
	if err != nil {
		t.Fatal(err)
	}
	return body
}

func (m *mockServer) snapshot(w http.ResponseWriter, req *http.Request) {
	q := req.URL.Query()
	wait, _ := strconv.Atoi(q.Get("wait"))
	deadline := time.After(time.Duration(wait) * time.Second)
	for {
		m.mu.Lock()
		m.polls++
		rev, body, ch := m.rev, m.body, m.changed
		m.mu.Unlock()
		since, err := strconv.ParseUint(q.Get("since"), 10, 64)
		if body != nil && (q.Get("since") == "" || err != nil || rev > since) {
			w.Header().Set("Content-Type", "application/json")
			w.Header().Set("ETag", fmt.Sprintf(`"%d"`, rev))
			_, _ = w.Write(body)
			return
		}
		if wait == 0 {
			w.WriteHeader(http.StatusNotModified)
			return
		}
		select {
		case <-ch:
		case <-deadline:
			w.WriteHeader(http.StatusNotModified)
			return
		case <-req.Context().Done():
			return
		}
	}
}

func (m *mockServer) applied(w http.ResponseWriter, req *http.Request) {
	var r map[string]any
	if err := json.NewDecoder(req.Body).Decode(&r); err != nil {
		http.Error(w, err.Error(), 400)
		return
	}
	m.mu.Lock()
	m.reports = append(m.reports, r)
	m.mu.Unlock()
	select {
	case m.reportCh <- r:
	default:
	}
	w.WriteHeader(http.StatusNoContent)
}

// waitReport는 attempted_revision이 rev인 보고를 기다린다.
func (m *mockServer) waitReport(rev uint64) map[string]any {
	m.t.Helper()
	deadline := time.After(10 * time.Second)
	for {
		select {
		case r := <-m.reportCh:
			if uint64(r["attempted_revision"].(float64)) == rev {
				return r
			}
		case <-deadline:
			m.t.Fatalf("리비전 %d의 적용 보고가 오지 않았다", rev)
		}
	}
}

// baseSnapshot은 시험 판이다: TCP·UDP·HTTP 리스너 셋, 장비 셋(NGFW 호스트 이름, DDOS IP, IPS 토큰).
func baseSnapshot(rev int, ports [3]int) map[string]any {
	return map[string]any{
		"revision": rev, "content_schema_version": schemagen.SchemaVersion, "created_at": "2026-12-07T00:00:00Z",
		"listeners": []any{
			map[string]any{"id": "syslog-udp", "name": "syslog-udp", "protocol": "udp", "bind": "127.0.0.1", "port": ports[0], "enabled": true},
			map[string]any{"id": "syslog-tcp", "name": "syslog-tcp", "protocol": "tcp", "bind": "127.0.0.1", "port": ports[1], "enabled": true},
			map[string]any{"id": "ingest-http", "name": "ingest-http", "protocol": "http", "bind": "127.0.0.1", "port": ports[2], "enabled": true},
			map[string]any{"id": "other-node", "name": "x", "protocol": "udp", "bind": "127.0.0.1", "port": ports[0], "enabled": true,
				"target_instance": "java"},
		},
		"devices": []any{
			device(1, 1, "NGFW-1", map[string]any{"hostnames": []any{"xtg-test"}, "allowed_sources": []any{"127.0.0.1"}}, "hostname_first", nil),
			device(2, 4, "DDOS-1", map[string]any{"source_ips": []any{"127.0.0.1"}}, "ip", nil),
			device(3, 5, "IPS-1", map[string]any{}, "ip", []any{map[string]any{"id": "t1", "sha256": tokenHash(testToken)}}),
		},
		"device_types": []any{}, "log_types": []any{},
	}
}

func device(id, code int, name string, match map[string]any, mode string, tokens []any) map[string]any {
	if tokens == nil {
		tokens = []any{}
	}
	return map[string]any{"id": id, "tenant_id": 0, "site_id": 0, "name": name, "device_type_code": code, "ident_mode": mode,
		"match": match, "log_type_id": nil, "timezone": nil, "enabled": true, "token_hashes": tokens}
}

func freePorts(t *testing.T) [3]int {
	return [3]int{freePort(t, "udp"), freePort(t, "tcp"), freePort(t, "tcp")}
}

// startWithServer는 씨앗 리스너가 있는 설정 파일 + 목 server로 띄운다. 씨앗은 스냅샷이 있으면 무시돼야 한다.
func startWithServer(t *testing.T, m *mockServer, dir string, extra map[string]string) *testApp {
	t.Helper()
	settings := map[string]string{
		"data.ingest.config.server_url": m.url(),
		"data.ingest.config.dir":        filepath.Join(dir, "config"),
		"data.ingest.config.wait":       "2s",
		"data.ingest.quarantine.dir":    filepath.Join(dir, "quarantine"),
	}
	for k, v := range extra {
		settings[k] = v
	}
	return startAppFull(t, `{"id": "seed-udp", "protocol": "udp", "bind": "127.0.0.1", "port": 0}`, settings, "[]")
}

func (a *testApp) listenerIDs() []string {
	var ids []string
	for _, l := range a.listeners.list() {
		ids = append(ids, l.cfg.ID)
	}
	sort.Strings(ids)
	return ids
}

// TestSnapshotApplyAndSwap: 기동 때 server 스냅샷으로 시작(씨앗 무시), 리비전마다 배치 경계에서 교체, 교체 중 TCP로 보낸 줄
// 버림 0, 리스너 차이만 반영, 적용 보고. 반영 지연(IC-N8 목표 5초)을 잰다.
func TestSnapshotApplyAndSwap(t *testing.T) {
	m := newMockServer(t)
	ports := freePorts(t)
	m.publish(baseSnapshot(4, ports))
	a := startWithServer(t, m, t.TempDir(), nil)

	st := a.Config()
	if st.AppliedRevision != 4 || st.Source != "server" {
		t.Fatalf("기동 적용 상태 %+v", st)
	}
	if got := strings.Join(a.listenerIDs(), ","); got != "ingest-http,syslog-tcp,syslog-udp" {
		t.Fatalf("리스너 %s — 씨앗이나 다른 인스턴스 리스너가 열렸다", got)
	}
	if r := m.waitReport(4); r["result"] != "applied" || r["source"] != "server" || r["process"] != "ingest" {
		t.Fatalf("기동 보고 %v", r)
	}
	udpBefore := a.listeners.get("syslog-udp")

	// 교체 중 계속 보낸다(같은 TCP 연결 — 리스너는 바뀌지 않는다).
	conn, err := net.Dial("tcp", a.addr("syslog-tcp"))
	if err != nil {
		t.Fatal(err)
	}
	dpx := goldenLine(t, "dpxIps")
	stop := make(chan struct{})
	sentCh := make(chan int)
	go func() {
		n := 0
		for {
			select {
			case <-stop:
				sentCh <- n
				return
			default:
			}
			if _, err := conn.Write(append(append([]byte{}, dpx...), '\n')); err != nil {
				sentCh <- n
				return
			}
			n++
			if n%50 == 0 {
				time.Sleep(time.Millisecond)
			}
		}
	}()

	var lat []time.Duration
	for rev := 5; rev <= 24; rev++ {
		snap := baseSnapshot(rev, ports)
		// 장비 이름·사이트를 바꿔 장비 표가 실제로 새 판이 되게 한다.
		snap["devices"].([]any)[1].(map[string]any)["site_id"] = rev
		start := time.Now()
		m.publish(snap)
		waitFor(t, "적용", func() bool { return a.Config().AppliedRevision == uint64(rev) })
		lat = append(lat, time.Since(start))
	}
	close(stop)
	sent := <-sentCh
	_ = conn.Close()

	if a.listeners.get("syslog-udp") != udpBefore {
		t.Fatal("바뀌지 않은 리스너를 다시 열었다")
	}
	reg := a.Registry()
	waitFor(t, "TCP 수신", func() bool { return reg.Append.Events.Load() >= uint64(sent) })
	recs := a.stopAndRead()
	sites := map[uint32]bool{}
	for _, r := range recs {
		if r.GetDeviceId() != 2 {
			t.Fatalf("DDOS 줄의 장비 %d", r.GetDeviceId())
		}
		sites[r.GetSiteId()] = true
	}
	if len(recs) != sent {
		t.Fatalf("교체 중 버림: 보냄 %d, Journal %d", sent, len(recs))
	}
	sort.Slice(lat, func(i, j int) bool { return lat[i] < lat[j] })
	t.Logf("반영 지연(server에 내건 뒤 ingest 적용까지, %d회): p50 %v, p95 %v, 최대 %v. 교체 중 보낸 줄 %d건, 본 사이트 판 %d개",
		len(lat), lat[len(lat)/2], lat[len(lat)*95/100], lat[len(lat)-1], sent, len(sites))
	if lat[len(lat)-1] > 5*time.Second {
		t.Fatalf("반영 지연 %v가 목표 5초를 넘는다(IC-N8)", lat[len(lat)-1])
	}
}

// TestSnapshotRejectKeepsPrevious: 잘못된 스냅샷은 적용하지 않고 앞 판을 유지하며 이유를 보고한다(IC-N9). 고쳐진 다음
// 리비전은 적용한다.
func TestSnapshotRejectKeepsPrevious(t *testing.T) {
	m := newMockServer(t)
	ports := freePorts(t)
	m.publish(baseSnapshot(4, ports))
	a := startWithServer(t, m, t.TempDir(), nil)
	m.waitReport(4)
	before := a.Active().Load()

	cases := []struct {
		rev    int
		mutate func(map[string]any) []byte
		reason string
	}{
		{5, func(s map[string]any) []byte {
			b := withDigest(t, s)
			return bytes.Replace(b, []byte(`"NGFW-1"`), []byte(`"NGFW-X"`), 1) // 본문을 바꾸고 digest는 그대로
		}, confsync.ReasonDigestMismatch},
		{6, func(s map[string]any) []byte {
			s["devices"].([]any)[0].(map[string]any)["log_type_id"] = "no-such-log-type"
			return withDigest(t, s)
		}, confsync.ReasonInvalid},
		{7, func(s map[string]any) []byte {
			s["log_types"] = []any{map[string]any{"log_type_id": "acme", "version": 1, "name": "acme@v1", "parser": map[string]any{"id": "x"},
				"log_schema": map[string]any{}, "mappings": []any{map[string]any{}}, "field_ids": map[string]any{}, "module_ids": map[string]any{}}}
			return withDigest(t, s) // 콘텐츠 팩 디렉터리를 설정하지 않았다
		}, confsync.ReasonCompileFailed},
		{8, func(s map[string]any) []byte {
			s["surprise"] = true
			return withDigest(t, s)
		}, confsync.ReasonInvalid},
	}
	for _, c := range cases {
		m.publishRaw(uint64(c.rev), c.mutate(baseSnapshot(c.rev, ports)))
		r := m.waitReport(uint64(c.rev))
		if r["result"] != "failed" || r["reason"] != c.reason || uint64(r["applied_revision"].(float64)) != 4 {
			t.Fatalf("리비전 %d 보고 %v, 기대 %s", c.rev, r, c.reason)
		}
		if a.Active().Load() != before || a.Config().AppliedRevision != 4 || *a.Config().LastResult != "failed" {
			t.Fatalf("리비전 %d: 앞 판을 유지하지 않았다", c.rev)
		}
	}
	m.publish(baseSnapshot(9, ports))
	if r := m.waitReport(9); r["result"] != "applied" {
		t.Fatalf("고친 판 보고 %v", r)
	}
	if a.Config().AppliedRevision != 9 {
		t.Fatalf("고친 판을 적용하지 않았다: %+v", a.Config())
	}
}

// TestRestore: server 없음 → 로컬 마지막 스냅샷으로 기동, 둘 다 없음 → 씨앗(IC-R14, §4.7). 로컬 파일이 깨졌으면 쓰지 않는다.
func TestRestore(t *testing.T) {
	dir := t.TempDir()
	m := newMockServer(t)
	ports := freePorts(t)
	m.publish(baseSnapshot(11, ports))
	a := startWithServer(t, m, dir, nil)
	if a.Config().Source != "server" {
		t.Fatalf("첫 기동 %+v", a.Config())
	}
	a.stopped = true
	if err := a.Stop(context.Background()); err != nil {
		t.Fatal(err)
	}
	m.srv.Close() // server가 멈췄다

	b := startWithServer(t, m, dir, nil)
	if st := b.Config(); st.Source != "local" || st.AppliedRevision != 11 || *st.ServerReachable {
		t.Fatalf("server 없이 기동: %+v", st)
	}
	if got := strings.Join(b.listenerIDs(), ","); got != "ingest-http,syslog-tcp,syslog-udp" {
		t.Fatalf("로컬 스냅샷의 리스너가 아니다: %s", got)
	}
	b.stopped = true
	if err := b.Stop(context.Background()); err != nil {
		t.Fatal(err)
	}

	// 로컬 파일을 한 바이트 바꾸면 digest가 맞지 않아 쓰지 않고 씨앗으로 시작한다.
	local := filepath.Join(dir, "config", "snapshot.json")
	body, err := os.ReadFile(local)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(local, bytes.Replace(body, []byte(`"IPS-1"`), []byte(`"IPS-2"`), 1), 0o600); err != nil {
		t.Fatal(err)
	}
	c := startWithServer(t, m, dir, nil)
	if st := c.Config(); st.Source != "seed" || st.AppliedRevision != uint64(schemagen.SchemaVersion) {
		t.Fatalf("깨진 로컬 스냅샷으로 기동: %+v", st)
	}
	if got := strings.Join(c.listenerIDs(), ","); got != "seed-udp" {
		t.Fatalf("씨앗 리스너가 아니다: %s", got)
	}
}

// TestQuarantineAndReprocess: 로그 유형 없는 등록 장비의 줄 → 원문 저장 + 후보 + 격리(lead 결정 2026-12-07) → 격리 조회 →
// 새 로그 유형(사용자 묶음)을 적용한 스냅샷 → 재처리: 맞는 줄은 Journal(수신 시각 유지), 맞지 않는 줄은 격리에 남는다.
func TestQuarantineAndReprocess(t *testing.T) {
	m := newMockServer(t)
	ports := freePorts(t)
	snap := baseSnapshot(4, ports)
	// 장비 5: 사용자 장비 유형(로그 유형 없음), 출발지 127.0.0.1. DDOS 장비의 IP 키를 빼서 이 장비가 갖는다.
	devs := snap["devices"].([]any)
	devs[1].(map[string]any)["match"] = map[string]any{"source_ips": []any{"192.0.2.2"}}
	snap["devices"] = append(devs, device(5, 1000, "ACME-1", map[string]any{"source_ips": []any{"127.0.0.1"}}, "ip", nil))
	snap["device_types"] = []any{map[string]any{"code": 1000, "name": "ACME_FW", "retired": false, "default_log_type_id": nil}}
	m.publish(snap)
	a := startWithServer(t, m, t.TempDir(), map[string]string{
		"data.ingest.content_dir": filepath.Join(repoRoot(t), "schema"),
	})
	m.waitReport(4)

	lines := []string{
		`<134>Dec  6 10:00:00 fw1 acme: type=traffic time=1733650061 act=accept src=192.0.2.10 dst=198.51.100.20 severity=3`,
		`<134>Dec  6 10:00:01 fw1 acme: type=traffic time=1733650062 act=deny src=192.0.2.11 dst=198.51.100.21 severity=4`,
		`<134>Dec  6 10:00:02 fw1 acme: type=newkind x=1 y=2`,
	}
	udp, err := net.Dial("udp", a.addr("syslog-udp"))
	if err != nil {
		t.Fatal(err)
	}
	for _, l := range lines {
		if _, err := udp.Write([]byte(l)); err != nil {
			t.Fatal(err)
		}
	}
	_ = udp.Close()
	waitFor(t, "격리", func() bool { return a.Quarantine().Usage().WrittenLines == 3 })
	cands := a.Candidates().Snapshot()
	if len(cands) != 1 || cands[0].DeviceID != 5 || cands[0].LogTypeID != "" || cands[0].Count != 3 {
		t.Fatalf("후보 %+v", cands)
	}
	id := cands[0].ID.String()

	// 격리 조회: 최근 것부터, 커서.
	page := a.api(http.MethodGet, "/internal/quarantine?candidate="+id+"&limit=2", "", nil)
	var qp struct {
		CandidateID string `json:"candidate_id"`
		Entries     []struct {
			DeviceID   uint64 `json:"device_id"`
			Raw        string `json:"raw"`
			ListenerID string `json:"listener_id"`
			SourceIP   string `json:"source_ip"`
		} `json:"entries"`
		Page struct {
			NextCursor *string `json:"next_cursor"`
			HasMore    bool    `json:"has_more"`
		} `json:"page"`
		Summary   struct{ Lines int64 }  `json:"summary"`
		Reprocess struct{ State string } `json:"reprocess"`
	}
	if err := json.Unmarshal(page.body, &qp); err != nil || page.status != 200 {
		t.Fatalf("격리 조회 %d %s", page.status, page.body)
	}
	if len(qp.Entries) != 2 || !qp.Page.HasMore || qp.Entries[0].Raw != lines[2] || qp.Summary.Lines != 3 ||
		qp.Entries[0].ListenerID != "syslog-udp" || qp.Entries[0].SourceIP != "127.0.0.1" || qp.Reprocess.State != "none" {
		t.Fatalf("격리 첫 쪽 %s", page.body)
	}
	page = a.api(http.MethodGet, "/internal/quarantine?candidate="+id+"&cursor="+*qp.Page.NextCursor, "", nil)
	if !strings.Contains(string(page.body), `"has_more":false`) || !strings.Contains(string(page.body), "1733650061") {
		t.Fatalf("격리 둘째 쪽 %s", page.body)
	}
	for _, bad := range []string{"candidate=../../etc", "candidate=" + strings.ToUpper(id), "candidate=" + id + "&cursor=x", "candidate=" + id + "&limit=999"} {
		if r := a.api(http.MethodGet, "/internal/quarantine?"+bad, "", nil); r.status != 400 {
			t.Errorf("%s → %d", bad, r.status)
		}
	}

	// 아직 새 로그 유형이 없다 → 409 not-ready.
	cmd := func(minRev int) apiResp {
		return a.api(http.MethodPost, "/internal/quarantine/reprocess", fmt.Sprintf(`{"candidate_id": %q, "min_revision": %d}`, id, minRev), nil)
	}
	if r := cmd(5); r.status != 409 || r.problemType(t) != "urn:problem:data.ingest.reprocess-not-ready" {
		t.Fatalf("not-ready %d %s", r.status, r.body)
	}

	// 리비전 5: acme 로그 유형을 등록하고 장비 5에 정한다.
	snap5 := baseSnapshot(5, ports)
	snap5["devices"] = snap["devices"]
	snap5["device_types"] = snap["device_types"]
	snap5["devices"].([]any)[3].(map[string]any)["log_type_id"] = "acme"
	snap5["log_types"] = []any{acmeLogType(t)}
	m.publish(snap5)
	if r := m.waitReport(5); r["result"] != "applied" {
		t.Fatalf("acme 판 보고 %v", r)
	}
	if r := cmd(5); r.status != 202 || !strings.Contains(string(r.body), `"state":"running"`) && !strings.Contains(string(r.body), `"state":"done"`) {
		t.Fatalf("재처리 시작 %d %s", r.status, r.body)
	}
	waitFor(t, "재처리", func() bool { return a.Quarantine().State(cands[0].ID).State == "done" })
	st := a.Quarantine().State(cands[0].ID)
	if st.LinesTotal != 3 || st.LinesDone != 2 || st.LinesUnmatched != 1 || st.Revision != 5 {
		t.Fatalf("재처리 상태 %+v", st)
	}
	if sum := a.Quarantine().CandidateSummary(cands[0].ID); sum.Lines != 1 {
		t.Fatalf("재처리 뒤 남은 격리 %d줄, 기대 1(맞지 않은 줄)", sum.Lines)
	}
	if r := cmd(5); r.status != 202 || !strings.Contains(string(r.body), `"state":"done"`) {
		t.Fatalf("두 번째 재처리는 done을 돌려준다: %d %s", r.status, r.body)
	}
	recs := a.stopAndRead()
	var raw, parsed []*journalv1alpha1.JournalRecord
	for _, r := range recs {
		if r.GetModuleId() == 1_000_000_001 {
			parsed = append(parsed, r)
		} else if r.GetDeviceId() == 5 && r.GetFlags()&parse.FlagParseFailed != 0 {
			raw = append(raw, r)
		}
	}
	if len(raw) != 3 || len(parsed) != 2 {
		t.Fatalf("원문 저장 %d건(기대 3), 재처리 %d건(기대 2)", len(raw), len(parsed))
	}
	for i, p := range parsed {
		if p.GetRecvTimeUs() != raw[i].GetRecvTimeUs() || p.GetSchemaVersion() != 5 || p.GetDeviceId() != 5 {
			t.Fatalf("재처리 레코드 %d: recv %d(원래 %d), schema_version %d", i, p.GetRecvTimeUs(), raw[i].GetRecvTimeUs(), p.GetSchemaVersion())
		}
	}

}

// acmeLogType은 mapcompile/testdata/acme 묶음을 LogTypeBundle 모양으로 만든다. 번호 대장은 server가 하듯 칸 순서대로
// 블록 안에서 발급한다(원래 이름 i, raw 500+i).
func acmeLogType(t *testing.T) map[string]any {
	t.Helper()
	dir := filepath.Join(repoRoot(t), "services", "ingest", "go", "internal", "mapcompile", "testdata", "acme")
	load := func(name string) map[string]any {
		b, err := os.ReadFile(filepath.Join(dir, name))
		if err != nil {
			t.Fatal(err)
		}
		var v map[string]any
		if err := json.Unmarshal(b, &v); err != nil {
			t.Fatal(err)
		}
		return v
	}
	logSchema := load("log-schema.json")
	const block = 1_000_000_000
	typeFor := map[string]string{"string": "string", "long": "int64", "int": "int32", "ip": "ip"}
	var entries []any
	for i, raw := range logSchema["acme_traffic"].(map[string]any)["fields"].([]any) {
		f := raw.(map[string]any)
		name := f["fieldName"].(string)
		entries = append(entries,
			map[string]any{"field_id": block + i, "key": "acme_traffic." + name, "layer": "device:acme_traffic", "type": typeFor[f["type"].(string)]},
			map[string]any{"field_id": block + 500 + i, "key": "acme_traffic.raw." + name, "layer": "device:acme_traffic", "type": "string"})
	}
	return map[string]any{
		"log_type_id": "acme", "version": 1, "name": "acme@v1",
		"parser": load("parser.json"), "log_schema": logSchema,
		"mappings": []any{load("mapping.json")}, "dictionaries": []any{load("dictionary.json")},
		"field_ids":  map[string]any{"module_device_blocks": map[string]any{"acme_traffic": block}, "entries": entries},
		"module_ids": map[string]any{"modules": []any{map[string]any{"module_id": block + 1, "module": "acme_traffic", "source_log_id": "traffic"}}},
	}
}
