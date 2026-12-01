// 프로세스 안 왕복 테스트: 루프백 소켓 → 수신기 → 파이프라인 → Journal → reader.
// 외부 서비스를 쓰지 않는다. loggen을 쓰는 왕복은 roundtrip_test.go(integration 태그)다.
package app

import (
	"bytes"
	"compress/gzip"
	"context"
	"crypto/rand"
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
	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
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

// testContent는 A4 전까지 생성물에 없는 LEEF 칸을 더한 표다(parse 패키지 테스트와 같다).
func testContent() *catalog.Content {
	c := catalog.Generated()
	c.SourceLogIDs["Aips_Event"] = "event"
	c.LEEFBodies["aips-leef2-v1"] = catalog.LEEFBody{ModuleIDSource: "header:eventid", PairDelimiterSource: "header:delimiter"}
	return c
}

type testApp struct {
	*App
	t       *testing.T
	stopped bool
}

// startApp은 리스너 셋(xtg-udp, dpx-tcp, aips-http)을 포트 0으로 띄운다.
// extra는 settings에 덧붙일 키, devices는 등록 장비 JSON 배열이다.
func startApp(t *testing.T, extra map[string]string, devices string) *testApp {
	t.Helper()
	return startAppFull(t, `
		{"id": "xtg-udp", "protocol": "udp", "bind": "127.0.0.1", "port": 0, "device_type": "XTG"},
		{"id": "dpx-tcp", "protocol": "tcp", "bind": "127.0.0.1", "port": 0, "device_type": "DPX"},
		{"id": "aips-http", "protocol": "http", "bind": "127.0.0.1", "port": 0, "device_type": "AIPS"}`, extra, devices)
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
		devices = "[]"
	}
	cfgJSON := fmt.Sprintf(`{"settings": %s, "devices": %s, "listeners": [%s]}`, sj, devices, listeners)
	cfg, err := config.Parse([]byte(cfgJSON))
	if err != nil {
		t.Fatal(err)
	}
	a, err := Start(cfg, testContent(), slog.New(slog.NewTextHandler(io.Discard, nil)))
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
	for k, v := range header {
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

	udp, err := net.Dial("udp", a.addr("xtg-udp"))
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

	tcp, err := net.Dial("tcp", a.addr("dpx-tcp"))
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
	resp, rb := postNDJSON(t, "http://"+a.addr("aips-http")+"/api/v1/ingest/raw", body.Bytes(), nil)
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
	for _, r := range recs {
		if r.GetFlags()&parse.FlagDeviceUnknown == 0 || r.GetDeviceId() != 0 {
			t.Fatal("등록되지 않은 송신 주소는 device_id 0 + FLAG_DEVICE_UNKNOWN이어야 한다")
		}
		if r.GetRecvTimeUs() == 0 || r.GetSchemaVersion() == 0 {
			t.Fatal("recv_time·schema_version이 비었다")
		}
	}
}

func TestRegisteredDeviceAndForgedBodyFields(t *testing.T) {
	a := startApp(t, nil, `[{"addr": "127.0.0.1", "device_id": 77, "site_id": 5, "tenant_id": 0}]`)
	// 본문의 tenant_id·device_id는 위조할 수 있으므로 읽지 않는다 (ingest.yaml).
	line := fmt.Sprintf(`{"raw":%q,"tenant_id":9,"device_id":1234}`, goldenLine(t, "Aips_Event"))
	resp, rb := postNDJSON(t, "http://"+a.addr("aips-http")+"/api/v1/ingest/raw", []byte(line+"\n"), nil)
	if resp.StatusCode != 200 {
		t.Fatalf("%d %s", resp.StatusCode, rb)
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

func TestHTTPContract(t *testing.T) {
	a := startApp(t, map[string]string{"data.ingest.http.max_lines": "8", "data.ingest.http.max_line_bytes": "4096"}, "")
	url := "http://" + a.addr("aips-http") + "/api/v1/ingest/raw"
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
			`{"raw": "LEEF:2.0|AhnLab|AIPS|1.0|event||sid=1"}`, // 8 이스케이프된 키도 raw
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
		c, err := net.Dial("tcp", a.addr("dpx-tcp"))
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
	l := reg.Listeners[1]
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
	c1, err := net.Dial("tcp", a.addr("dpx-tcp"))
	if err != nil {
		t.Fatal(err)
	}
	defer c1.Close()
	waitFor(t, "첫 연결", func() bool { return a.Registry().Listeners[1].Connections.Load() == 1 })
	c2, err := net.Dial("tcp", a.addr("dpx-tcp"))
	if err != nil {
		t.Fatal(err)
	}
	defer c2.Close()
	_ = c2.SetReadDeadline(time.Now().Add(2 * time.Second))
	if _, err := c2.Read(make([]byte, 1)); err == nil {
		t.Fatal("상한을 넘는 연결은 닫혀야 한다")
	}
	if a.Registry().Listeners[1].ConnRejected.Load() != 1 {
		t.Error("거절한 연결을 세지 않았다")
	}
}

// TestJournalFullBackpressure: Journal이 가득 차면(ErrNoSpace) HTTP는 조용히 버리지 않고
// unprocessed_from_line 또는 503 + Retry-After로 알린다.
func TestJournalFullBackpressure(t *testing.T) {
	a := startApp(t, map[string]string{"data.journal.primary_max_bytes": "2MiB"}, "")
	url := "http://" + a.addr("aips-http") + "/api/v1/ingest/raw"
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
	// Journal이 가득 찬 채로 닫으면 마지막 열린 블록을 내보낼 자리가 없어 Close가 ErrNoSpace를
	// 돌려준다. 종료는 그 오류를 숨기지 않고 알려야 한다(append 성공 ≠ 지속, C1 결과 절).
	a.stopped = true
	if err := a.Stop(context.Background()); !errors.Is(err, journal.ErrNoSpace) {
		t.Fatalf("가득 찬 Journal의 종료 오류가 ErrNoSpace가 아니다: %v", err)
	}
	recs := a.readAll()
	if len(recs) > accepted {
		t.Fatalf("Journal %d건, 받았다고 답한 줄 %d건", len(recs), accepted)
	}
	t.Logf("받았다고 답한 줄 %d, 지속된 레코드 %d (차이는 닫을 때 내보내지 못한 마지막 블록)", accepted, len(recs))
}

func TestMetricsEndpoint(t *testing.T) {
	a := startApp(t, nil, "")
	postNDJSON(t, "http://"+a.addr("aips-http")+"/api/v1/ingest/raw", ndjsonLine(goldenLine(t, "Aips_Event")), nil)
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
				Stream         string
				HeadNextOffset *uint64 `json:"head_next_offset"`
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
		if l.ID == "aips-http" && (l.ReceivedEventsTotal == nil || *l.ReceivedEventsTotal != 1) {
			t.Errorf("HTTP 리스너 수신 %v", l.ReceivedEventsTotal)
		}
		if l.ID != "xtg-udp" && l.UDPDroppedTotal != nil {
			t.Error("UDP가 아닌 리스너의 udp_dropped_total은 null이어야 한다")
		}
	}
	if *m.Ingest.QuarantinedEventsTotal != 1 {
		t.Error("미등록 장비 격리 건수")
	}
	if len(m.Journal.Streams) != 1 || m.Journal.Streams[0].Stream != "received" {
		t.Errorf("journal 묶음: %+v", m.Journal)
	}
}
