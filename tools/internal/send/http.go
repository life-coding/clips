// HTTP 수집 전송. 계약은 spec/openapi/ingest.yaml(POST /api/v1/ingest/raw)이다.
//
// 이 파일이 지키는 계약 (ingest.yaml info.description):
//   - 본문은 NDJSON, 한 줄 = {"raw":"<원본 로그>"}, Content-Type application/x-ndjson, 선택 gzip
//   - 요청 하나가 상한(본문 크기·줄 수)을 넘지 않게 자른다. 줄 길이 상한을 넘는 줄은 보내지 않고 센다
//   - 200: accepted/rejected/rejections를 모은다. unprocessed_from_line이 있으면 그 줄부터만 다시 보낸다
//   - 429·503: Retry-After(없으면 지수 백오프)를 지킨 뒤 같은 줄을 다시 보낸다
//   - 400·413·415: 다시 보내지 않는다
//   - 재시도 대기 버퍼에 상한을 두고, 넘쳐 버린 줄을 센다
package send

import (
	"bytes"
	"compress/gzip"
	"context"
	"crypto/tls"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math/rand/v2"
	"net"
	"net/http"
	"strconv"
	"time"

	"github.com/life-coding/clips/tools/internal/ingestapi"
)

// DefaultRetryBufferBytes는 재시도 대기 버퍼(인코딩한 NDJSON 바이트)의 기본 상한이다.
//
// 요청 상한(8MiB)의 네 배다. 대상이 몇 초 막혀도 그동안 생긴 줄을 담을 수 있고,
// 워커 수만큼 곱해도 메모리가 수백 MB를 넘지 않는다. 넘치면 버리고 센다
// (ingest.yaml 재시도 규칙 1, C1 결과 절의 ErrNoSpace 함정).
const DefaultRetryBufferBytes = 4 * ingestapi.DefaultMaxRequestBytes

// DefaultDrainTimeout은 Close가 남은 줄을 보내려고 기다리는 최대 시간이다.
// Retry-After 1~2초를 한두 번 견딜 만큼이다. loggen의 정지 대기(10초)보다 짧아야 한다.
const DefaultDrainTimeout = 5 * time.Second

// maxRetryAfter는 Retry-After를 믿는 상한이다. 값은 대상이 정하므로 터무니없이 큰
// 값으로 송신이 영원히 멈추지 않게 자른다.
const maxRetryAfter = 5 * time.Minute

// maxResponseBytes는 200 응답 본문을 읽는 상한이다. IngestResult는 rejections 64개 ×
// 줄 번호 10개가 최대라 수 KB다. 넘으면 읽지 않고 BadResponses로 센다.
const maxResponseBytes = 64 << 10

// httpResponseDrainLimit는 오류 응답 본문을 버리며 읽을 최대 바이트다.
// 연결을 재사용하려면 본문을 비워야 하지만 큰 본문에 메모리를 쓰지 않는다.
const httpResponseDrainLimit = 4 << 10

type httpSink struct {
	cfg      Config
	client   *http.Client
	url      string
	ctype    string
	auth     string // "Bearer <토큰>" 또는 빈 값. 요청마다 문자열을 만들지 않게 한 번 만든다
	limits   ingestapi.Limits
	delivery *Delivery

	// bodyBudget는 요청 하나에 담을 압축 전 바이트 상한이다. gzip을 쓰면 압축 결과가
	// 원본보다 조금 커질 수 있어(압축되지 않는 데이터) 그만큼 남긴다.
	bodyBudget int
	// lineLimit는 줄 하나(줄바꿈 제외)의 상한이다. MaxLineBytes와 bodyBudget-1 중 작은 값.
	lineLimit int
	// retryCap은 pending의 바이트 상한이다.
	retryCap int

	// pending은 아직 대상이 처리하지 않은 줄들이다. 줄마다 '\n'으로 끝난다.
	// ends[i]는 i번째 줄의 끝(줄바꿈 다음) 위치다. 보낸 줄은 앞에서 잘라 낸다.
	// 배치마다 새로 만들지 않고 재사용한다 (AGENTS.md §5.6).
	pending []byte
	ends    []int

	// retryAt 전에는 보내지 않는다. 0이면 바로 보낸다.
	retryAt time.Time
	// backoff는 Retry-After가 없을 때의 다음 대기다. 성공하면 0으로 돌아간다.
	backoff time.Duration
	// resend는 pending의 맨 앞 줄을 이미 한 번 보냈는지다. Retries를 세는 데 쓴다.
	resend bool

	gzBuf bytes.Buffer
	gz    *gzip.Writer
	rng   *rand.Rand

	closed bool
	// reported는 Delivery.pendingBytes에 마지막으로 반영한 pending 길이다.
	reported int
}

