// 프로세스 안 왕복 테스트: 루프백 소켓 → 수신기 → 파이프라인 → Journal → reader.
// 외부 서비스를 쓰지 않는다. loggen을 쓰는 왕복은 roundtrip_test.go(integration 태그)다.
package app

import (
	"bytes"
	"compress/gzip"
	"context"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	journal "github.com/life-coding/clips/journal/go"
	journalv1alpha1 "github.com/life-coding/clips/journal/go/gen/journalv1alpha1"
	"github.com/life-coding/clips/services/ingest/go/internal/config"
	"github.com/life-coding/clips/services/ingest/go/internal/parse"
	"google.golang.org/protobuf/proto"
)

func repoRoot(t testing.TB) string {
	t.Helper()
	dir, err := os.Getwd()
	if err != nil {
		t.Fatal(err)
	}
	for {
		if _, err := os.Stat(filepath.Join(dir, "go.work")); err == nil {
			return dir
		}
		parent := filepath.Dir(dir)
		if parent == dir {
			t.Fatal("저장소 루트를 찾지 못했다")
		}
		dir = parent
	}
}

func goldenLine(t testing.TB, module string) []byte {
	t.Helper()
	b, err := os.ReadFile(filepath.Join(repoRoot(t), "schema", "golden", module, "input.txt"))
	if err != nil {
		t.Fatal(err)
	}
	return bytes.TrimRight(b, "\r\n")
}

type testApp struct {
	*App
	t       *testing.T
	stopped bool
}

// testToken은 시험 IPS 장비의 HTTP 수집 토큰이다. 명백한 가짜 값(같은 글자 43개 = base64url 43자 모양)이다.
// 비밀정보 스캔(.gitleaks.toml)이 토큰 이름에 붙은 문자열 상수를 잡으므로 상수 대신 만들어 쓴다.
var testToken = strings.Repeat("t", 43)

func tokenHash(tok string) string {
	sum := sha256.Sum256([]byte(tok))
	return hex.EncodeToString(sum[:])
}

// defaultDevices는 시험 씨앗 장비다. 송신은 모두 127.0.0.1에서 온다 — NGFW 골든 줄은 syslog 호스트 이름(xtg-test)으로,
// DDOS 골든 줄(봉투 없음)은 출발지 IP로, IPS는 HTTP 토큰으로 가른다(ingest-config.md §4.2).
func defaultDevices() string {
	return fmt.Sprintf(`[
		{"id": 1, "name": "ngfw", "device_type": "NGFW", "ident_mode": "hostname_first", "hostnames": ["xtg-test"],
		 "allowed_sources": ["127.0.0.1"], "source_ips": []},
		{"id": 2, "name": "ddos", "device_type": "DDOS", "source_ips": ["127.0.0.1"]},
		{"id": 3, "name": "ips", "device_type": "IPS", "source_ips": [], "token_sha256": [%q]}]`, tokenHash(testToken))
}

// startApp은 리스너 셋(ngfw-udp, ddos-tcp, ips-http)을 포트 0으로 띄운다.
// extra는 settings에 덧붙일 키, devices는 씨앗 장비 JSON 배열이다(비면 defaultDevices).
func startApp(t *testing.T, extra map[string]string, devices string) *testApp {
	t.Helper()
	return startAppFull(t, `
		{"id": "ngfw-udp", "protocol": "udp", "bind": "127.0.0.1", "port": 0},
		{"id": "ddos-tcp", "protocol": "tcp", "bind": "127.0.0.1", "port": 0},
		{"id": "ips-http", "protocol": "http", "bind": "127.0.0.1", "port": 0}`, extra, devices)
}

