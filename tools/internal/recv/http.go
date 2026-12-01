// HTTP 수신. spec/openapi/ingest.yaml(POST /api/v1/ingest/raw)의 수신 흉내다.
//
// D·E 흐름의 ingest가 없을 때 loggen을 시험하는 상대다. 그래서 **같은 계약으로 받고
// 같은 모양으로 응답한다**: 415(형식·인코딩), 413(크기·줄 수, 아무 줄도 넣지 않는다),
// 400(본문을 읽을 수 없다), 200 + IngestResult(줄 단위 거절, unprocessed_from_line),
// 429·503 + Retry-After. 역압은 --fail-*·--partial-* 설정으로 흉내낸다.
//
// Journal에 넣는 대신 Counter에 센다. 장비·테넌트 멤버는 계약대로 읽지 않는다.
package recv

import (
	"bytes"
	"compress/gzip"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"mime"
	"net"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/life-coding/clips/tools/internal/ingestapi"
)

// DefaultRetryAfter는 실패·부분 처리 흉내 응답의 Retry-After 기본값이다.
const DefaultRetryAfter = time.Second

func (s *Server) startHTTP(ctx context.Context) error {
	ln, err := net.Listen("tcp", s.cfg.Bind)
	if err != nil {
		return fmt.Errorf("HTTP %s 바인드: %w", s.cfg.Bind, err)
	}

	mux := http.NewServeMux()
	path := s.cfg.HTTPPath
	if path == "" {
		path = "/"
	}
	mux.HandleFunc(path, s.handleIngest)
	srv := &http.Server{
		Handler:           mux,
		ReadHeaderTimeout: 5 * time.Second, // Slowloris 방지
	}

	s.mu.Lock()
	s.listener, s.addr = ln, ln.Addr().String()
	s.mu.Unlock()

	// ctx가 끝나면 열린 연결까지 닫는다. Close는 리스너를 닫아 Serve를
	// 돌려보낸다. 둘 중 무엇이 먼저 와도 goroutine이 끝난다.
	//nolint:errcheck // 취소 경로의 Close. 아래 Serve가 ErrServerClosed로 끝나는 것으로 확인한다
	stopOnCancel := context.AfterFunc(ctx, func() { _ = srv.Close() })

	s.wg.Add(1)
	go func() {
		defer s.wg.Done()
		defer stopOnCancel()
		if err := srv.Serve(ln); err != nil && !errors.Is(err, http.ErrServerClosed) {
			// 리스너가 닫혀서 끝난 경우다. 여기서 더 할 일이 없다.
			_ = err
		}
	}()
	return nil
}

// bodyPool은 요청 본문 버퍼다. 요청마다 최대 8MiB를 새로 잡지 않는다.
var bodyPool = sync.Pool{New: func() any { return new(bytes.Buffer) }}

// handleIngest는 요청 하나를 계약대로 처리한다.
func (s *Server) handleIngest(w http.ResponseWriter, req *http.Request) {
	if req.Method != http.MethodPost {
		w.Header().Set("Allow", http.MethodPost)
		http.Error(w, "POST만 받는다", http.StatusMethodNotAllowed)
		return
	}
	if !isNDJSON(req.Header.Get("Content-Type")) {
		writeProblem(w, http.StatusUnsupportedMediaType, "", "형식을 받을 수 없다",
			"Content-Type은 "+ingestapi.ContentType+"이어야 한다")
		return
	}
	encoding := strings.ToLower(strings.TrimSpace(req.Header.Get("Content-Encoding")))
	if encoding != "" && encoding != "identity" && encoding != ingestapi.EncodingGzip {
		writeProblem(w, http.StatusUnsupportedMediaType, "", "형식을 받을 수 없다",
			"Content-Encoding은 gzip만 받는다")
		return
	}
	s.applyDelay(req.Context())
	if s.shouldFail() {
		// 역압 흉내: 아무 줄도 넣지 않았다. 보내는 쪽의 재시도 경로를 시험한다.
		s.writeBackpressure(w)
		return
	}

	limits := s.cfg.HTTPLimits.Normalize()
	buf, _ := bodyPool.Get().(*bytes.Buffer) //nolint:errcheck // 풀에는 *bytes.Buffer만 넣는다
	buf.Reset()
	defer bodyPool.Put(buf)
	if status, detail := readBody(w, req, encoding == ingestapi.EncodingGzip, limits.MaxRequestBytes, buf); status != 0 {
		writeTooLargeOrBad(w, status, detail)
		return
	}

	body := buf.Bytes()
	if n := countLines(body); n > limits.MaxLines {
		writeProblem(w, http.StatusRequestEntityTooLarge, ingestapi.ProblemPayloadTooLarge,
			"요청이 수집 상한을 넘었다",
			fmt.Sprintf("줄 수 %d이 상한 %d를 넘었다 (data.ingest.http.max_lines)", n, limits.MaxLines))
		return
	}

	result, partial := s.processLines(body, limits.MaxLineBytes)
	if partial {
		w.Header().Set("Retry-After", s.retryAfterSeconds())
	}
	w.Header().Set("Content-Type", "application/json")
	// 응답 쓰기 실패는 연결이 끊긴 것이다. 보내는 쪽이 다시 보낸다(at-least-once).
	_ = json.NewEncoder(w).Encode(result) //nolint:errcheck // 위 주석 참고
}

