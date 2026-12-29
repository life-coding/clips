package recv

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"io"
	"log/slog"
	"net"
	"net/http"
	"os"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	journal "github.com/life-coding/clips/journal/go"
	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
	"github.com/life-coding/clips/services/ingest/go/internal/config"
	"github.com/life-coding/clips/services/ingest/go/internal/devtable"
	"github.com/life-coding/clips/services/ingest/go/internal/live"
	"github.com/life-coding/clips/services/ingest/go/internal/metrics"
	"github.com/life-coding/clips/services/ingest/go/internal/pipeline"
)

// 수신기 견고성 회귀 시험: 역압 중 닫기, Accept 일시 오류, 연결 상한(전체·출발지별), 완성 프레임 없는 연결, HTTP Commit 실패.

// testWriter는 시험용 Journal이다. block이 열려 있으면 AppendRaw가 release가 닫힐 때까지 막힌다(역압 흉내).
// commitErr가 있으면 Commit이 실패하고 head는 쓴 끝까지로 보인다(앞 Commit이 다 내보낸 상황).
type testWriter struct {
	block     bool
	release   chan struct{}
	commitErr error

	mu   sync.Mutex
	next uint64
}

func (w *testWriter) Append(*journal.Record) (uint64, error) {
	return 0, errors.New("쓰지 않는다")
}
func (w *testWriter) AppendBatch([]*journal.Record) (uint64, error) {
	return 0, errors.New("쓰지 않는다")
}
func (w *testWriter) AppendRaw([]byte, int64) (uint64, error) {
	if w.block {
		<-w.release
	}
	w.mu.Lock()
	defer w.mu.Unlock()
	off := w.next
	w.next++
	return off, nil
}
func (w *testWriter) Commit() error { return w.commitErr }
func (w *testWriter) NextOffset() uint64 {
	w.mu.Lock()
	defer w.mu.Unlock()
	return w.next
}
func (w *testWriter) Close() error { return nil }
func (w *testWriter) Metrics() journal.WriterMetrics {
	n := w.NextOffset()
	return journal.WriterMetrics{HeadNextOffset: n, NextOffset: n}
}

type testResolver struct{ cat *catalog.Catalog }

func (r testResolver) LogType(id string) (*catalog.Parser, bool) {
	p := r.cat.ParserByID(id)
	return p, p != nil
}
func (r testResolver) DefaultLogType(uint32) (string, *catalog.Parser) { return "", nil }

// Selector는 목록 ID를 그대로 로그 유형 ID로 쓴 고르기 표다(캐시 없음 — 시험용).
func (r testResolver) Selector(ids []string) (*catalog.Selector, error) {
	list := make([]catalog.ListEntry, 0, len(ids))
	for _, id := range ids {
		p, _ := r.LogType(id)
		list = append(list, catalog.ListEntry{LogTypeID: id, Parser: p})
	}
	return catalog.NewSelector(list)
}

// testToken은 시험 장비의 HTTP 토큰이다. 명백한 가짜 값(같은 글자 43개)이다.
var testToken = strings.Repeat("t", 43)

// newTestEndpoint는 파싱 일꾼 하나, 큐 하나짜리 파이프라인 위의 리스너를 만든다. 장비 7(IPS)은 testToken으로 식별한다.
func newTestEndpoint(t *testing.T, w journal.Writer, protocol string, tune func(*config.Settings)) *Endpoint {
	t.Helper()
	cat, err := catalog.Build()
	if err != nil {
		t.Fatal(err)
	}
	sum := sha256.Sum256([]byte(testToken))
	devs, probs := devtable.Build([]devtable.Spec{{ID: 7, DeviceTypeCode: 5, SourceIPs: []string{"192.0.2.7"},
		TokenSHA256: []string{hex.EncodeToString(sum[:])}, LogTypeID: "aips-leef2-v1", Enabled: true}}, testResolver{cat})
	if probs != nil {
		t.Fatal(probs)
	}
	reg := metrics.New(cat.SchemaVersion, nil, cat.DeviceTypeName, 1e9)
	p := pipeline.New(pipeline.Options{Catalog: cat, Active: live.NewActive(&live.State{Revision: 1, Catalog: cat, Devices: devs}),
		Writer: w, Metrics: reg, Workers: 1, QueueBatches: 1, MaxQueuedRecords: 1, MaxRawBytes: 1 << 20,
		Logger: slog.New(slog.DiscardHandler)})
	t.Cleanup(p.Close)
	s := config.Defaults()
	if tune != nil {
		tune(&s)
	}
	return NewEndpoint(config.Listener{ID: "t-" + protocol, Protocol: protocol, Bind: "127.0.0.1"}, s, reg, p)
}

