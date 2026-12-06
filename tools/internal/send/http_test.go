package send

import (
	"bytes"
	"context"
	"io"
	"math/rand/v2"
	"net/http"
	"net/http/httptest"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/life-coding/clips/tools/internal/ingestapi"
)

// openTestHTTP는 handler를 루프백 httptest 서버로 띄우고 Sink를 연다.
func openTestHTTP(t *testing.T, cfg Config, handler http.HandlerFunc) *httpSink {
	t.Helper()
	srv := httptest.NewServer(handler)
	t.Cleanup(srv.Close)
	hostPort := strings.TrimPrefix(srv.URL, "http://")
	i := strings.LastIndexByte(hostPort, ':')
	port, err := strconv.Atoi(hostPort[i+1:])
	if err != nil {
		t.Fatal(err)
	}
	cfg.Kind, cfg.Host, cfg.Port = KindHTTP, hostPort[:i], port
	if cfg.Delivery == nil {
		cfg.Delivery = &Delivery{}
	}
	s, err := Open(context.Background(), cfg)
	if err != nil {
		t.Fatal(err)
	}
	return s.(*httpSink) //nolint:errcheck,forcetypeassert // KindHTTP는 항상 *httpSink다
}

func frames(n, size int) [][]byte {
	out := make([][]byte, n)
	for i := range out {
		out[i] = bytes.Repeat([]byte("x"), size)
	}
	return out
}

// TestHTTPRequestHonorsLimits는 요청이 줄 수·크기 상한을 넘지 않게 잘리는지 본다.
func TestHTTPRequestHonorsLimits(t *testing.T) {
	const maxLines, maxBytes = 7, 400
	var requests, lines int
	sink := openTestHTTP(t, Config{HTTPLimits: ingestapi.Limits{MaxLines: maxLines, MaxRequestBytes: maxBytes}},
		func(w http.ResponseWriter, r *http.Request) {
			body, _ := io.ReadAll(r.Body) //nolint:errcheck // 테스트 서버
			n := bytes.Count(body, []byte("\n"))
			if n > maxLines || len(body) > maxBytes {
				t.Errorf("요청이 상한을 넘었다: %d줄 %d바이트", n, len(body))
			}
			if r.URL.Path != ingestapi.Path || r.Header.Get("Content-Type") != ingestapi.ContentType {
				t.Errorf("경로 %q, 형식 %q", r.URL.Path, r.Header.Get("Content-Type"))
			}
			requests++
			lines += n
			_, _ = io.WriteString(w, `{"accepted":`+strconv.Itoa(n)+`,"rejected":0,"rejections":[]}`) //nolint:errcheck // 테스트 서버
		})
	events, _, err := sink.SendBatch(context.Background(), frames(50, 30))
	if err != nil {
		t.Fatal(err)
	}
	if events != 50 || lines != 50 {
		t.Errorf("처리 %d, 서버가 받은 줄 %d다. 50이어야 한다", events, lines)
	}
	// 줄 하나는 {"raw":"<30바이트>"}\n = 41바이트다. 400바이트면 9줄이지만 줄 수 상한 7이 먼저다.
	if requests != 8 {
		t.Errorf("요청이 %d개다. 8개(7줄씩)여야 한다", requests)
	}
}

// TestHTTPRetryBufferOverflow는 Retry-After를 기다리는 동안 버퍼 상한을 넘는 줄을
// 버리고 세는지 본다. 무한히 쌓으면 메모리가 터진다 (ingest.yaml 재시도 규칙 1).
func TestHTTPRetryBufferOverflow(t *testing.T) {
	sink := openTestHTTP(t, Config{HTTPRetryBufferBytes: 1000, HTTPLimits: ingestapi.Limits{MaxLineBytes: 100}}, func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Retry-After", "60")
		w.WriteHeader(http.StatusServiceUnavailable)
	})
	// 줄 하나 = 41바이트. 첫 배치 10줄(410바이트)은 503을 받고 버퍼에 남는다.
	if _, _, err := sink.SendBatch(context.Background(), frames(10, 30)); err != nil {
		t.Fatal(err)
	}
	// Retry-After 동안에는 보내지 않고 쌓는다. 1000바이트에는 24줄까지 들어간다.
	for i := 0; i < 5; i++ {
		events, _, err := sink.SendBatch(context.Background(), frames(10, 30))
		if err != nil || events != 0 {
			t.Fatalf("대기 중에 보냈다: %d, %v", events, err)
		}
	}
	d := sink.delivery.Snapshot()
	if len(sink.ends) != 24 || d.RetryBufferDropped != 60-24 {
		t.Errorf("버퍼 %d줄, 버림 %d다. 24, 36이어야 한다", len(sink.ends), d.RetryBufferDropped)
	}
	if d.Backpressure != 1 {
		t.Errorf("역압 %d", d.Backpressure)
	}
	sink.cfg.HTTPDrainTimeout = 10 * time.Millisecond
	if err := sink.Close(); err == nil {
		t.Error("보내지 못한 줄이 남았는데 Close가 오류를 돌려주지 않았다")
	}
	if got := sink.delivery.Snapshot().UnsentAtClose; got != 24 {
		t.Errorf("종료 시 미전송이 %d다. 24여야 한다", got)
	}
}