// readBody는 본문을 buf에 읽는다. 문제가 있으면 (HTTP 상태, 설명)을 돌려준다.
//
// 압축된 채로도, 푼 뒤에도 max를 적용한다. 푸는 도중 넘으면 바로 멈춘다(압축 폭탄).
func readBody(w http.ResponseWriter, req *http.Request, gzipped bool, maxBytes int, buf *bytes.Buffer) (int, string) {
	var reader io.Reader = http.MaxBytesReader(w, req.Body, int64(maxBytes))
	if gzipped {
		zr, err := gzip.NewReader(reader)
		if err != nil {
			return statusForReadError(err, maxBytes, "gzip 머리를 읽을 수 없다")
		}
		defer func() { _ = zr.Close() }() //nolint:errcheck // 읽기 전용이다. 오류는 Read에서 이미 본다
		reader = io.LimitReader(zr, int64(maxBytes)+1)
	}
	if _, err := buf.ReadFrom(reader); err != nil {
		return statusForReadError(err, maxBytes, "본문을 읽을 수 없다")
	}
	if buf.Len() > maxBytes {
		return http.StatusRequestEntityTooLarge,
			fmt.Sprintf("압축을 푼 본문이 상한 %d바이트를 넘었다 (data.ingest.http.max_request_bytes)", maxBytes)
	}
	return 0, ""
}

func statusForReadError(err error, maxBytes int, what string) (int, string) {
	var tooLarge *http.MaxBytesError
	if errors.As(err, &tooLarge) {
		return http.StatusRequestEntityTooLarge,
			fmt.Sprintf("본문이 상한 %d바이트를 넘었다 (data.ingest.http.max_request_bytes)", maxBytes)
	}
	// 오류 문장에 받은 내용이 섞이지 않게 고정 문장만 쓴다 (docs/coding-rules.md §3.2).
	return http.StatusBadRequest, what
}

func writeTooLargeOrBad(w http.ResponseWriter, status int, detail string) {
	if status == http.StatusRequestEntityTooLarge {
		writeProblem(w, status, ingestapi.ProblemPayloadTooLarge, "요청이 수집 상한을 넘었다", detail)
		return
	}
	writeProblem(w, status, "", "본문을 NDJSON으로 읽을 수 없다", detail)
}