func openHTTP(cfg Config) (Sink, error) {
	scheme := cfg.HTTPScheme
	if scheme == "" {
		scheme = "http"
	}
	if scheme != "http" && scheme != "https" {
		return nil, fmt.Errorf("HTTP 스킴은 http 또는 https여야 한다: %q", scheme)
	}
	path := cfg.HTTPPath
	if path == "" {
		path = ingestapi.Path
	}
	if path[0] != '/' {
		path = "/" + path
	}
	if cfg.HTTPGzip && cfg.HTTPBody == BodyLines {
		// lines는 계약 밖 형식이다. 압축까지 조합하면 무엇을 시험하는지 흐려진다.
		return nil, fmt.Errorf("--http-gzip은 %s 본문에만 쓴다", BodyRawNDJSON)
	}

	limits := cfg.HTTPLimits.Normalize()
	budget := limits.MaxRequestBytes
	if cfg.HTTPGzip {
		budget -= gzipOverhead(budget)
	}
	lineLimit := limits.MaxLineBytes
	if lineLimit > budget-1 {
		lineLimit = budget - 1
	}
	if lineLimit < 1 {
		return nil, fmt.Errorf("HTTP 요청 상한 %d바이트로는 줄 하나도 담을 수 없다", limits.MaxRequestBytes)
	}
	retryCap := cfg.HTTPRetryBufferBytes
	if retryCap <= 0 {
		retryCap = DefaultRetryBufferBytes
	}
	if retryCap < lineLimit+1 {
		return nil, fmt.Errorf("재시도 버퍼 %d바이트가 줄 하나의 상한 %d바이트보다 작다", retryCap, lineLimit+1)
	}

	dialer := &net.Dialer{Timeout: cfg.Timeout, KeepAlive: 30 * time.Second}
	if ip := net.ParseIP(cfg.LocalAddr); ip != nil {
		dialer.LocalAddr = &net.TCPAddr{IP: ip}
	}
	tr := &http.Transport{
		DialContext:         dialer.DialContext,
		MaxIdleConnsPerHost: 1, // Sink 하나는 goroutine 하나 전용이다
		ForceAttemptHTTP2:   true,
		// 우리가 gzip으로 보낼 뿐 응답 압축을 요청할 이유가 없다.
		DisableCompression: true,
	}
	if scheme == "https" {
		conf, err := tlsConfig(cfg)
		if err != nil {
			return nil, err
		}
		tr.TLSClientConfig = conf.Clone()
		tr.TLSClientConfig.MinVersion = tls.VersionTLS12
	}

	delivery := cfg.Delivery
	if delivery == nil {
		delivery = &Delivery{}
	}
	s := &httpSink{
		cfg:        cfg,
		client:     &http.Client{Transport: tr, Timeout: cfg.Timeout},
		url:        scheme + "://" + cfg.address() + path,
		ctype:      ingestapi.ContentType,
		limits:     limits,
		delivery:   delivery,
		bodyBudget: budget,
		lineLimit:  lineLimit,
		retryCap:   retryCap,
		// 재시도 흔들림용이다. 암호학적 난수가 필요 없다 (docs/coding-rules.md §3.6).
		rng: rand.New(rand.NewPCG(uint64(time.Now().UnixNano()), 0)), //nolint:gosec // 백오프 흔들림용 분포
	}
	if cfg.HTTPBody == BodyLines {
		s.ctype = "text/plain; charset=utf-8"
	}
	if cfg.HTTPToken != "" {
		s.auth = "Bearer " + cfg.HTTPToken
	}
	if cfg.HTTPGzip {
		s.gz = gzip.NewWriter(&s.gzBuf)
	}
	return s, nil
}