// serveTCP는 리스너를 띄우고 Serve가 끝나면 닫히는 채널을 돌려준다.
func serveTCP(t *testing.T, ep *Endpoint, ln net.Listener) (*TCP, context.CancelFunc, <-chan struct{}) {
	t.Helper()
	if ln == nil {
		var err error
		if ln, err = net.Listen("tcp", "127.0.0.1:0"); err != nil {
			t.Fatal(err)
		}
	}
	tcp := newTCP(ep, ln, slog.New(slog.DiscardHandler))
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() {
		defer close(done)
		if err := tcp.Serve(ctx); err != nil {
			t.Errorf("Serve: %v", err)
		}
	}()
	t.Cleanup(func() {
		cancel()
		_ = tcp.Close()
		<-done
	})
	return tcp, cancel, done
}

func waitCond(t *testing.T, what string, d time.Duration, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(d)
	for !cond() {
		if time.Now().After(deadline) {
			t.Fatalf("기다렸지만 오지 않았다: %s", what)
		}
		time.Sleep(10 * time.Millisecond)
	}
}

// closedByServer는 서버가 연결을 닫았는지(시한 안에 EOF·reset) 본다. 시한까지 열려 있으면 false다.
func closedByServer(t *testing.T, c net.Conn, d time.Duration) bool {
	t.Helper()
	_ = c.SetReadDeadline(time.Now().Add(d))
	_, err := c.Read(make([]byte, 1))
	if err == nil {
		t.Fatal("서버가 보낼 것이 없다")
	}
	return !errors.Is(err, os.ErrDeadlineExceeded)
}

