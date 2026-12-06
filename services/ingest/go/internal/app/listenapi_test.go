// 리스너 관리 API(/internal/listeners) 루프백 테스트 (작업 D2, ops-metrics.yaml S4).
package app

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"testing"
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
	ID            string  `json:"id"`
	Name          string  `json:"name"`
	Protocol      string  `json:"protocol"`
	Bind          string  `json:"bind"`
	Port          int     `json:"port"`
	DeviceType    string  `json:"device_type"`
	FormatVersion *string `json:"format_version"`
	Enabled       bool    `json:"enabled"`
	Status        string  `json:"status"`
	Since         string  `json:"since"`
	Counters      struct {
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

func specJSON(protocol string, port int, extra string) string {
	s := fmt.Sprintf(`{"protocol": %q, "bind": "127.0.0.1", "port": %d, "device_type": "DDOS"`, protocol, port)
	if extra != "" {
		s += ", " + extra
	}
	return s + "}"
}

// TestListenerAPILifecycle: 목록 → 추가(실제로 열린다, 받은 줄이 Journal로) → 단건 → 지표 → 중지(멱등) →
// 같은 요청을 다시 보내면 다시 열린다(실패·중지가 흔적을 남기지 않는다).
func TestListenerAPILifecycle(t *testing.T) {
	a := startApp(t, nil, "")
	if got := a.listIDs(); strings.Join(got, ",") != "ngfw-udp,ddos-tcp,ips-http" {
		t.Fatalf("설정 파일 리스너 목록 %v", got)
	}
	cfgL := a.api(http.MethodGet, "/internal/listeners/ddos-tcp", "", nil).listener(t)
	if cfgL.DeviceType != "DDOS" || cfgL.Status != "listening" || cfgL.Port == 0 || cfgL.Name != "ddos-tcp" {
		t.Errorf("설정 파일 리스너 %+v", cfgL)
	}

	port := freePort(t, "tcp")
	r := a.api(http.MethodPost, "/internal/listeners", specJSON("tcp", port, `"name": "dpx 추가"`),
		map[string]string{"X-Request-Id": "req-123"})
	if r.status != http.StatusCreated {
		t.Fatalf("추가 %d: %s", r.status, r.body)
	}
	if r.header.Get("X-Request-Id") != "req-123" {
		t.Errorf("X-Request-Id를 그대로 돌려주지 않았다: %q", r.header.Get("X-Request-Id"))
	}
	l := r.listener(t)
	wantID := "tcp-" + strconv.Itoa(port)
	if l.ID != wantID || l.Status != "listening" || l.Port != port || l.Bind != "127.0.0.1" ||
		l.DeviceType != "DDOS" || l.Name != "dpx 추가" || !l.Enabled || l.Since == "" || l.Counters.ID != wantID {
		t.Errorf("응답 %+v", l)
	}
	if loc := r.header.Get("Location"); loc != "/internal/listeners/"+wantID {
		t.Errorf("Location %q", loc)
	}

	// 201이면 이미 바인드가 끝났다: 바로 연결해 보낸다.
	c, err := net.Dial("tcp", net.JoinHostPort("127.0.0.1", strconv.Itoa(port)))
	if err != nil {
		t.Fatalf("201 뒤 연결: %v", err)
	}
	dpx := goldenLine(t, "dpxIps")
	const n = 20
	for range n {
		if _, err := c.Write(append(append([]byte{}, dpx...), '\n')); err != nil {
			t.Fatal(err)
		}
	}
	if err := c.Close(); err != nil {
		t.Fatal(err)
	}
	waitFor(t, "API 리스너 수신", func() bool { return a.Addr(wantID) != nil && a.Registry().Append.Events.Load() >= n })

	if g := a.api(http.MethodGet, "/internal/listeners/"+wantID, "", nil); g.status != http.StatusOK ||
		g.listener(t).Counters.ReceivedEventsTotal == nil || *g.listener(t).Counters.ReceivedEventsTotal != n {
		t.Errorf("단건 %d: %s", g.status, g.body)
	}

	// 지표: instance go, 새 리스너 행.
	a.Registry().Refresh()
	var m struct {
		Process  string `json:"process"`
		Instance string `json:"instance"`
		Ingest   struct {
			Listeners []struct {
				ID string `json:"id"`
			} `json:"listeners"`
		} `json:"ingest"`
	}
	if err := json.Unmarshal(a.Registry().Snapshot(), &m); err != nil {
		t.Fatal(err)
	}
	if m.Process != "ingest" || m.Instance != "go" || len(m.Ingest.Listeners) != 4 {
		t.Errorf("지표 %+v", m)
	}

	// 중지: 204, 목록·지표에서 빠지고 포트가 닫힌다. 두 번째도 204(멱등).
	for i := range 2 {
		if d := a.api(http.MethodDelete, "/internal/listeners/"+wantID, "", nil); d.status != http.StatusNoContent {
			t.Fatalf("중지 %d번째 %d: %s", i+1, d.status, d.body)
		}
	}
	if g := a.api(http.MethodGet, "/internal/listeners/"+wantID, "", nil); g.status != http.StatusNotFound ||
		g.problemType(t) != "urn:problem:common.not-found" {
		t.Errorf("중지 뒤 단건 %d", g.status)
	}
	a.Registry().Refresh()
	if bytes.Contains(a.Registry().Snapshot(), []byte(wantID)) {
		t.Error("중지한 리스너가 지표에 남았다")
	}
	if c, err := net.Dial("tcp", net.JoinHostPort("127.0.0.1", strconv.Itoa(port))); err == nil {
		c.Close()
		t.Error("중지한 포트에 아직 연결된다")
	}
	// 같은 요청을 다시 보내면 다시 열린다.
	if r := a.api(http.MethodPost, "/internal/listeners", specJSON("tcp", port, ""), nil); r.status != http.StatusCreated {
		t.Fatalf("다시 추가 %d: %s", r.status, r.body)
	}
	// 설정 파일 리스너도 닫을 수 있다.
	if d := a.api(http.MethodDelete, "/internal/listeners/ngfw-udp", "", nil); d.status != http.StatusNoContent {
		t.Errorf("설정 파일 리스너 중지 %d", d.status)
	}
	if got := a.listIDs(); strings.Join(got, ",") != "ddos-tcp,ips-http,"+wantID {
		t.Errorf("목록 %v", got)
	}

	// 중지 전에 받은 줄은 Journal에 남는다.
	recs := a.stopAndRead()
	if len(recs) != n {
		t.Errorf("Journal 레코드 %d, 기대 %d", len(recs), n)
	}
}

// 거절 경우 목록은 ingest-java(E2) ListenerApiTest와 같다. 두 구현이 같은 요청에 같은 코드를 내야
// server(H7)가 구현을 가리지 않고 그대로 전달할 수 있다.
const (
	wantBad      = "urn:problem:common.bad-request"
	wantRejected = "urn:problem:data.ingest.listener-rejected"
	wantInUse    = "urn:problem:data.ops.listener-port-in-use"
)

// ngfwSpec은 bind 127.0.0.1 본문이다(E2 테스트의 spec(...)와 같은 모양). device_type은 extra로 준다.
func ngfwSpec(protocol string, port int, extra string) string {
	s := fmt.Sprintf(`{"protocol": %q, "bind": "127.0.0.1", "port": %d`, protocol, port)
	if extra != "" {
		s += ", " + extra
	}
	return s + "}"
}

func (a *testApp) expectProblem(t *testing.T, body string, status int, typ string) {
	t.Helper()
	r := a.api(http.MethodPost, "/internal/listeners", body, map[string]string{"Content-Type": "application/json"})
	if r.status != status {
		t.Errorf("%s\n  → 상태 %d, 기대 %d: %s", body, r.status, status, r.body)
		return
	}
	if got := r.problemType(t); got != typ {
		t.Errorf("%s\n  → type %q, 기대 %q", body, got, typ)
	}
	if !bytes.Contains(r.body, []byte(`"detail"`)) {
		t.Errorf("%s\n  → detail(이유)이 없다", body)
	}
}

// TestListenerAPIRejects422: 모양은 맞지만 열 수 없다(E2 11종) + 리스너 수 상한(설정 파일 + API 합산)
// + 검사 순서(값 422 → 중복 409 → 상한 422).
func TestListenerAPIRejects422(t *testing.T) {
	a := startApp(t, map[string]string{"data.ingest.listeners.max": "4"}, "")
	port := freePort(t, "udp")
	for _, body := range []string{
		ngfwSpec("udp", 514, `"device_type": "NGFW"`), // 특권 포트
		ngfwSpec("udp", 1023, `"device_type": "NGFW"`),
		fmt.Sprintf(`{"protocol": "udp", "bind": "localhost", "port": %d, "device_type": "NGFW"}`, port), // 호스트 이름
		fmt.Sprintf(`{"protocol": "udp", "bind": "192.0.2.1", "port": %d, "device_type": "NGFW"}`, port), // 이 호스트에 없는 주소
		fmt.Sprintf(`{"protocol": "udp", "bind": "[::1]", "port": %d, "device_type": "NGFW"}`, port),     // 괄호 친 IPv6는 IP 리터럴이 아니다
		ngfwSpec("tls", port, `"device_type": "NGFW"`),                                                    // TLS 미구현
		ngfwSpec("udp", port, `"device_type": "NGFW", "tls_profile": "default"`),                          // 모르는 tls_profile
		ngfwSpec("udp", port, ""),                                                      // device_type 없음
		ngfwSpec("udp", port, `"device_type": "NO_SUCH_DEVICE"`),                       // 사전에 없는 장비 종류
		ngfwSpec("udp", port, `"device_type": "NGFW", "format_version": "9.9-nope"`),    // 맞는 파서 없음
		ngfwSpec("udp", port, `"device_type": "NGFW", "recv_buffer_bytes": 2147483647`), // 상한 1 GiB
	} {
		a.expectProblem(t, body, http.StatusUnprocessableEntity, wantRejected)
	}
	// 상한 4 = 설정 파일 3 + API 1.
	if r := a.api(http.MethodPost, "/internal/listeners", ngfwSpec("udp", port, `"device_type": "NGFW"`), nil); r.status != http.StatusCreated {
		t.Fatalf("넷째 %d: %s", r.status, r.body)
	}
	a.expectProblem(t, ngfwSpec("tcp", freePort(t, "tcp"), `"device_type": "DDOS"`), http.StatusUnprocessableEntity, wantRejected)
	// 중복(409)이 상한(422)보다 먼저다: 상한에 닿아 있어도 이미 있는 포트는 409다.
	a.expectProblem(t, ngfwSpec("udp", port, `"device_type": "NGFW"`), http.StatusConflict, wantInUse)
	// 값(422)이 중복(409)보다 먼저다.
	a.expectProblem(t, ngfwSpec("udp", port, `"device_type": "NO_SUCH_DEVICE"`), http.StatusUnprocessableEntity, wantRejected)
	if got := a.listIDs(); len(got) != 4 {
		t.Errorf("목록 %v", got)
	}
}

// TestListenerAPIRejects400: 본문이 ListenerSpec과 다르다(E2 22종 + Go 쪽 셋). 리스너를 열지 않는다.
func TestListenerAPIRejects400(t *testing.T) {
	a := startApp(t, nil, "")
	port := freePort(t, "udp")
	for _, body := range []string{
		"not json",
		"[]",
		fmt.Sprintf(`{"port": %d, "device_type": "NGFW"}`, port), // protocol 없음
		`{"protocol": "udp", "device_type": "NGFW"}`,             // port 없음
		fmt.Sprintf(`{"protocol": "sctp", "port": %d, "device_type": "NGFW"}`, port),
		ngfwSpec("udp", 0, `"device_type": "NGFW"`),
		ngfwSpec("udp", 65536, `"device_type": "NGFW"`),
		ngfwSpec("udp", port, `"device_type": "NGFW", "port2": 1`),          // 모르는 칸
		ngfwSpec("udp", port, `"device_type": "NGFW", "id": "mine"`),        // id는 ingest가 정한다
		ngfwSpec("udp", port, `"device_type": "NGFW", "process": "ingest"`), // server가 채우는 칸
		fmt.Sprintf(`{"protocol": "udp", "port": "%d", "device_type": "NGFW"}`, port),
		`{"protocol": "udp", "port": 5514.5, "device_type": "NGFW"}`,
		`{"protocol": "udp", "port": 1e999999999, "device_type": "NGFW"}`,
		ngfwSpec("udp", port, `"device_type": "NGFW", "name": "`+strings.Repeat("n", 65)+`"`),
		ngfwSpec("udp", port, `"device_type": "NGFW", "recv_buffer_bytes": -1`),
		ngfwSpec("udp", port, `"device_type": "NGFW", "enabled": "yes"`),
		ngfwSpec("udp", port, `"device_type": "NGFW", "enabled": false`), // 리스너 API는 열린 리스너만 만든다
		ngfwSpec("udp", port, `"device_type": null`),                    // 칸 없음(422)과 다르다
		ngfwSpec("udp", port, `"device_type": 7`),
		ngfwSpec("udp", port, `"device_type": "NGFW;rm"`), // pattern 밖
		ngfwSpec("udp", port, `"device_type": "`+strings.Repeat("X", 65)+`"`),
		ngfwSpec("udp", port, `"device_type": "NGFW", "format_version": "`+strings.Repeat("1", 33)+`"`),
		// Go 쪽에서 더 본다.
		"",
		ngfwSpec("udp", port, `"device_type": "NGFW"`) + `{}`, // JSON 값이 둘
		fmt.Sprintf(`{"protocol": "udp", "bind": "%s", "port": %d, "device_type": "NGFW"}`, strings.Repeat("1", 65), port),
	} {
		a.expectProblem(t, body, http.StatusBadRequest, wantBad)
	}
	r := a.api(http.MethodPost, "/internal/listeners", ngfwSpec("udp", port, `"device_type": "NGFW"`), map[string]string{"Content-Type": "text/plain"})
	if r.status != http.StatusBadRequest {
		t.Errorf("Content-Type text/plain %d", r.status)
	}
	// format_version null은 생략과 같다(파서가 하나면 그것). 응답에는 device_type을 늘 담는다.
	ok := a.api(http.MethodPost, "/internal/listeners", ngfwSpec("udp", port, `"device_type": "NGFW", "format_version": null`), nil)
	if ok.status != http.StatusCreated {
		t.Fatalf("format_version null %d: %s", ok.status, ok.body)
	}
	if l := ok.listener(t); l.DeviceType != "NGFW" || l.FormatVersion != nil {
		t.Errorf("응답 %+v", l)
	}
	if got := a.listIDs(); len(got) != 4 {
		t.Errorf("거절한 요청이 흔적을 남겼다: %v", got)
	}
}

// TestListenerAPIConflicts: 409 — 같은 protocol·port(bind가 달라도), OS가 쓰는 포트, 같은 TCP 포트의
// 다른 protocol, 설정 파일 리스너와 같은 id. 거절은 흔적을 남기지 않는다.
func TestListenerAPIConflicts(t *testing.T) {
	cfgPort := freePort(t, "udp")
	// 설정 파일 리스너가 다른 포트에서 id "udp-<cfgPort>"를 쓴다.
	a := startAppFull(t, fmt.Sprintf(`
		{"id": "ngfw-udp", "protocol": "udp", "bind": "127.0.0.1", "port": 0, "device_type": "NGFW"},
		{"id": "ddos-tcp", "protocol": "tcp", "bind": "127.0.0.1", "port": 0, "device_type": "DDOS"},
		{"id": "udp-%d", "protocol": "udp", "bind": "127.0.0.1", "port": 0, "device_type": "NGFW"}`, cfgPort), nil, "")
	dpxTCPPort := a.Addr("ddos-tcp").(*net.TCPAddr).Port
	port := freePort(t, "tcp")

	hdr := map[string]string{"X-Request-Id": "req-409"}
	if r := a.api(http.MethodPost, "/internal/listeners", specJSON("tcp", port, ""), hdr); r.status != http.StatusCreated {
		t.Fatalf("추가 %d: %s", r.status, r.body)
	}
	dup := a.api(http.MethodPost, "/internal/listeners", specJSON("tcp", port, ""), hdr)
	if dup.status != http.StatusConflict || dup.problemType(t) != wantInUse || !bytes.Contains(dup.body, []byte(`"request_id":"req-409"`)) {
		t.Errorf("중복 %d: %s", dup.status, dup.body)
	}
	// bind가 달라도 같은 protocol·port면 409다.
	a.expectProblem(t, fmt.Sprintf(`{"protocol": "tcp", "port": %d, "device_type": "DDOS"}`, port), http.StatusConflict, wantInUse)
	// 설정 파일 리스너와 같은 protocol·port.
	a.expectProblem(t, specJSON("tcp", dpxTCPPort, ""), http.StatusConflict, wantInUse)
	// tcp와 http는 같은 TCP 포트를 나눌 수 없다(OS가 거절).
	a.expectProblem(t, specJSON("http", dpxTCPPort, ""), http.StatusConflict, wantInUse)
	// id가 설정 파일 리스너의 id(udp-<cfgPort>)와 겹친다.
	a.expectProblem(t, ngfwSpec("udp", cfgPort, `"device_type": "NGFW"`), http.StatusConflict, wantInUse)
	// 이 프로세스 밖에서 잡은 포트: OS "주소 사용 중".
	held, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer held.Close()
	a.expectProblem(t, specJSON("tcp", held.Addr().(*net.TCPAddr).Port, ""), http.StatusConflict, wantInUse)

	// 같은 번호라도 protocol이 다르면 다른 소켓이다.
	if r := a.api(http.MethodPost, "/internal/listeners", ngfwSpec("udp", port, `"device_type": "NGFW"`), nil); r.status != http.StatusCreated {
		t.Errorf("TCP와 같은 번호의 UDP %d: %s", r.status, r.body)
	}
	if got := a.listIDs(); len(got) != 5 {
		t.Errorf("실패한 요청은 흔적을 남기지 않는다: %v", got)
	}
}

// TestListenerAPIRouting: 메서드, 패턴 밖 id, 비슷한 경로.
func TestListenerAPIRouting(t *testing.T) {
	a := startApp(t, nil, "")
	if r := a.api(http.MethodPut, "/internal/listeners", "{}", nil); r.status != 405 || r.header.Get("Allow") == "" {
		t.Errorf("PUT %d", r.status)
	}
	if r := a.api(http.MethodPost, "/internal/listeners/ddos-tcp", "", nil); r.status != 405 {
		t.Errorf("단건 POST %d", r.status)
	}
	if r := a.api(http.MethodGet, "/internal/listenersX", "", nil); r.status != 404 {
		t.Errorf("비슷한 경로 %d", r.status)
	}
	for _, id := range []string{"UPPER", "a%2Fb", "a.b", strings.Repeat("a", 65), "no-such"} {
		if r := a.api(http.MethodGet, "/internal/listeners/"+id, "", nil); r.status != 404 {
			t.Errorf("GET %s %d", id, r.status)
		}
		if r := a.api(http.MethodDelete, "/internal/listeners/"+id, "", nil); r.status != 204 {
			t.Errorf("DELETE %s %d", id, r.status)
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
		{http.MethodPost, "/internal/listeners"},
	} {
		req, err := http.NewRequest(c.method, base+c.path, strings.NewReader(ngfwSpec("udp", freePort(t, "udp"), `"device_type": "NGFW"`)))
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

// TestListenerAPIPayloadTooLarge: 64 KiB를 넘는 본문은 413이다. Content-Length가 있으면 읽기 전에,
// 없으면(chunked) 상한 + 1바이트에서 거절한다.
func TestListenerAPIPayloadTooLarge(t *testing.T) {
	a := startApp(t, nil, "")
	url := "http://" + a.MetricsAddr().String() + "/internal/listeners"
	big := `{"name": "` + strings.Repeat("x", 64<<10) + `"}`

	req, err := http.NewRequest(http.MethodPost, url, strings.NewReader(big))
	if err != nil {
		t.Fatal(err)
	}
	req.Header.Set("Content-Type", "application/json")
	if r := doAPI(t, req); r.status != 413 || r.problemType(t) != "urn:problem:common.payload-too-large" {
		t.Errorf("Content-Length 있음 %d: %s", r.status, r.body)
	}

	// chunked: 길이를 모른다. 끝없이 보내는 본문이어도 상한 + 1바이트에서 멈춘다.
	pr, pw := io.Pipe()
	go func() {
		chunk := bytes.Repeat([]byte("x"), 4096)
		for {
			if _, werr := pw.Write(chunk); werr != nil {
				return
			}
		}
	}()
	defer pw.Close()
	req, err = http.NewRequest(http.MethodPost, url, pr)
	if err != nil {
		t.Fatal(err)
	}
	if r := doAPI(t, req); r.status != 413 {
		t.Errorf("chunked %d: %s", r.status, r.body)
	}
}

// TestListenerAPILimitAndSerial: 리스너 수 상한(설정 파일 + API 합산)과, 같은 포트를 동시에 요청해도
// 하나만 열리는지(추가를 줄 세운다).
func TestListenerAPILimitAndSerial(t *testing.T) {
	a := startApp(t, map[string]string{"data.ingest.listeners.max": "5"}, "")
	port := freePort(t, "udp")
	const parallel = 8
	var wg sync.WaitGroup
	codes := make(chan int, parallel)
	for range parallel {
		wg.Go(func() {
			codes <- a.api(http.MethodPost, "/internal/listeners", specJSON("udp", port, ""), nil).status
		})
	}
	wg.Wait()
	close(codes)
	got := map[int]int{}
	for c := range codes {
		got[c]++
	}
	if got[201] != 1 || got[409] != parallel-1 {
		t.Errorf("동시 추가 결과 %v, 기대 201 하나와 나머지 409", got)
	}

	// 3(설정) + 1 = 4. 하나 더 열 수 있고 그다음은 상한.
	if r := a.api(http.MethodPost, "/internal/listeners", specJSON("tcp", freePort(t, "tcp"), ""), nil); r.status != 201 {
		t.Fatalf("다섯째 %d: %s", r.status, r.body)
	}
	r := a.api(http.MethodPost, "/internal/listeners", specJSON("tcp", freePort(t, "tcp"), ""), nil)
	if r.status != 422 || r.problemType(t) != "urn:problem:data.ingest.listener-rejected" {
		t.Errorf("상한 초과 %d: %s", r.status, r.body)
	}
	// 하나 닫으면 다시 열 수 있다.
	if d := a.api(http.MethodDelete, "/internal/listeners/ddos-tcp", "", nil); d.status != 204 {
		t.Fatal(d.status)
	}
	if r := a.api(http.MethodPost, "/internal/listeners", specJSON("tcp", freePort(t, "tcp"), ""), nil); r.status != 201 {
		t.Errorf("닫은 뒤 %d: %s", r.status, r.body)
	}
}

// TestListenerAPIOnlyOnLoopback: 관리 API는 지표 주소가 루프백일 때만 단다(인증 스킴이 없다).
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

// TestListenerAPIWhileStopping: 종료가 시작된 뒤의 추가는 503 common.service-unavailable이다(E2와 같다).
// 순서는 모양(400) → 종료 중(503) → 값(422)이다.
func TestListenerAPIWhileStopping(t *testing.T) {
	a := startApp(t, nil, "")
	if err := a.closeAllListeners(context.Background()); err != nil { // Stop의 첫 단계와 같다
		t.Fatal(err)
	}
	port := freePort(t, "udp")
	a.expectProblem(t, ngfwSpec("udp", port, `"device_type": "NGFW"`), http.StatusServiceUnavailable, "urn:problem:common.service-unavailable")
	a.expectProblem(t, ngfwSpec("udp", port, `"device_type": "NO_SUCH_DEVICE"`), http.StatusServiceUnavailable, "urn:problem:common.service-unavailable")
	a.expectProblem(t, ngfwSpec("udp", 0, `"device_type": "NGFW"`), http.StatusBadRequest, wantBad)
	if got := a.listIDs(); len(got) != 0 {
		t.Errorf("종료 중 목록 %v", got)
	}
}