// gzipOverhead는 압축되지 않는 데이터를 gzip으로 쌌을 때 늘어나는 바이트의 상한이다.
//
// deflate는 압축이 안 되면 저장 블록(5바이트 머리)으로 쓴다. Go의 compress/flate는
// 블록을 최소 수 KB 단위로 끊으므로 0.1%면 넉넉하고, gzip 머리·꼬리(18바이트)와
// 여유로 1KiB를 더한다.
func gzipOverhead(limit int) int { return limit/1000 + 1<<10 }

// SendBatch는 frames를 재시도 버퍼 뒤에 붙이고, 보낼 수 있으면 버퍼를 앞에서부터 보낸다.
//
// 돌려주는 값:
//   - 이벤트 수: 이 호출에서 대상이 **처리했다고 답한** 줄 수(받은 줄 + 거절된 줄).
//     앞선 호출에서 밀린 줄이 이번에 나갔으면 그것도 센다.
//   - 바이트 수: 그 줄들의 압축 전 NDJSON 바이트.
//   - 오류: 연결 실패, 다시 보내지 않는 응답(400·413·415 등). 429·503·부분 처리는
//     오류가 아니다 — 계약대로 기다렸다 다시 보내는 정상 경로다.
//
// Retry-After를 기다리는 동안에는 **막지 않고** 버퍼에 쌓고 돌아온다. 생성기는 장비처럼
// 계속 로그를 만들고, 버퍼가 차면 버린 수를 센다 (ingest.yaml 재시도 규칙 1).
func (s *httpSink) SendBatch(ctx context.Context, frames [][]byte) (int, int64, error) {
	s.enqueue(frames)
	defer s.reportPending()
	if time.Now().Before(s.retryAt) {
		return 0, 0, nil
	}
	return s.flush(ctx)
}

// reportPending은 재시도 버퍼 크기의 변화를 Delivery의 현재값에 더한다(여러 Sink가 함께 쓴다).
func (s *httpSink) reportPending() {
	if d := len(s.pending) - s.reported; d != 0 {
		s.delivery.pendingBytes.Add(int64(d))
		s.reported = len(s.pending)
	}
}

// enqueue는 frames를 NDJSON 줄로 인코딩해 pending 뒤에 붙인다.
//
// 줄 길이 상한을 넘는 줄은 보내지 않고 센다 — 보내 봐야 line_too_long으로 거절된다.
// 버퍼 상한을 넘는 줄은 버리고 센다. 앞에 쌓인 줄을 밀어내지 않는 이유: 순서를
// 지키고, 이미 한 번 보낸 줄을 버리는 일이 없게 하려는 것이다.
func (s *httpSink) enqueue(frames [][]byte) {
	for _, f := range frames {
		start := len(s.pending)
		if s.cfg.HTTPBody == BodyLines {
			s.pending = append(s.pending, f...)
		} else {
			s.pending = appendRawNDJSON(s.pending, f)
		}
		lineLen := len(s.pending) - start
		switch {
		case lineLen > s.lineLimit:
			s.pending = s.pending[:start]
			s.delivery.oversizeDropped.Add(1)
		case len(s.pending)+1 > s.retryCap:
			s.pending = s.pending[:start]
			s.delivery.retryBufDropped.Add(1)
		default:
			s.pending = append(s.pending, '\n')
			s.ends = append(s.ends, len(s.pending))
		}
	}
}

// flush는 pending을 앞에서부터 요청 단위로 보낸다.
//
// 역압(429·503·unprocessed_from_line)이나 연결 실패를 만나면 retryAt을 정하고 멈춘다.
// 다시 보내지 않는 응답은 그 줄들을 버리고 다음 요청으로 넘어간다. 첫 오류를 돌려준다.
func (s *httpSink) flush(ctx context.Context) (int, int64, error) {
	var events int
	var sentBytes int64
	var firstErr error
	for len(s.ends) > 0 {
		lines, size := s.nextChunk()
		out, err := s.post(ctx, lines, size)
		if err != nil {
			// 처리 여부를 모른다. 다시 보낸다 — 중복이 생길 수 있다(at-least-once).
			s.scheduleRetry(0)
			if firstErr == nil {
				firstErr = err
			}
			return events, sentBytes, firstErr
		}
		if s.resend {
			s.delivery.retries.Add(1)
			s.resend = false
		}
		switch {
		case out.processed > 0 || out.backpressure:
			if out.processed > 0 {
				sentBytes += int64(s.ends[out.processed-1])
				events += out.processed
				s.consume(out.processed)
			}
			if out.backpressure {
				s.delivery.backpressureHits.Add(1)
				s.scheduleRetry(out.retryAfter)
				return events, sentBytes, firstErr
			}
			s.backoff = 0
		default:
			// 다시 보내면 안 되는 응답이다. 그 줄들을 버리고 센다.
			s.delivery.notRetried.Add(int64(lines))
			s.consume(lines)
			if firstErr == nil {
				firstErr = out.err
			}
		}
		if out.err != nil && firstErr == nil {
			firstErr = out.err
		}
	}
	return events, sentBytes, firstErr
}