// processLines는 줄을 순서대로 검사하고 센다.
//
// 부분 처리 흉내(PartialFirst)면 공백이 아닌 줄의 앞 절반만 처리하고 나머지는
// unprocessed_from_line으로 돌려준다. 두 번째 값이 그 여부다.
func (s *Server) processLines(body []byte, maxLineBytes int) (ingestapi.Result, bool) {
	result := ingestapi.Result{Rejections: []ingestapi.Rejection{}}
	rejections := make([]ingestapi.Rejection, len(ingestapi.Reasons))

	processLimit := -1
	if s.takePartial() {
		processLimit = countLines(body) / 2
	}

	now := time.Now()
	processed := 0
	lineNo := 0
	partial := false
	for rest := body; len(rest) > 0; {
		var line []byte
		if i := bytes.IndexByte(rest, '\n'); i >= 0 {
			line, rest = rest[:i], rest[i+1:]
		} else {
			line, rest = rest, nil
		}
		lineNo++
		line = trimCR(line)
		if isBlank(line) {
			continue // 빈 줄은 건너뛰고 세지 않는다. 번호는 차지한다
		}
		if processLimit >= 0 && processed >= processLimit {
			u := lineNo
			result.UnprocessedFromLine = &u
			partial = true
			break
		}
		processed++
		raw, reason := checkIngestLine(line, maxLineBytes)
		if reason == "" {
			s.counter.Observe(raw, now)
			result.Accepted++
			continue
		}
		s.counter.AddRejected()
		result.Rejected++
		rej := &rejections[reasonIndex[reason]]
		rej.Reason = reason
		rej.Count++
		if len(rej.Lines) < ingestapi.MaxRejectionLines {
			rej.Lines = append(rej.Lines, lineNo)
		}
	}
	for _, rej := range rejections {
		if rej.Count > 0 {
			result.Rejections = append(result.Rejections, rej)
		}
	}
	return result, partial
}

// reasonIndex는 사유 이름 → rejections 자리다. 응답의 사유 순서를
// ingestapi.Reasons 순서로 고정한다. 시작 때 한 번 만들고 읽기만 한다.
var reasonIndex = func() map[string]int {
	m := make(map[string]int, len(ingestapi.Reasons))
	for i, r := range ingestapi.Reasons {
		m[r] = i
	}
	return m
}()

// countLines는 공백이 아닌 줄 수를 센다 (요청당 줄 수 상한의 대상).
func countLines(body []byte) int {
	n := 0
	for rest := body; len(rest) > 0; {
		var line []byte
		if i := bytes.IndexByte(rest, '\n'); i >= 0 {
			line, rest = rest[:i], rest[i+1:]
		} else {
			line, rest = rest, nil
		}
		if !isBlank(line) {
			n++
		}
	}
	return n
}

func isBlank(line []byte) bool {
	return len(bytes.TrimSpace(line)) == 0
}

// isNDJSON은 Content-Type이 application/x-ndjson인지 본다. 매개변수(charset)는 무시한다.
func isNDJSON(v string) bool {
	mediaType, _, err := mime.ParseMediaType(v)
	return err == nil && mediaType == ingestapi.ContentType
}

// takePartial은 이번 요청을 부분 처리로 흉내낼지 정한다. PartialFirst개를 쓰면 끝이다.
func (s *Server) takePartial() bool {
	if s.cfg.PartialFirst <= 0 {
		return false
	}
	return s.partialDone.Add(1) <= int64(s.cfg.PartialFirst)
}

func (s *Server) retryAfterSeconds() string {
	d := s.cfg.RetryAfter
	if d <= 0 {
		d = DefaultRetryAfter
	}
	secs := int64(d / time.Second)
	if secs < 1 {
		secs = 1 // 명세의 RetryAfter minimum: 1
	}
	return strconv.FormatInt(secs, 10)
}

// writeBackpressure는 429 또는 503 + Retry-After를 쓴다.
func (s *Server) writeBackpressure(w http.ResponseWriter) {
	w.Header().Set("Retry-After", s.retryAfterSeconds())
	status := s.cfg.FailStatus
	if status == http.StatusTooManyRequests {
		writeProblem(w, status, "", "송신자 수신 상한을 넘었다", "실패 흉내 (logsink)")
		return
	}
	writeProblem(w, http.StatusServiceUnavailable, ingestapi.ProblemBackpressure,
		"수집 경로가 지금 받을 수 없다", "실패 흉내 (logsink)")
}

// writeProblem은 application/problem+json 응답을 쓴다. typ이 비면 about:blank다.
func writeProblem(w http.ResponseWriter, status int, typ, title, detail string) {
	if typ == "" {
		typ = "about:blank"
	}
	w.Header().Set("Content-Type", ingestapi.ProblemContentType)
	w.WriteHeader(status)
	// 응답 쓰기 실패는 연결이 끊긴 것이다. 할 일이 없다.
	_ = json.NewEncoder(w).Encode(ingestapi.Problem{Type: typ, Title: title, Status: status, Detail: detail}) //nolint:errcheck // 위 주석 참고
}