func startAppFull(t *testing.T, listeners string, extra map[string]string, devices string) *testApp {
	t.Helper()
	settings := map[string]string{
		"data.journal.root":             t.TempDir(),
		"data.journal.mode":             "durable",
		"data.journal.segment_bytes":    "2MiB",
		"data.journal.block_bytes":      "64KiB",
		"data.journal.max_record_bytes": "600KiB",
		"data.journal.commit_interval":  "20ms",
		"data.ingest.metrics_addr":      "127.0.0.1:0",
		"data.ingest.parse_workers":     "2",
	}
	for k, v := range extra {
		settings[k] = v
	}
	sj, _ := json.Marshal(settings)
	if devices == "" {
		devices = defaultDevices()
	}
	cfgJSON := fmt.Sprintf(`{"settings": %s, "devices": %s, "listeners": [%s]}`, sj, devices, listeners)
	cfg, err := config.Parse([]byte(cfgJSON))
	if err != nil {
		t.Fatal(err)
	}
	a, err := Start(cfg, slog.New(slog.NewTextHandler(io.Discard, nil)))
	if err != nil {
		t.Fatal(err)
	}
	ta := &testApp{App: a, t: t}
	t.Cleanup(func() {
		if !ta.stopped {
			_ = ta.Stop(context.Background())
		}
	})
	return ta
}

// stopAndRead는 정상 종료한 뒤 Journal의 레코드를 처음부터 모두 읽는다.
func (a *testApp) stopAndRead() []*journalv1alpha1.JournalRecord {
	a.t.Helper()
	a.stopped = true
	if err := a.Stop(context.Background()); err != nil {
		a.t.Fatalf("Stop: %v", err)
	}
	return a.readAll()
}

// readAll은 Journal의 레코드를 처음부터 모두 읽는다.
func (a *testApp) readAll() []*journalv1alpha1.JournalRecord {
	a.t.Helper()
	r, err := journal.OpenReader(a.JournalConfig(), journal.ReaderConfig{Consumer: "test", Start: journal.StartEarliest})
	if err != nil {
		a.t.Fatal(err)
	}
	defer r.Close()
	var out []*journalv1alpha1.JournalRecord
	for {
		ctx, cancel := context.WithTimeout(context.Background(), 300*time.Millisecond)
		ok, _ := r.Next(ctx)
		cancel()
		if !ok {
			return out
		}
		var rec journalv1alpha1.JournalRecord
		if err := proto.Unmarshal(r.RecordBytes(), &rec); err != nil {
			a.t.Fatal(err)
		}
		out = append(out, &rec)
	}
}

func (a *testApp) addr(id string) string { return a.Addr(id).String() }

// httpResult는 응답에서 테스트가 보는 것이다. 본문은 이미 읽고 닫았다.
type httpResult struct {
	StatusCode int
	Header     http.Header
}