// nextChunk는 pending 앞에서 요청 하나에 담을 줄 수와 바이트를 정한다.
// 줄 하나는 lineLimit 이하라 bodyBudget에 항상 들어가므로 lines는 1 이상이다.
func (s *httpSink) nextChunk() (int, int) {
	lines := 0
	for lines < len(s.ends) && lines < s.limits.MaxLines && s.ends[lines] <= s.bodyBudget {
		lines++
	}
	return lines, s.ends[lines-1]
}

// consume은 pending 앞의 n줄을 잘라 낸다.
func (s *httpSink) consume(n int) {
	if n >= len(s.ends) {
		s.pending, s.ends = s.pending[:0], s.ends[:0]
		return
	}
	shift := s.ends[n-1]
	s.pending = s.pending[:copy(s.pending, s.pending[shift:])]
	kept := copy(s.ends, s.ends[n:])
	s.ends = s.ends[:kept]
	for i := range s.ends {
		s.ends[i] -= shift
	}
}

// scheduleRetry는 다음 전송 시각을 정한다.
//
// Retry-After가 있으면 그대로 지킨다(상한 maxRetryAfter). 없으면 1초부터 두 배씩,
// 최대 60초인 지수 백오프에 흔들림을 더한다 (ingest.yaml 재시도 규칙 2). 흔들림은
// 여러 송신자가 같은 순간에 몰려 다시 보내는 것을 막는다.
func (s *httpSink) scheduleRetry(retryAfter time.Duration) {
	s.resend = true
	wait := retryAfter
	if wait <= 0 {
		switch {
		case s.backoff <= 0:
			s.backoff = ingestapi.BackoffMin
		case s.backoff < ingestapi.BackoffMax:
			s.backoff = min(s.backoff*2, ingestapi.BackoffMax)
		}
		half := s.backoff / 2
		wait = half + time.Duration(s.rng.Int64N(int64(half)+1))
	}
	s.retryAt = time.Now().Add(wait)
}

// postOutcome은 요청 하나의 결과다.
type postOutcome struct {
	// processed는 대상이 처리한 앞쪽 줄 수다.
	processed int
	// backpressure면 retryAt 뒤에 나머지를 다시 보낸다.
	backpressure bool
	retryAfter   time.Duration
	// err는 보고할 오류다. processed가 0이고 backpressure가 아니면 줄들을 버린다.
	err error
}

