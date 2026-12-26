// 리스너 조회 API(/internal/listeners) 루프백 테스트 (ops-metrics.yaml S5: 조회만).
package app

import (
	"encoding/json"
	"io"
	"net"
	"net/http"
	"runtime"
	"strconv"
	"strings"
	"testing"

	"github.com/life-coding/clips/services/ingest/go/internal/internaltoken"
)

type apiResp struct {
	status int
	header http.Header
	body   []byte
}

func (a *testApp) api(method, path, body string, header map[string]string) apiResp {
	a.t.Helper()
	var r io.Reader
	if body != "" {
		r = strings.NewReader(body)
	}
	req, err := http.NewRequest(method, "http://"+a.MetricsAddr().String()+path, r)
	if err != nil {
		a.t.Fatal(err)
	}
	if body != "" {
		req.Header.Set("Content-Type", "application/json")
	}
	// 내부 경로는 토큰을 요구한다(FX10). 시험 앱은 설정이 없어 개발 기본값이다 — header가 덮어쓸 수 있다.
	req.Header.Set(internaltoken.Header, internaltoken.DevelopmentDefault)
	for k, v := range header {
		req.Header.Set(k, v)
	}
	return doAPI(a.t, req)
}

func doAPI(t *testing.T, req *http.Request) apiResp {
	t.Helper()
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	b, err := io.ReadAll(resp.Body)
	if err != nil {
		t.Fatal(err)
	}
	return apiResp{resp.StatusCode, resp.Header, b}
}

type listenerJSON struct {
	ID       string  `json:"id"`
	Name     string  `json:"name"`
	Protocol string  `json:"protocol"`
	Bind     string  `json:"bind"`
	Port     int     `json:"port"`
	Enabled  bool    `json:"enabled"`
	Status   string  `json:"status"`
	Error    *string `json:"error"`
	Since    string  `json:"since"`
	Counters struct {
		ID                  string  `json:"id"`
		ReceivedEventsTotal *uint64 `json:"received_events_total"`
	} `json:"counters"`
}

func (r apiResp) listener(t *testing.T) listenerJSON {
	t.Helper()
	var l listenerJSON
	if err := json.Unmarshal(r.body, &l); err != nil {
		t.Fatalf("Listener 해석: %v: %s", err, r.body)
	}
	return l
}

func (r apiResp) problemType(t *testing.T) string {
	t.Helper()
	if ct := r.header.Get("Content-Type"); ct != "application/problem+json" {
		t.Errorf("problem의 Content-Type이 %q다", ct)
	}
	var p struct {
		Type   string `json:"type"`
		Status int    `json:"status"`
	}
	if err := json.Unmarshal(r.body, &p); err != nil {
		t.Fatalf("problem 해석: %v: %s", err, r.body)
	}
	if p.Status != r.status {
		t.Errorf("problem.status %d, HTTP %d", p.Status, r.status)
	}
	return p.Type
}

func (a *testApp) listIDs() []string {
	a.t.Helper()
	r := a.api(http.MethodGet, "/internal/listeners", "", nil)
	if r.status != http.StatusOK {
		a.t.Fatalf("목록 %d: %s", r.status, r.body)
	}
	var out struct {
		Status    string         `json:"status"`
		Listeners []listenerJSON `json:"listeners"`
	}
	if err := json.Unmarshal(r.body, &out); err != nil {
		a.t.Fatal(err)
	}
	if out.Status != "ok" {
		a.t.Errorf("목록 status %q", out.Status)
	}
	ids := make([]string, 0, len(out.Listeners))
	for _, l := range out.Listeners {
		ids = append(ids, l.ID)
	}
	return ids
}