// TestTCPCloseUnderBackpressure: 파이프라인이 막혀 연결 고루틴이 Submit에서 기다려도 Close는 바로 돌아오고, Serve의 ctx를 끊으면
// 연결이 풀려 Serve가 끝난다. 예전에는 Close가 연결 고루틴을 시한 없이 기다려 설정 교체·종료가 멈췄다.
func TestTCPCloseUnderBackpressure(t *testing.T) {
	w := &testWriter{block: true, release: make(chan struct{})}
	ep := newTestEndpoint(t, w, "tcp", nil)
	t.Cleanup(func() { close(w.release) }) // 파이프라인 Close(먼저 등록한 정리)보다 먼저 돈다
	tcp, cancel, done := serveTCP(t, ep, nil)
	c, err := net.Dial("tcp", tcp.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	go func() {
		line := []byte("<14>backpressure line\n")
		for i := 0; i < 200; i++ {
			if _, err := c.Write(line); err != nil {
				return
			}
			time.Sleep(2 * time.Millisecond)
		}
	}()
	waitCond(t, "역압", 5*time.Second, ep.Registry.Recv.Backpressure.Load)

	closed := make(chan error, 1)
	go func() { closed <- tcp.Close() }()
	select {
	case <-closed:
	case <-time.After(2 * time.Second):
		t.Fatal("역압 중 Close가 돌아오지 않는다")
	}
	cancel()
	select {
	case <-done:
	case <-time.After(3 * time.Second):
		t.Fatal("수신 ctx를 끊었는데 Serve가 끝나지 않는다")
	}
}

// flakyListener는 앞의 fails번 Accept를 일시 오류(fd 한도)로 돌려준다.
type flakyListener struct {
	net.Listener
	fails    atomic.Int32
	returned chan struct{}
}

func (l *flakyListener) Accept() (net.Conn, error) {
	if l.fails.Add(-1) >= 0 {
		defer func() {
			select {
			case l.returned <- struct{}{}:
			default:
			}
		}()
		return nil, &net.OpError{Op: "accept", Net: "tcp", Err: errors.New("too many open files")}
	}
	return l.Listener.Accept()
}

// TestTCPAcceptErrorKeepsServing: Accept가 일시 오류를 내도 리스너는 끝나지 않고 쉬었다 다시 받는다. 그동안 오류 상태로 보이고
// 다시 받으면 지운다. 예전에는 Serve가 그냥 끝나 리스너가 조용히 멈췄다.
func TestTCPAcceptErrorKeepsServing(t *testing.T) {
	ep := newTestEndpoint(t, &testWriter{}, "tcp", nil)
	inner, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	ln := &flakyListener{Listener: inner, returned: make(chan struct{}, 1)}
	ln.fails.Store(3)
	_, _, done := serveTCP(t, ep, ln)
	<-ln.returned
	waitCond(t, "Accept가 실패하는 동안 오류 상태", 2*time.Second, func() bool { return ep.AcceptError() != "" })
	c, err := net.Dial("tcp", inner.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	if _, err := c.Write([]byte("<14>after accept error\n")); err != nil {
		t.Fatal(err)
	}
	select {
	case <-done:
		t.Fatal("Accept 오류 뒤 Serve가 끝났다")
	default:
	}
	waitCond(t, "다시 받은 연결의 메시지", 5*time.Second, func() bool { return ep.Metrics.Events.Load() == 1 })
	if msg := ep.AcceptError(); msg != "" {
		t.Errorf("다시 받는데 오류 상태가 남았다: %s", msg)
	}
}

// TestTCPPerSourceLimit: 한 출발지는 출발지별 상한까지만 연결을 연다. 넘는 연결은 받자마자 닫고 센다.
func TestTCPPerSourceLimit(t *testing.T) {
	ep := newTestEndpoint(t, &testWriter{}, "tcp", func(s *config.Settings) {
		s.TCPMaxConnections, s.TCPMaxConnectionsPerSource = 100, 2
	})
	tcp, _, _ := serveTCP(t, ep, nil)
	var conns []net.Conn
	defer func() {
		for _, c := range conns {
			_ = c.Close()
		}
	}()
	for i := 0; i < 2; i++ {
		c, err := net.Dial("tcp", tcp.Addr().String())
		if err != nil {
			t.Fatal(err)
		}
		conns = append(conns, c)
	}
	waitCond(t, "연결 2개", 5*time.Second, func() bool { return ep.Metrics.Connections.Load() == 2 })
	c3, err := net.Dial("tcp", tcp.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	conns = append(conns, c3)
	if !closedByServer(t, c3, 2*time.Second) {
		t.Fatal("출발지별 상한을 넘는 연결이 열려 있다")
	}
	if got := ep.Metrics.ConnRejected.Load(); got != 1 {
		t.Errorf("거절 %d, 기대 1", got)
	}
	if closedByServer(t, conns[0], 100*time.Millisecond) {
		t.Error("상한 안의 연결이 닫혔다")
	}
}

// TestTCPTrickleWithoutFrameIsClosed: 바이트를 조금씩 보내기만 하고 프레임을 끝내지 않는 연결은 유휴 시간이 지나면 닫힌다.
// 프레임을 계속 끝내는 연결은 유휴 시간보다 오래 열려 있다. 예전에는 1바이트만 와도 시한이 다시 걸려 연결을 끝없이 붙잡았다.
func TestTCPTrickleWithoutFrameIsClosed(t *testing.T) {
	const idle = 400 * time.Millisecond
	ep := newTestEndpoint(t, &testWriter{}, "tcp", func(s *config.Settings) { s.TCPIdleTimeout = idle })
	tcp, _, _ := serveTCP(t, ep, nil)

	trickle, err := net.Dial("tcp", tcp.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	defer trickle.Close()
	good, err := net.Dial("tcp", tcp.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	defer good.Close()
	stop := make(chan struct{})
	defer close(stop)
	go func() {
		tk := time.NewTicker(100 * time.Millisecond)
		defer tk.Stop()
		for {
			select {
			case <-stop:
				return
			case <-tk.C:
				_, _ = trickle.Write([]byte("x")) // 줄바꿈 없이 1바이트씩
				_, _ = good.Write([]byte("<14>frame\n"))
			}
		}
	}()
	start := time.Now()
	if !closedByServer(t, trickle, 4*idle) {
		t.Fatal("프레임 없이 조금씩 보내는 연결이 유휴 시간을 넘어 열려 있다")
	}
	if el := time.Since(start); el < idle/2 {
		t.Fatalf("너무 빨리 닫았다: %v", el)
	}
	if closedByServer(t, good, 2*idle) {
		t.Fatal("프레임을 계속 보내는 연결을 닫았다")
	}
}

// serveHTTP는 HTTP 수집 리스너를 띄운다.
func serveHTTP(t *testing.T, ep *Endpoint) *HTTP {
	t.Helper()
	ep.Config.Port = 0
	h, err := ListenHTTP(ep, slog.New(slog.DiscardHandler))
	if err != nil {
		t.Fatal(err)
	}
	done := make(chan struct{})
	go func() {
		defer close(done)
		if err := h.Serve(); err != nil {
			t.Errorf("Serve: %v", err)
		}
	}()
	t.Cleanup(func() {
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		_ = h.Close(ctx)
		<-done
	})
	return h
}

// TestHTTPConnectionLimit: HTTP 수집 리스너도 연결 수 상한이 있다. 넘는 연결은 받자마자 닫고 센다.
func TestHTTPConnectionLimit(t *testing.T) {
	ep := newTestEndpoint(t, &testWriter{}, "http", func(s *config.Settings) { s.TCPMaxConnections = 1 })
	h := serveHTTP(t, ep)
	c1, err := net.Dial("tcp", h.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	defer c1.Close()
	waitCond(t, "첫 연결", 5*time.Second, func() bool { return ep.Metrics.Connections.Load() == 1 })
	c2, err := net.Dial("tcp", h.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	defer c2.Close()
	if !closedByServer(t, c2, 2*time.Second) {
		t.Fatal("상한을 넘는 HTTP 연결이 열려 있다")
	}
	if got := ep.Metrics.ConnRejected.Load(); got != 1 {
		t.Errorf("거절 %d, 기대 1", got)
	}
	// 첫 연결을 닫으면 자리가 돌아온다.
	_ = c1.Close()
	waitCond(t, "자리 반납", 5*time.Second, func() bool { return ep.Metrics.Connections.Load() == 0 })
	resp, err := http.Get("http://" + h.Addr().String() + IngestPath)
	if err != nil {
		t.Fatal(err)
	}
	_ = resp.Body.Close()
	if resp.StatusCode != http.StatusMethodNotAllowed {
		t.Fatalf("자리가 돌아온 뒤 요청 %d", resp.StatusCode)
	}
}

// TestHTTPCommitErrorButAllDurable: Commit이 실패했지만 앞 Commit이 이 배치까지 내보내 모든 줄이 지속되었으면, 응답은 전부 받은
// 것이다. 예전에는 이 경우 줄 번호 표를 -1로 읽어 처리기가 죽고 응답 없이 연결이 끊겼다.
func TestHTTPCommitErrorButAllDurable(t *testing.T) {
	ep := newTestEndpoint(t, &testWriter{commitErr: journal.ErrNoSpace}, "http", nil)
	h := serveHTTP(t, ep)
	line := `{"raw":"LEEF:2.0|Clips|AIPS|1|event||stime=20190528T111400.671\tsrc_ip=192.0.2.1\tblock=1"}` + "\n"
	req, err := http.NewRequest(http.MethodPost, "http://"+h.Addr().String()+IngestPath, bytes.NewBufferString(line+line))
	if err != nil {
		t.Fatal(err)
	}
	req.Header.Set("Content-Type", contentTypeNDJSON)
	req.Header.Set("Authorization", "Bearer "+testToken)
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatalf("응답이 없다: %v", err)
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(resp.Body)
	if resp.StatusCode != http.StatusOK || !strings.Contains(string(body), `"accepted":2`) ||
		strings.Contains(string(body), "unprocessed_from_line") {
		t.Fatalf("%d %s", resp.StatusCode, body)
	}
}