// post는 pending 앞의 lines줄(size바이트)을 요청 하나로 보낸다.
//
// 돌려주는 오류는 **연결 단계의 실패**뿐이다(처리 여부를 모른다). 응답을 받았으면
// 상태와 관계없이 postOutcome에 담는다.
func (s *httpSink) post(ctx context.Context, lines, size int) (postOutcome, error) {
	body := s.pending[:size]
	if s.gz != nil {
		s.gzBuf.Reset()
		s.gz.Reset(&s.gzBuf)
		if _, err := s.gz.Write(body); err != nil {
			return postOutcome{}, fmt.Errorf("gzip 압축: %w", err)
		}
		if err := s.gz.Close(); err != nil {
			return postOutcome{}, fmt.Errorf("gzip 압축: %w", err)
		}
		body = s.gzBuf.Bytes()
		if len(body) > s.limits.MaxRequestBytes {
			// gzipOverhead가 틀렸다는 뜻이다(불변식 위반). 보내면 413이므로 버린다.
			return postOutcome{err: fmt.Errorf("gzip 결과 %d바이트가 상한 %d를 넘었다", len(body), s.limits.MaxRequestBytes)}, nil
		}
	}

	req, err := http.NewRequestWithContext(ctx, http.MethodPost, s.url, bytes.NewReader(body))
	if err != nil {
		return postOutcome{}, fmt.Errorf("HTTP 요청 만들기: %w", err)
	}
	req.Header.Set("Content-Type", s.ctype)
	if s.auth != "" {
		req.Header.Set("Authorization", s.auth)
	}
	if s.gz != nil {
		req.Header.Set("Content-Encoding", ingestapi.EncodingGzip)
	}
	req.ContentLength = int64(len(body))

	started := time.Now()
	resp, err := s.client.Do(req)
	s.delivery.observeLatency(time.Since(started))
	if err != nil {
		return postOutcome{}, fmt.Errorf("HTTP %s: %w", s.url, err)
	}
	// 응답 본문을 닫지 못하면 그 연결만 버려지고 다음 요청이 새로 연결한다.
	defer func() { _ = resp.Body.Close() }() //nolint:errcheck // 위 주석 참고

	switch {
	case resp.StatusCode/100 == 2:
		return s.readResult(resp, lines), nil
	case resp.StatusCode == http.StatusTooManyRequests || resp.StatusCode == http.StatusServiceUnavailable:
		discardBody(resp)
		return postOutcome{backpressure: true, retryAfter: parseRetryAfter(resp.Header.Get("Retry-After"))}, nil
	default:
		// 400·413·415는 계약상 다시 보내지 않는다. 계약 표에 없는 상태(401·403·404·500 등)도
		// 다시 보내지 않는다 — 처리 여부를 모르는데 다시 보내면 중복이 될 수 있고, 같은
		// 요청은 같은 이유로 또 실패할 가능성이 크다.
		discardBody(resp)
		return postOutcome{err: fmt.Errorf("HTTP %s: 상태 %d (다시 보내지 않는다)", s.url, resp.StatusCode)}, nil
	}
}

// readResult는 200 응답의 IngestResult를 읽는다.
//
// 본문은 대상이 보낸 값이므로 크기를 제한해 읽고 범위를 확인한다. 읽지 못하면 줄은
// 처리된 것으로 본다 — 200은 "append되었다"는 뜻이고, 다시 보내면 중복이다.
func (s *httpSink) readResult(resp *http.Response, lines int) postOutcome {
	raw, err := io.ReadAll(io.LimitReader(resp.Body, maxResponseBytes+1))
	var result ingestapi.Result
	if err == nil && len(raw) <= maxResponseBytes {
		err = json.Unmarshal(raw, &result)
	} else if err == nil {
		err = fmt.Errorf("응답 본문이 %d바이트를 넘었다", maxResponseBytes)
	}
	if err == nil && (result.Accepted < 0 || result.Rejected < 0) {
		err = errors.New("accepted·rejected가 음수다")
	}
	if err == nil && result.UnprocessedFromLine != nil {
		if u := *result.UnprocessedFromLine; u < 1 || u > lines {
			err = fmt.Errorf("unprocessed_from_line %d가 보낸 줄 범위 1~%d 밖이다", u, lines)
		}
	}
	if err != nil {
		s.delivery.badResponses.Add(1)
		return postOutcome{processed: lines, err: fmt.Errorf("HTTP %s: 200 응답을 읽지 못했다: %w", s.url, err)}
	}
	s.delivery.addResult(&result)
	if result.UnprocessedFromLine == nil {
		return postOutcome{processed: lines}
	}
	// 줄 번호는 1부터다. 빈 줄을 보내지 않으므로 줄 번호 n은 n번째로 보낸 줄이다.
	return postOutcome{
		processed:    *result.UnprocessedFromLine - 1,
		backpressure: true,
		retryAfter:   parseRetryAfter(resp.Header.Get("Retry-After")),
	}
}

// parseRetryAfter는 Retry-After(초 단위 정수)를 읽는다. 없거나 읽을 수 없으면 0이다.
//
// v0 서버는 초 단위 정수만 쓴다 (ingest.yaml RetryAfter). HTTP 날짜 형식은 받지 않고
// 백오프로 대신한다.
func parseRetryAfter(v string) time.Duration {
	if v == "" {
		return 0
	}
	secs, err := strconv.ParseInt(v, 10, 64)
	if err != nil || secs < 1 {
		return 0
	}
	if secs > int64(maxRetryAfter/time.Second) {
		return maxRetryAfter
	}
	return time.Duration(secs) * time.Second
}