// freePort는 루프백에서 지금 비어 있는 포트를 고른다(항상 1024 이상인 임시 포트 범위).
func freePort(t *testing.T, network string) int {
	t.Helper()
	switch network {
	case "udp":
		c, err := net.ListenPacket("udp", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		defer c.Close()
		return c.LocalAddr().(*net.UDPAddr).Port
	default:
		l, err := net.Listen("tcp", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		defer l.Close()
		return l.Addr().(*net.TCPAddr).Port
	}
}

// TestListenerAPIReadOnly: 목록·단건은 지금 판(씨앗)으로 연 리스너를 보이고, 추가·삭제 경로는 없다(405, S5).
func TestListenerAPIReadOnly(t *testing.T) {
	a := startApp(t, nil, "")
	if got := a.listIDs(); strings.Join(got, ",") != "ngfw-udp,ddos-tcp,ips-http" {
		t.Fatalf("씨앗 리스너 목록 %v", got)
	}
	r := a.api(http.MethodGet, "/internal/listeners/ddos-tcp", "", map[string]string{"X-Request-Id": "req-123"})
	if r.status != 200 || r.header.Get("X-Request-Id") != "req-123" {
		t.Fatalf("단건 %d", r.status)
	}
	if l := r.listener(t); l.Status != "listening" || l.Port == 0 || l.Counters.ID != "ddos-tcp" || l.Bind != "127.0.0.1" {
		t.Fatalf("단건 %+v", l)
	}
	if strings.Contains(string(r.body), "device_type") || strings.Contains(string(r.body), "format_version") {
		t.Fatalf("S5에서 뺀 칸이 있다: %s", r.body)
	}
	for _, c := range []struct{ method, path string }{
		{http.MethodPost, "/internal/listeners"}, {http.MethodPut, "/internal/listeners"},
		{http.MethodDelete, "/internal/listeners/ddos-tcp"}, {http.MethodPost, "/internal/listeners/ddos-tcp"},
	} {
		if r := a.api(c.method, c.path, `{"protocol": "udp", "port": 5514}`, nil); r.status != 405 || r.header.Get("Allow") != "GET" {
			t.Errorf("%s %s %d", c.method, c.path, r.status)
		}
	}
	if got := a.listIDs(); len(got) != 3 {
		t.Fatalf("405 뒤 목록이 바뀌었다 %v", got)
	}
	if r := a.api(http.MethodGet, "/internal/listenersX", "", nil); r.status != 404 {
		t.Errorf("비슷한 경로 %d", r.status)
	}
	for _, id := range []string{"UPPER", "a%2Fb", "a.b", strings.Repeat("a", 65), "no-such"} {
		if r := a.api(http.MethodGet, "/internal/listeners/"+id, "", nil); r.status != 404 || r.problemType(t) != "urn:problem:common.not-found" {
			t.Errorf("GET %s %d", id, r.status)
		}
	}
}

// TestListenerAPINotOnNonLoopback: 지표 주소가 루프백이 아니면 관리 API를 달지 않는다(404). 지표는 그대로다.
// 모든 인터페이스에 바인드하므로 Windows에서는 방화벽 확인 창이 뜰 수 있어 건너뛴다(Linux에서 돈다).
func TestListenerAPINotOnNonLoopback(t *testing.T) {
	if runtime.GOOS == "windows" {
		t.Skip("0.0.0.0 바인드는 Windows 방화벽 확인 창을 띄운다. Linux에서 확인한다")
	}
	a := startApp(t, map[string]string{"data.ingest.metrics_addr": "0.0.0.0:0"}, "")
	port := a.MetricsAddr().(*net.TCPAddr).Port
	base := "http://127.0.0.1:" + strconv.Itoa(port)
	for _, c := range []struct{ method, path string }{
		{http.MethodGet, "/internal/listeners"},
		{http.MethodGet, "/internal/quarantine?candidate=" + strings.Repeat("0", 32)},
	} {
		req, err := http.NewRequest(c.method, base+c.path, strings.NewReader("{}"))
		if err != nil {
			t.Fatal(err)
		}
		if r := doAPI(t, req); r.status != http.StatusNotFound {
			t.Errorf("%s %s %d", c.method, c.path, r.status)
		}
	}
	waitFor(t, "첫 지표", func() bool { return a.Registry().Snapshot() != nil })
	resp, err := http.Get(base + "/internal/metrics")
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Errorf("지표 %d", resp.StatusCode)
	}
}

func TestListenerAPIOnlyOnLoopback(t *testing.T) {
	cases := map[string]bool{
		"127.0.0.1:9101": true, "[::1]:9101": true,
		"0.0.0.0:9101": false, "[::]:9101": false, "192.0.2.1:9101": false,
	}
	for s, want := range cases {
		addr, err := net.ResolveTCPAddr("tcp", s)
		if err != nil {
			t.Fatal(err)
		}
		if got := isLoopback(addr); got != want {
			t.Errorf("%s: %v, 기대 %v", s, got, want)
		}
	}
}

// FX10: 리스너 조회·격리 원본·재처리는 내부 토큰을 요구한다. 없음·틀림은 같은 401이고 이유를 적지 않는다. 지표는 토큰 없이 연다.
func TestInternalAPIRequiresToken(t *testing.T) {
	a := startApp(t, nil, "")
	id := strings.Repeat("0", 32)
	paths := []struct{ method, path, body string }{
		{http.MethodGet, "/internal/listeners", ""},
		{http.MethodGet, "/internal/listeners/ddos-tcp", ""},
		{http.MethodGet, "/internal/quarantine?candidate=" + id, ""},
		{http.MethodPost, "/internal/quarantine/reprocess", `{"candidate_id":"` + id + `","min_revision":1}`},
	}
	for _, c := range paths {
		var bodies []string
		for _, token := range []string{"", "wrong-token-but-long-enough-0123456789abcdef"} {
			r := a.api(c.method, c.path, c.body, map[string]string{internaltoken.Header: token})
			if r.status != http.StatusUnauthorized {
				t.Errorf("%s %s 토큰 %q: %d", c.method, c.path, token, r.status)
			}
			bodies = append(bodies, string(r.body))
		}
		if bodies[0] != bodies[1] {
			t.Errorf("%s: 없음과 틀림의 응답이 다르다", c.path)
		}
	}
	if r := a.api(http.MethodGet, "/internal/listeners", "", nil); r.status != http.StatusOK {
		t.Errorf("맞는 토큰인데 %d", r.status)
	}
	waitFor(t, "첫 지표", func() bool { return a.Registry().Snapshot() != nil })
	resp, err := http.Get("http://" + a.MetricsAddr().String() + "/internal/metrics")
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Errorf("지표는 토큰 없이 열려야 한다: %d", resp.StatusCode)
	}
}