// TestHTTPBadResponseIsNotResent는 200인데 본문이 이상하면 다시 보내지 않는지 본다.
// 200은 append되었다는 뜻이라 다시 보내면 중복이다.
func TestHTTPBadResponseIsNotResent(t *testing.T) {
	for _, body := range []string{`not json`, `{"accepted":1,"rejected":0,"rejections":[],"unprocessed_from_line":99}`} {
		requests := 0
		sink := openTestHTTP(t, Config{}, func(w http.ResponseWriter, _ *http.Request) {
			requests++
			_, _ = io.WriteString(w, body) //nolint:errcheck // 테스트 서버
		})
		events, _, err := sink.SendBatch(context.Background(), frames(3, 5))
		if err == nil || events != 3 || len(sink.ends) != 0 {
			t.Errorf("%s: 처리 %d, 남은 줄 %d, 오류 %v", body, events, len(sink.ends), err)
		}
		if sink.delivery.Snapshot().BadResponses != 1 || requests != 1 {
			t.Errorf("%s: 해석 실패 %d, 요청 %d", body, sink.delivery.Snapshot().BadResponses, requests)
		}
	}
}

func TestParseRetryAfter(t *testing.T) {
	cases := map[string]time.Duration{
		"":                              0,
		"0":                             0,
		"-1":                            0,
		"abc":                           0,
		"Wed, 21 Oct 2026 07:28:00 GMT": 0,
		"2":                             2 * time.Second,
		"999999999":                     maxRetryAfter,
	}
	for in, want := range cases {
		if got := parseRetryAfter(in); got != want {
			t.Errorf("%q -> %s. %s를 기대했다", in, got, want)
		}
	}
}

func TestBackoffWithoutRetryAfter(t *testing.T) {
	s := &httpSink{rng: rand.New(rand.NewPCG(1, 2))} //nolint:gosec // 백오프 흔들림 시험용
	var prev time.Duration
	for i := 0; i < 10; i++ {
		before := time.Now()
		s.scheduleRetry(0)
		wait := s.retryAt.Sub(before)
		if wait < s.backoff/2 || wait > s.backoff+time.Millisecond {
			t.Errorf("%d번째 대기 %s가 [%s, %s] 밖이다", i, wait, s.backoff/2, s.backoff)
		}
		if s.backoff < prev || s.backoff > ingestapi.BackoffMax {
			t.Errorf("백오프 %s가 줄었거나 상한을 넘었다", s.backoff)
		}
		prev = s.backoff
	}
	if s.backoff != ingestapi.BackoffMax {
		t.Errorf("열 번 뒤 백오프가 %s다. 상한 %s에 닿아야 한다", s.backoff, ingestapi.BackoffMax)
	}
}

func TestSanitizeReason(t *testing.T) {
	cases := map[string]string{
		"line_too_long":         "line_too_long",
		"":                      reasonOther,
		"evil\nINJECT":          reasonOther,
		strings.Repeat("a", 65): reasonOther,
		"future_reason_2":       "future_reason_2",
	}
	for in, want := range cases {
		if got := sanitizeReason(in); got != want {
			t.Errorf("%q -> %q. %q를 기대했다", in, got, want)
		}
	}
}

func TestOpenHTTPRejectsBadLimits(t *testing.T) {
	for _, cfg := range []Config{
		{Kind: KindHTTP, Host: "127.0.0.1", Port: 1, HTTPGzip: true, HTTPBody: BodyLines},
		{Kind: KindHTTP, Host: "127.0.0.1", Port: 1, HTTPRetryBufferBytes: 10},
	} {
		if _, err := Open(context.Background(), cfg); err == nil {
			t.Errorf("%+v를 받아들였다", cfg)
		}
	}
}

// TestHTTPDeviceToken은 장비 토큰을 주면 요청마다 Authorization: Bearer를 보내고, 주지 않으면 보내지 않는지 본다(B4, IC-R17).
func TestHTTPDeviceToken(t *testing.T) {
	tok := strings.Repeat("t", 43) // 명백한 가짜 값
	for _, c := range []struct {
		token, want string
	}{{tok, "Bearer " + tok}, {"", ""}} {
		var got []string
		sink := openTestHTTP(t, Config{HTTPToken: c.token}, func(w http.ResponseWriter, r *http.Request) {
			got = append(got, r.Header.Get("Authorization"))
			_, _ = io.Copy(io.Discard, r.Body)                                      //nolint:errcheck // 테스트 서버
			_, _ = io.WriteString(w, `{"accepted":3,"rejected":0,"rejections":[]}`) //nolint:errcheck // 테스트 서버
		})
		if _, _, err := sink.SendBatch(context.Background(), frames(3, 10)); err != nil {
			t.Fatal(err)
		}
		if len(got) != 1 || got[0] != c.want {
			t.Fatalf("Authorization %q, 기대 %q", got, c.want)
		}
	}
}