func postNDJSON(t *testing.T, url string, body []byte, header map[string]string) (httpResult, []byte) {
	t.Helper()
	req, err := http.NewRequest(http.MethodPost, url, bytes.NewReader(body))
	if err != nil {
		t.Fatal(err)
	}
	req.Header.Set("Content-Type", "application/x-ndjson")
	req.Header.Set("Authorization", "Bearer "+testToken)
	for k, v := range header {
		if v == "" {
			req.Header.Del(k)
			continue
		}
		req.Header.Set(k, v)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(resp.Body)
	return httpResult{StatusCode: resp.StatusCode, Header: resp.Header}, b
}

func ndjsonLine(raw []byte) []byte {
	b, _ := json.Marshal(map[string]string{"raw": string(raw)})
	return append(b, '\n')
}

func countBy(recs []*journalv1alpha1.JournalRecord) map[uint32]int {
	m := map[uint32]int{}
	for _, r := range recs {
		m[r.GetModuleId()]++
	}
	return m
}

// waitFor는 cond가 참이 될 때까지(최대 5초) 기다린다. UDP는 받았는지 응답이 없다.
func waitFor(t *testing.T, what string, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(5 * time.Second)
	for !cond() {
		if time.Now().After(deadline) {
			t.Fatalf("%s: 시간 초과", what)
		}
		time.Sleep(10 * time.Millisecond)
	}
}

func TestAllProtocolsToJournal(t *testing.T) {
	a := startApp(t, nil, "")
	const n = 50

	udp, err := net.Dial("udp", a.addr("ngfw-udp"))
	if err != nil {
		t.Fatal(err)
	}
	xtg := goldenLine(t, "traffic_allow")
	for i := 0; i < n; i++ {
		if _, werr := udp.Write(append(append([]byte{}, xtg...), '\n')); werr != nil {
			t.Fatal(werr)
		}
	}
	_ = udp.Close()

	tcp, err := net.Dial("tcp", a.addr("ddos-tcp"))
	if err != nil {
		t.Fatal(err)
	}
	dpx := goldenLine(t, "dpxIps")
	var stream bytes.Buffer
	for i := 0; i < n; i++ {
		if i%2 == 0 { // octet-counting과 줄바꿈 프레이밍을 한 연결에 섞는다
			fmt.Fprintf(&stream, "%d %s", len(dpx), dpx)
		} else {
			stream.Write(dpx)
			stream.WriteByte('\n')
		}
	}
	if _, err := tcp.Write(stream.Bytes()); err != nil {
		t.Fatal(err)
	}
	_ = tcp.Close()

	aips := goldenLine(t, "Aips_Event")
	var body bytes.Buffer
	for i := 0; i < n; i++ {
		body.Write(ndjsonLine(aips))
	}
	resp, rb := postNDJSON(t, "http://"+a.addr("ips-http")+"/api/v1/ingest/raw", body.Bytes(), nil)
	if resp.StatusCode != 200 || !strings.Contains(string(rb), `"accepted":50`) {
		t.Fatalf("HTTP %d %s", resp.StatusCode, rb)
	}

	reg := a.Registry()
	waitFor(t, "UDP·TCP 수신", func() bool {
		return reg.Append.Events.Load() >= 3*n
	})
	recs := a.stopAndRead()
	got := countBy(recs)
	if got[2101] != n || got[3020] != n || got[1000004] != n || len(recs) != 3*n {
		t.Fatalf("모듈별 건수 %v (전체 %d), 기대 각 %d", got, len(recs), n)
	}
	wantDevice := map[uint32]uint64{2101: 1, 3020: 2, 1000004: 3}
	for _, r := range recs {
		if r.GetFlags()&parse.FlagDeviceUnknown != 0 || r.GetDeviceId() != wantDevice[r.GetModuleId()] {
			t.Fatalf("모듈 %d 레코드의 장비 %d(flags %#x), 기대 %d — 같은 IP 뒤 장비를 가르지 못했다",
				r.GetModuleId(), r.GetDeviceId(), r.GetFlags(), wantDevice[r.GetModuleId()])
		}
		if r.GetRecvTimeUs() == 0 || r.GetSchemaVersion() == 0 {
			t.Fatal("recv_time·schema_version이 비었다")
		}
	}
}

func TestRegisteredDeviceAndForgedBodyFields(t *testing.T) {
	a := startApp(t, nil, fmt.Sprintf(`[{"id": 77, "device_type": "IPS", "site_id": 5, "tenant_id": 0, "source_ips": [],
		"token_sha256": [%q]}]`, tokenHash(testToken)))
	// 본문의 tenant_id·device_id는 위조할 수 있으므로 읽지 않는다 (ingest.yaml).
	line := fmt.Sprintf(`{"raw":%q,"tenant_id":9,"device_id":1234}`, goldenLine(t, "Aips_Event"))
	resp, rb := postNDJSON(t, "http://"+a.addr("ips-http")+"/api/v1/ingest/raw", []byte(line+"\n"), nil)
	if resp.StatusCode != 200 {
		t.Fatalf("%d %s", resp.StatusCode, rb)
	}
	// 200은 Commit까지 끝났다는 뜻이다. writer가 열려 있는 지금 reader가 바로 읽을 수 있어야 한다.
	if n := len(a.readAll()); n != 1 {
		t.Fatalf("200 뒤 바로 읽은 레코드 %d건, 기대 1 — Commit하지 않고 답했다", n)
	}
	recs := a.stopAndRead()
	if len(recs) != 1 {
		t.Fatalf("레코드 %d건", len(recs))
	}
	r := recs[0]
	if r.GetDeviceId() != 77 || r.GetSiteId() != 5 || r.GetTenantId() != 0 || r.GetFlags()&parse.FlagDeviceUnknown != 0 {
		t.Fatalf("등록 장비 값이 아니다: device=%d site=%d tenant=%d flags=%#x", r.GetDeviceId(), r.GetSiteId(), r.GetTenantId(), r.GetFlags())
	}
}

// TestHTTPTokenRequired는 HTTP 수집이 장비 토큰 없이는 줄을 하나도 받지 않는지 본다(IC-R17·D7, ingest.yaml "장비 식별과
// 테넌트"). 없음·모양 틀림·맞는 장비 없음이 같은 401 본문이다.
func TestHTTPTokenRequired(t *testing.T) {
	a := startApp(t, nil, "")
	url := "http://" + a.addr("ips-http") + "/api/v1/ingest/raw"
	body := ndjsonLine(goldenLine(t, "Aips_Event"))
	cases := map[string]string{
		"없음":      "",
		"Basic":   "Basic dXNlcjpwYXNz",
		"짧은 토큰":   "Bearer abc",
		"모양 밖 글자": "Bearer " + strings.Repeat("!", 43),
		"모르는 토큰":  "Bearer " + strings.Repeat("A", 43),
	}
	var first string
	for name, h := range cases {
		resp, rb := postNDJSON(t, url, body, map[string]string{"Authorization": h})
		if resp.StatusCode != http.StatusUnauthorized || resp.Header.Get("WWW-Authenticate") != "Bearer" {
			t.Fatalf("%s: %d %s", name, resp.StatusCode, rb)
		}
		var p struct{ Type, Title, Detail string }
		_ = json.Unmarshal(rb, &p)
		got := p.Type + "|" + p.Title + "|" + p.Detail
		if first == "" {
			first = got
		} else if got != first {
			t.Fatalf("%s: 401 본문이 다르다(토큰이 있었는지 알려 준다): %s / %s", name, got, first)
		}
	}
	resp, rb := postNDJSON(t, url, body, map[string]string{"Authorization": "bearer " + testToken})
	if resp.StatusCode != 200 {
		t.Fatalf("스킴 대소문자: %d %s", resp.StatusCode, rb)
	}
	if recs := a.stopAndRead(); len(recs) != 1 || recs[0].GetDeviceId() != 3 {
		t.Fatalf("401 요청의 줄이 들어갔거나 토큰의 장비가 아니다: %d건", len(recs))
	}
}

func TestHTTPContract(t *testing.T) {
	a := startApp(t, map[string]string{"data.ingest.http.max_lines": "8", "data.ingest.http.max_line_bytes": "4096"}, "")
	url := "http://" + a.addr("ips-http") + "/api/v1/ingest/raw"
	raw := goldenLine(t, "Aips_Event")

	t.Run("415 형식", func(t *testing.T) {
		resp, _ := postNDJSON(t, url, ndjsonLine(raw), map[string]string{"Content-Type": "application/json"})
		if resp.StatusCode != http.StatusUnsupportedMediaType {
			t.Fatal(resp.StatusCode)
		}
		resp, _ = postNDJSON(t, url, ndjsonLine(raw), map[string]string{"Content-Encoding": "br"})
		if resp.StatusCode != http.StatusUnsupportedMediaType {
			t.Fatal(resp.StatusCode)
		}
	})
	t.Run("413 줄 수", func(t *testing.T) {
		resp, rb := postNDJSON(t, url, bytes.Repeat(ndjsonLine(raw), 9), nil)
		if resp.StatusCode != http.StatusRequestEntityTooLarge || !strings.Contains(string(rb), "payload-too-large") {
			t.Fatalf("%d %s", resp.StatusCode, rb)
		}
	})
	t.Run("400 깨진 gzip", func(t *testing.T) {
		resp, _ := postNDJSON(t, url, []byte("not gzip"), map[string]string{"Content-Encoding": "gzip"})
		if resp.StatusCode != http.StatusBadRequest {
			t.Fatal(resp.StatusCode)
		}
	})
	t.Run("줄 단위 거절과 gzip", func(t *testing.T) {
		body := strings.Join([]string{
			string(bytes.TrimSpace(ndjsonLine(raw))), // 1 받음
			"",                                       // 2 빈 줄: 세지 않는다
			`{"raw": 1}`,                             // 3 raw_not_string
			`[1,2]`,                                  // 4 not_an_object
			`{"raw": "x"`,                            // 5 invalid_json
			`{"other": "x", "nested": {"raw": "y"}}`, // 6 raw_missing (중첩 raw는 최상위가 아니다)
			`{"raw": ""}`,                            // 7 raw_empty
			`{"raw": "LEEF:2.0|Clips|AIPS|1.0|event||sid=1"}`, // 8 이스케이프된 키도 raw
		}, "\n")
		var gz bytes.Buffer
		zw := gzip.NewWriter(&gz)
		_, _ = zw.Write([]byte(body))
		_ = zw.Close()
		resp, rb := postNDJSON(t, url, gz.Bytes(), map[string]string{"Content-Encoding": "gzip"})
		if resp.StatusCode != 200 {
			t.Fatalf("%d %s", resp.StatusCode, rb)
		}
		var res struct {
			Accepted, Rejected int
			Rejections         []struct {
				Reason string
				Count  int
				Lines  []int
			}
		}
		if err := json.Unmarshal(rb, &res); err != nil {
			t.Fatal(err)
		}
		want := map[string]int{"raw_not_string": 3, "not_an_object": 4, "invalid_json": 5, "raw_missing": 6, "raw_empty": 7}
		if res.Accepted != 2 || res.Rejected != len(want) {
			t.Fatalf("받음 %d 거절 %d: %s", res.Accepted, res.Rejected, rb)
		}
		for _, r := range res.Rejections {
			if len(r.Lines) != 1 || want[r.Reason] != r.Lines[0] {
				t.Errorf("사유 %s 줄 %v", r.Reason, r.Lines)
			}
		}
		if resp.Header.Get("X-Request-Id") == "" {
			t.Error("X-Request-Id가 없다")
		}
	})
	t.Run("줄 길이 초과는 그 줄만", func(t *testing.T) {
		long := ndjsonLine(bytes.Repeat([]byte("a"), 5000))
		resp, rb := postNDJSON(t, url, append(long, ndjsonLine(raw)...), nil)
		if resp.StatusCode != 200 || !strings.Contains(string(rb), `"accepted":1`) || !strings.Contains(string(rb), "line_too_long") {
			t.Fatalf("%d %s", resp.StatusCode, rb)
		}
	})
}

func TestTCPFramingAdversarial(t *testing.T) {
	a := startApp(t, map[string]string{"data.ingest.syslog.max_message_bytes": "2048"}, "")
	dpx := goldenLine(t, "dpxIps")
	send := func(payload []byte) {
		c, err := net.Dial("tcp", a.addr("ddos-tcp"))
		if err != nil {
			t.Fatal(err)
		}
		if _, err := c.Write(payload); err != nil {
			t.Fatal(err)
		}
		_ = c.Close()
	}
	var s bytes.Buffer
	// 상한을 넘는 octet 프레임은 길이만큼 건너뛰고 다음 프레임을 읽는다.
	fmt.Fprintf(&s, "%d %s", 3000, bytes.Repeat([]byte("x"), 3000))
	fmt.Fprintf(&s, "%d %s", len(dpx), dpx)
	// 상한을 넘는 줄은 다음 LF까지 버린다.
	s.Write(bytes.Repeat([]byte("y"), 3000))
	s.WriteByte('\n')
	s.Write(dpx)
	s.WriteByte('\n')
	// 잘린 octet 프레임: 길이만큼 오기 전에 연결이 끊긴다.
	fmt.Fprintf(&s, "%d %s", len(dpx), dpx[:10])
	send(s.Bytes())
	// 길이 칸이 깨진 프레임: 이 연결은 끊지만 그 전 메시지는 들어간다.
	send(append(append(append([]byte{}, dpx...), '\n'), "12x4 abc"...))

	reg := a.Registry()
	waitFor(t, "TCP", func() bool { return reg.Append.Events.Load() >= 3 })
	l := reg.Listeners()[1]
	waitFor(t, "잘림 집계", func() bool { return l.Truncated.Load() >= 1 })
	if l.Oversize.Load() != 2 {
		t.Errorf("상한 초과 %d, 기대 2", l.Oversize.Load())
	}
	recs := a.stopAndRead()
	if len(recs) != 3 {
		t.Fatalf("레코드 %d, 기대 3", len(recs))
	}
}

func TestTCPConnectionLimit(t *testing.T) {
	a := startApp(t, map[string]string{"data.ingest.tcp.max_connections": "1"}, "")
	c1, err := net.Dial("tcp", a.addr("ddos-tcp"))
	if err != nil {
		t.Fatal(err)
	}
	defer c1.Close()
	waitFor(t, "첫 연결", func() bool { return a.Registry().Listeners()[1].Connections.Load() == 1 })
	c2, err := net.Dial("tcp", a.addr("ddos-tcp"))
	if err != nil {
		t.Fatal(err)
	}
	defer c2.Close()
	_ = c2.SetReadDeadline(time.Now().Add(2 * time.Second))
	if _, err := c2.Read(make([]byte, 1)); err == nil {
		t.Fatal("상한을 넘는 연결은 닫혀야 한다")
	}
	if a.Registry().Listeners()[1].ConnRejected.Load() != 1 {
		t.Error("거절한 연결을 세지 않았다")
	}
}

// TestJournalFullBackpressure: Journal이 가득 차면(ErrNoSpace) HTTP는 조용히 버리지 않고
// unprocessed_from_line 또는 503 + Retry-After로 알린다. 200으로 받았다고 답한 줄은 Commit까지 끝나
// 지속되어 있어야 한다(lead 결정 2026-12-02: 200 = Journal에 기록·동기화됨).
func TestJournalFullBackpressure(t *testing.T) {
	a := startApp(t, map[string]string{"data.journal.primary_max_bytes": "2MiB"}, "")
	url := "http://" + a.addr("ips-http") + "/api/v1/ingest/raw"
	// 압축이 되지 않게 줄마다 난수 바이트를 붙인다(LZ4가 반복 바이트를 거의 없애 버린다).
	// 한도(2MiB)가 세그먼트 사전 할당 크기와 같아 첫 블록을 내보낼 때부터 ErrNoSpace다.
	// journal은 sealed 세그먼트를 강제 삭제해서라도 공간을 만들기 때문에(streams.md §3.2)
	// ErrNoSpace는 지울 것이 없을 때만 난다 — 이 설정이 그 상황을 결정적으로 만든다.
	var sawPartial, saw503 bool
	accepted := 0
	pad := make([]byte, 1500)
	for req := 0; req < 5 && !saw503; req++ {
		var body bytes.Buffer
		for i := 0; i < 200; i++ {
			if _, err := rand.Read(pad); err != nil {
				t.Fatal(err)
			}
			raw := append(goldenLine(t, "Aips_Event"), fmt.Sprintf("\tpad=%x", pad)...)
			body.Write(ndjsonLine(raw))
		}
		resp, rb := postNDJSON(t, url, body.Bytes(), nil)
		switch resp.StatusCode {
		case 200:
			var res struct {
				Accepted            int
				UnprocessedFromLine *int `json:"unprocessed_from_line"`
			}
			_ = json.Unmarshal(rb, &res)
			accepted += res.Accepted
			if res.UnprocessedFromLine != nil {
				sawPartial = true
				if resp.Header.Get("Retry-After") == "" || *res.UnprocessedFromLine != res.Accepted+1 {
					t.Fatalf("부분 처리 응답이 계약과 다르다: %s", rb)
				}
			}
		case 503:
			saw503 = true
			if resp.Header.Get("Retry-After") == "" {
				t.Fatal("503에 Retry-After가 없다")
			}
		default:
			t.Fatalf("%d %s", resp.StatusCode, rb)
		}
	}
	if !sawPartial && !saw503 {
		t.Fatal("Journal을 채웠는데 역압 응답이 없었다")
	}
	// 가득 찬 채로 닫으면 내보내지 못한 블록 때문에 Close가 ErrNoSpace를 돌려줄 수 있다. 그 블록의
	// 줄은 200으로 답하지 않았다(Commit 실패 → 503). 종료는 그 오류를 숨기지 않는다.
	a.stopped = true
	if err := a.Stop(context.Background()); err != nil && !errors.Is(err, journal.ErrNoSpace) {
		t.Fatalf("종료 오류: %v", err)
	}
	recs := a.readAll()
	if len(recs) != accepted {
		t.Fatalf("Journal %d건, 받았다고(200) 답한 줄 %d건 — 같아야 한다", len(recs), accepted)
	}
}

func TestMetricsEndpoint(t *testing.T) {
	a := startApp(t, nil, "")
	postNDJSON(t, "http://"+a.addr("ips-http")+"/api/v1/ingest/raw", ndjsonLine(goldenLine(t, "Aips_Event")), nil)
	waitFor(t, "append", func() bool { return a.Registry().Append.Events.Load() == 1 })
	a.Registry().Refresh()
	resp, err := http.Get("http://" + a.MetricsAddr().String() + "/internal/metrics")
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	var m struct {
		Process string
		Ingest  struct {
			Listeners []struct {
				ID                  string
				ReceivedEventsTotal *uint64 `json:"received_events_total"`
				UDPDroppedTotal     *uint64 `json:"udp_dropped_total"`
			}
			QuarantinedEventsTotal *uint64 `json:"quarantined_events_total"`
		}
		Stages []struct {
			Stage       string
			EventsTotal *uint64 `json:"events_total"`
		}
		Journal struct {
			Streams []struct {
				Stream                             string
				HeadNextOffset                     *uint64           `json:"head_next_offset"`
				SegmentsDeletedBytesTotal          *uint64           `json:"segments_deleted_bytes_total"`
				SegmentsForceDeletedBytesTotal     *uint64           `json:"segments_force_deleted_bytes_total"`
				RecordsForceDeletedUnconsumedTotal *uint64           `json:"records_force_deleted_unconsumed_total"`
				HoldBytes                          *uint64           `json:"hold_bytes"`
				HoldLimitBytes                     *uint64           `json:"hold_limit_bytes"`
				HoldReleased                       []json.RawMessage `json:"hold_released"`
			}
		}
	}
	if err := json.NewDecoder(resp.Body).Decode(&m); err != nil {
		t.Fatal(err)
	}
	if m.Process != "ingest" || len(m.Ingest.Listeners) != 3 || len(m.Stages) != 3 {
		t.Fatalf("모양이 다르다: %+v", m)
	}
	for _, l := range m.Ingest.Listeners {
		if l.ID == "ips-http" && (l.ReceivedEventsTotal == nil || *l.ReceivedEventsTotal != 1) {
			t.Errorf("HTTP 리스너 수신 %v", l.ReceivedEventsTotal)
		}
		if l.ID != "ngfw-udp" && l.UDPDroppedTotal != nil {
			t.Error("UDP가 아닌 리스너의 udp_dropped_total은 null이어야 한다")
		}
	}
	if *m.Ingest.QuarantinedEventsTotal != 0 {
		t.Error("처음 보는 로그 종류가 없는데 격리 건수가 있다")
	}
	if len(m.Journal.Streams) != 1 || m.Journal.Streams[0].Stream != "received" {
		t.Fatalf("journal 묶음: %+v", m.Journal)
	}
	// S29 Journal 지운 분량·보류 칸: 처음에는 0이고 빈 배열이다(null과 섞지 않는다).
	s := m.Journal.Streams[0]
	for name, v := range map[string]*uint64{
		"segments_deleted_bytes_total": s.SegmentsDeletedBytesTotal, "segments_force_deleted_bytes_total": s.SegmentsForceDeletedBytesTotal,
		"records_force_deleted_unconsumed_total": s.RecordsForceDeletedUnconsumedTotal, "hold_bytes": s.HoldBytes,
		"hold_limit_bytes": s.HoldLimitBytes,
	} {
		if v == nil || *v != 0 {
			t.Errorf("%s = %v, 0이어야 한다", name, v)
		}
	}
	if s.HoldReleased == nil || len(s.HoldReleased) != 0 {
		t.Errorf("hold_released = %v, 빈 배열이어야 한다", s.HoldReleased)
	}
}