func discardBody(resp *http.Response) {
	// 연결을 재사용하려고 비울 뿐이다. 실패하면 그 연결이 버려질 뿐이다.
	_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, httpResponseDrainLimit)) //nolint:errcheck // 위 주석 참고
}

// Flush는 재시도 버퍼에 남은 줄을 ctx가 끝날 때까지 보낸다 (Flusher).
//
// Retry-After를 지키며 기다린다. 돌려주는 값은 SendBatch와 같다. 오류는 첫 오류이고,
// ctx가 끝나서 멈춘 것은 오류로 치지 않는다 — 남은 줄은 Close가 세어 알린다.
func (s *httpSink) Flush(ctx context.Context) (int, int64, error) {
	var events int
	var sentBytes int64
	var firstErr error
	for len(s.ends) > 0 {
		if wait := time.Until(s.retryAt); wait > 0 {
			timer := time.NewTimer(wait)
			select {
			case <-ctx.Done():
				timer.Stop()
			case <-timer.C:
			}
		}
		if ctx.Err() != nil {
			break
		}
		n, b, err := s.flush(ctx)
		events += n
		sentBytes += b
		if err != nil && firstErr == nil && ctx.Err() == nil {
			firstErr = err
		}
	}
	return events, sentBytes, firstErr
}

// Close는 남은 줄을 DrainTimeout 안에서 보내 보고 연결을 닫는다.
//
// 보통은 호출자가 먼저 Flush로 비워 두어 여기서 할 일이 없다. 끝내 보내지 못한 줄은
// UnsentAtClose로 세고 오류를 돌려준다 — 사라진 이벤트를 조용히 넘기지 않는다.
// 두 번 불러도 안전하다.
func (s *httpSink) Close() error {
	if s.closed {
		return nil
	}
	s.closed = true
	defer s.client.CloseIdleConnections()

	timeout := s.DrainTimeout()
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	_, _, err := s.Flush(ctx)
	s.reportPending()
	if n := len(s.ends); n > 0 {
		s.delivery.unsentAtClose.Add(int64(n))
		s.pending, s.ends = s.pending[:0], s.ends[:0]
		s.reportPending()
		return fmt.Errorf("HTTP %s: 종료할 때까지 %d줄을 보내지 못했다 (대기 %s)", s.url, n, timeout)
	}
	return err
}

// DrainTimeout은 종료 때 남은 줄을 보내려고 기다릴 시간이다 (Flusher).
func (s *httpSink) DrainTimeout() time.Duration {
	if s.cfg.HTTPDrainTimeout > 0 {
		return s.cfg.HTTPDrainTimeout
	}
	return DefaultDrainTimeout
}

// appendRawNDJSON은 {"raw":"<줄>"}을 붙인다 (ingest.yaml IngestLine).
func appendRawNDJSON(dst, line []byte) []byte {
	dst = append(dst, `{"raw":`...)
	dst = appendJSONString(dst, line)
	return append(dst, '}')
}

// appendJSONString은 바이트열을 JSON 문자열로 붙인다.
//
// encoding/json.Marshal을 쓰지 않는 이유: 배치마다 []byte를 새로 만들고
// 버리게 된다. 로컬 측정에서 이 경로가 HTTP 전송 CPU의 30% 가까이를 차지했다.
// 이스케이프 규칙은 RFC 8259 §7이다.
func appendJSONString(dst, src []byte) []byte {
	const hexDigits = "0123456789abcdef"
	dst = append(dst, '"')
	for _, c := range src {
		switch {
		case c == '"':
			dst = append(dst, '\\', '"')
		case c == '\\':
			dst = append(dst, '\\', '\\')
		case c == '\n':
			dst = append(dst, '\\', 'n')
		case c == '\r':
			dst = append(dst, '\\', 'r')
		case c == '\t':
			dst = append(dst, '\\', 't')
		case c < 0x20:
			dst = append(dst, '\\', 'u', '0', '0', hexDigits[c>>4], hexDigits[c&0xf])
		default:
			// UTF-8 바이트는 그대로 통과시킨다. 생성기는 유효한 UTF-8만 만든다
			// (원천 example이 UTF-8이다). UTF-8이 아닌 원본은 계약이 정하지 않았다(O7).
			dst = append(dst, c)
		}
	}
	return append(dst, '"')
}
