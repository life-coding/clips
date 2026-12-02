// 리스너 관리 API(/internal/listeners) 루프백 테스트 (작업 D2, ops-metrics.yaml S4).
package app

import (
	"bytes"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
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
	s := fmt.Sprintf(`{"protocol": %q, "bind": "127.0.0.1", "port": %d, "device_type": "DPX"`, protocol, port)
	if extra != "" {
		s += ", " + extra
	}
	return s + "}"
}

// TestListenerAPILifecycle: 목록 → 추가(실제로 열린다, 받은 줄이 Journal로) → 단건 → 지표 → 중지(멱등) →
// 같은 요청을 다시 보내면 다시 열린다(실패·중지가 흔적을 남기지 않는다).
func TestListenerAPILifecycle(t *testing.T) {
	a := startApp(t, nil, "")
	if got := a.listIDs(); strings.Join(got, ",") != "xtg-udp,dpx-tcp,aips-http" {
		t.Fatalf("설정 파일 리스너 목록 %v", got)
	}
	cfgL := a.api(http.MethodGet, "/internal/listeners/dpx-tcp", "", nil).listener(t)
	if cfgL.DeviceType != "DPX" || cfgL.Status != "listening" || cfgL.Port == 0 || cfgL.Name != "dpx-tcp" {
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
		l.DeviceType != "DPX" || l.Name != "dpx 추가" || !l.Enabled || l.Since == "" || l.Counters.ID != wantID {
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
	if d := a.api(http.MethodDelete, "/internal/listeners/xtg-udp", "", nil); d.status != http.StatusNoContent {
		t.Errorf("설정 파일 리스너 중지 %d", d.status)
	}
	if got := a.listIDs(); strings.Join(got, ",") != "dpx-tcp,aips-http,"+wantID {
		t.Errorf("목록 %v", got)
	}

	// 중지 전에 받은 줄은 Journal에 남는다.
	recs := a.stopAndRead()
	if len(recs) != n {
		t.Errorf("Journal 레코드 %d, 기대 %d", len(recs), n)
	}
}

// TestListenerAPIRejects: 400·409·413·422의 경우별 응답, 그리고 거절이 흔적을 남기지 않는다.
func TestListenerAPIRejects(t *testing.T) {
	a := startApp(t, nil, "")
	dpxTCPPort := a.Addr("dpx-tcp").(*net.TCPAddr).Port
	xtgUDPPort := a.Addr("xtg-udp").(*net.UDPAddr).Port
	port := freePort(t, "tcp")

	// 이 프로세스 밖에서 잡은 포트(OS "주소 사용 중").
	held, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer held.Close()
	heldPort := held.Addr().(*net.TCPAddr).Port

	const (
		bad      = "urn:problem:common.bad-request"
		rejected = "urn:problem:data.ingest.listener-rejected"
		inUse    = "urn:problem:data.ops.listener-port-in-use"
	)
	cases := []struct {
		name   string
		body   string
		status int
		typ    string
	}{
		{"JSON 아님", `{"protocol":`, 400, bad},
		{"빈 본문", ``, 400, bad},
		{"모르는 칸", specJSON("tcp", port, `"devicetype": "DPX"`), 400, bad},
		{"응답 전용 칸(id)", specJSON("tcp", port, `"id": "x"`), 400, bad},
		{"protocol 없음", `{"port": 5000, "device_type": "DPX"}`, 400, bad},
		{"모르는 protocol", specJSON("sctp", port, ""), 400, bad},
		{"port 없음", `{"protocol": "tcp", "device_type": "DPX"}`, 400, bad},
		{"port 0", specJSON("tcp", 0, ""), 400, bad},
		{"port 범위 밖", specJSON("tcp", 70000, ""), 400, bad},
		{"port 문자열", `{"protocol": "tcp", "port": "5000", "device_type": "DPX"}`, 400, bad},
		{"port 소수", `{"protocol": "tcp", "port": 5000.5, "device_type": "DPX"}`, 400, bad},
		{"JSON 둘", specJSON("tcp", port, "") + `{}`, 400, bad},
		{"device_type 패턴", `{"protocol": "tcp", "port": 5000, "device_type": "../DPX"}`, 400, bad},
		{"긴 name", specJSON("tcp", port, `"name": "`+strings.Repeat("n", 65)+`"`), 400, bad},
		{"음수 recv_buffer_bytes", specJSON("udp", port, `"recv_buffer_bytes": -1`), 400, bad},

		{"tls", specJSON("tls", port, ""), 422, rejected},
		{"tls_profile", specJSON("tcp", port, `"tls_profile": "default"`), 422, rejected},
		{"enabled false", specJSON("tcp", port, `"enabled": false`), 422, rejected},
		{"특권 포트", specJSON("tcp", 514, ""), 422, rejected},
		{"호스트 이름 bind", `{"protocol": "tcp", "bind": "localhost", "port": 5000, "device_type": "DPX"}`, 422, rejected},
		{"없는 바인드 주소", `{"protocol": "tcp", "bind": "192.0.2.123", "port": ` + strconv.Itoa(port) + `, "device_type": "DPX"}`, 422, rejected},
		{"device_type 없음", `{"protocol": "tcp", "bind": "127.0.0.1", "port": 5000}`, 422, rejected},
		{"모르는 device_type", `{"protocol": "tcp", "bind": "127.0.0.1", "port": 5000, "device_type": "NOPE"}`, 422, rejected},
		{"맞는 파서 없음", specJSON("tcp", port, `"format_version": "99"`), 422, rejected},
		{"recv_buffer_bytes 상한", specJSON("udp", port, `"recv_buffer_bytes": 2147483648`), 422, rejected},

		{"같은 protocol·port(이 프로세스)", specJSON("tcp", dpxTCPPort, ""), 409, inUse},
		{"OS가 사용 중", specJSON("tcp", heldPort, ""), 409, inUse},
		{"다른 protocol의 같은 TCP 포트", specJSON("http", dpxTCPPort, ""), 409, inUse},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			r := a.api(http.MethodPost, "/internal/listeners", c.body, map[string]string{"Content-Type": "application/json"})
			if r.status != c.status {
				t.Fatalf("상태 %d, 기대 %d: %s", r.status, c.status, r.body)
			}
			if typ := r.problemType(t); typ != c.typ {
				t.Errorf("type %q, 기대 %q", typ, c.typ)
			}
		})
	}

	// 같은 포트 번호라도 protocol이 다르면(UDP 대 TCP) 다른 소켓이다.
	if r := a.api(http.MethodPost, "/internal/listeners", specJSON("tcp", xtgUDPPort, ""), nil); r.status != http.StatusCreated {
		t.Errorf("UDP와 같은 번호의 TCP %d: %s", r.status, r.body)
	}

	t.Run("Content-Type", func(t *testing.T) {
		r := a.api(http.MethodPost, "/internal/listeners", specJSON("tcp", port, ""), map[string]string{"Content-Type": "text/plain"})
		if r.status != 400 {
			t.Errorf("상태 %d", r.status)
		}
	})
	t.Run("메서드", func(t *testing.T) {
		if r := a.api(http.MethodPut, "/internal/listeners", "", nil); r.status != 405 || r.header.Get("Allow") == "" {
			t.Errorf("PUT %d", r.status)
		}
		if r := a.api(http.MethodPost, "/internal/listeners/dpx-tcp", "", nil); r.status != 405 {
			t.Errorf("단건 POST %d", r.status)
		}
	})
	t.Run("패턴 밖 id", func(t *testing.T) {
		for _, id := range []string{"DPX", "a%2Fb", "a.b", strings.Repeat("a", 65)} {
			if r := a.api(http.MethodGet, "/internal/listeners/"+id, "", nil); r.status != 404 {
				t.Errorf("GET %s %d", id, r.status)
			}
			if r := a.api(http.MethodDelete, "/internal/listeners/"+id, "", nil); r.status != 204 {
				t.Errorf("DELETE %s %d", id, r.status)
			}
		}
	})

	// 거절한 요청은 흔적을 남기지 않는다(UDP와 같은 번호의 TCP 하나만 늘었다).
	if got := a.listIDs(); len(got) != 4 {
		t.Errorf("목록 %v", got)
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
			if _, err := pw.Write(chunk); err != nil {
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
	if d := a.api(http.MethodDelete, "/internal/listeners/dpx-tcp", "", nil); d.status != 204 {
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
