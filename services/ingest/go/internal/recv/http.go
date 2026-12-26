package recv

import (
	"bytes"
	"compress/gzip"
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"mime"
	"net"
	"net/http"
	"net/netip"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"
)

// IngestPath는 원본 줄 수집 경로다 (spec/openapi/ingest.yaml).
const IngestPath = "/api/v1/ingest/raw"

const (
	contentTypeNDJSON   = "application/x-ndjson"
	contentTypeProblem  = "application/problem+json"
	problemTooLarge     = "urn:problem:data.ingest.payload-too-large"
	problemBackpressure = "urn:problem:data.ingest.backpressure"
	problemUnauthorized = "urn:problem:common.unauthorized"
	// tokenLen은 장비 토큰의 길이다(base64url 43자 = 32바이트, common.yaml deviceToken).
	tokenLen = 43
	// retryAfterSeconds는 역압 응답의 Retry-After다. Journal 보관 삭제 주기(1초)에 맞춘다.
	retryAfterSeconds = "1"
	// maxRejectionLines는 사유마다 응답에 싣는 줄 번호 수다 (IngestRejection.lines maxItems).
	maxRejectionLines = 10
	// readHeaderTimeout은 요청 머리를 다 받을 때까지의 상한이다(slowloris 방지).
	readHeaderTimeout = 10 * time.Second
	// readTimeout은 본문까지 다 받을 때까지의 상한이다. 8MiB를 느린 링크로 받아도 넉넉하다.
	readTimeout = 2 * time.Minute
)

var requestIDPattern = regexp.MustCompile(`^[A-Za-z0-9._-]{1,128}$`)

// HTTP는 HTTP 수집 API 수신기다. 장비는 장비별 토큰으로 정한다(IC-R17). TLS는 단계 2다(IC-D9).
type HTTP struct {
	ep   *Endpoint
	ln   net.Listener
	srv  *http.Server
	log  *slog.Logger
	pool sync.Pool // *requestScratch
}

type requestScratch struct {
	body    bytes.Buffer
	raw     []byte
	lineNos []int
}

// ListenHTTP는 소켓을 연다.
func ListenHTTP(ep *Endpoint, log *slog.Logger) (*HTTP, error) {
	ln, err := net.Listen("tcp", net.JoinHostPort(ep.Config.Bind, fmt.Sprint(ep.Config.Port)))
	if err != nil {
		return nil, fmt.Errorf("리스너 %s 열기: %w", ep.Config.ID, err)
	}
	ep.Metrics.Port = ln.Addr().(*net.TCPAddr).Port //nolint:errcheck // tcp 리스너의 주소는 항상 *TCPAddr이다
	h := &HTTP{ep: ep, ln: ln, log: log}
	h.pool.New = func() any { return &requestScratch{} }
	mux := http.NewServeMux()
	mux.HandleFunc(IngestPath, h.handle)
	h.srv = &http.Server{
		Handler:           mux,
		ReadHeaderTimeout: readHeaderTimeout,
		ReadTimeout:       readTimeout,
		MaxHeaderBytes:    64 << 10,
		ConnState: func(_ net.Conn, s http.ConnState) {
			switch s {
			case http.StateNew:
				ep.Metrics.Connections.Add(1)
			case http.StateClosed, http.StateHijacked:
				ep.Metrics.Connections.Add(-1)
			}
		},
	}
	return h, nil
}

// Addr는 실제로 묶인 주소다.
func (h *HTTP) Addr() net.Addr { return h.ln.Addr() }

// Serve는 Close까지 요청을 받는다. 연결 수는 리스너 전체·출발지별 상한 안에서만 받는다(넘으면 받자마자 닫고 센다) — 상한이
// 없으면 연결만 열어 둔 채로 fd를 다 써 다른 리스너까지 Accept가 실패한다.
func (h *HTTP) Serve() error {
	s := h.ep.Settings
	ln := &limitListener{Listener: h.ln, ep: h.ep, lim: newConnLimiter(s.TCPMaxConnections, s.TCPMaxConnectionsPerSource), log: h.log}
	if err := h.srv.Serve(ln); err != nil && !errors.Is(err, http.ErrServerClosed) {
		return fmt.Errorf("리스너 %s: %w", h.ep.Config.ID, err)
	}
	return nil
}

// Close는 새 요청을 막고 처리 중인 요청이 끝날 때까지(ctx까지) 기다린다. ctx가 먼저 끝나면 남은 연결을 끊는다 — 역압으로
// 막힌 요청은 연결이 끊기면 요청 ctx가 끝나 풀리고, 클라이언트는 응답을 받지 못했으니 다시 보낸다.
func (h *HTTP) Close(ctx context.Context) error {
	err := h.srv.Shutdown(ctx)
	if err != nil {
		err = errors.Join(err, h.srv.Close())
	}
	return err
}

type ingestRejection struct {
	Reason string `json:"reason"`
	Count  int    `json:"count"`
	Lines  []int  `json:"lines"`
}

type ingestResult struct {
	Accepted            int               `json:"accepted"`
	Rejected            int               `json:"rejected"`
	Rejections          []ingestRejection `json:"rejections"`
	UnprocessedFromLine *int              `json:"unprocessed_from_line,omitempty"`
}

func (h *HTTP) handle(w http.ResponseWriter, req *http.Request) {
	reqID := req.Header.Get("X-Request-Id")
	if !requestIDPattern.MatchString(reqID) {
		reqID = newRequestID()
	}
	w.Header().Set("X-Request-Id", reqID)
	if req.Method != http.MethodPost {
		w.Header().Set("Allow", http.MethodPost)
		h.problem(w, reqID, http.StatusMethodNotAllowed, "", "메서드를 받을 수 없다", "POST만 받는다")
		return
	}
	// 장비 토큰(IC-R17·D7). 줄을 하나도 받기 전에 본다. 없음·모양 틀림·맞는 장비 없음을 같은 본문으로 답한다 — 토큰이
	// 있었는지 알려 주지 않는다(ingest.yaml "장비 식별과 테넌트"). 토큰 원문은 로그·지표에 남기지 않는다.
	dev := h.ep.Live.Load().Devices.ByToken(bearerToken(req.Header.Get("Authorization")))
	if dev == nil {
		w.Header().Set("WWW-Authenticate", "Bearer")
		h.problem(w, reqID, http.StatusUnauthorized, problemUnauthorized, "인증이 없거나 유효하지 않다", "")
		return
	}
	if mt, _, err := mime.ParseMediaType(req.Header.Get("Content-Type")); err != nil || mt != contentTypeNDJSON {
		h.problem(w, reqID, http.StatusUnsupportedMediaType, "", "형식을 받을 수 없다", "Content-Type은 "+contentTypeNDJSON+"이어야 한다")
		return
	}
	enc := strings.ToLower(strings.TrimSpace(req.Header.Get("Content-Encoding")))
	if enc != "" && enc != "identity" && enc != "gzip" {
		h.problem(w, reqID, http.StatusUnsupportedMediaType, "", "형식을 받을 수 없다", "Content-Encoding은 gzip만 받는다")
		return
	}

	sc, _ := h.pool.Get().(*requestScratch) //nolint:errcheck // 풀에는 *requestScratch만 넣는다
	defer h.putScratch(sc)
	s := h.ep.Settings
	if status, detail := readBody(w, req, enc == "gzip", s.HTTPMaxRequestBytes, &sc.body); status != 0 {
		typ := ""
		if status == http.StatusRequestEntityTooLarge {
			typ = problemTooLarge
		}
		h.problem(w, reqID, status, typ, "본문을 받을 수 없다", detail)
		return
	}
	body := sc.body.Bytes()
	if n := countLines(body); n > s.HTTPMaxLines {
		h.problem(w, reqID, http.StatusRequestEntityTooLarge, problemTooLarge, "요청이 수집 상한을 넘었다",
			fmt.Sprintf("줄 수 %d이 상한 %d를 넘었다 (data.ingest.http.max_lines)", n, s.HTTPMaxLines))
		return
	}

	var addr netip.Addr
	if ap, err := netip.ParseAddrPort(req.RemoteAddr); err == nil {
		addr = ap.Addr().Unmap().WithZone("")
	}
	pipe := h.ep.Pipeline
	b := pipe.NewBatch(h.ep.Metrics)
	result := ingestResult{Rejections: []ingestRejection{}}
	sc.lineNos = sc.lineNos[:0]
	now := time.Now().UnixMicro()
	lineNo := 0
	for rest := body; len(rest) > 0; {
		var ln []byte
		if i := bytes.IndexByte(rest, '\n'); i >= 0 {
			ln, rest = rest[:i], rest[i+1:]
		} else {
			ln, rest = rest, nil
		}
		lineNo++
		ln = bytes.TrimSuffix(ln, []byte{'\r'})
		if len(bytes.TrimSpace(ln)) == 0 {
			continue // 빈 줄은 건너뛰고 세지 않는다 (ingest.yaml)
		}
		if len(ln) > s.HTTPMaxLineBytes {
			result.reject(reasonLineTooLong, lineNo)
			h.ep.Metrics.Oversize.Add(1)
			continue
		}
		var reason string
		sc.raw, reason = extractRaw(sc.raw[:0], ln)
		if reason != "" {
			result.reject(reason, lineNo)
			continue
		}
		b.AddFor(sc.raw, addr, dev.ID, now)
		sc.lineNos = append(sc.lineNos, lineNo)
		h.ep.Metrics.Events.Add(1)
		h.ep.Metrics.Bytes.Add(uint64(len(sc.raw)))
	}
	h.ep.Registry.Recv.Events.Add(uint64(b.Len()))
	h.ep.Registry.Recv.Bytes.Add(uint64(b.Bytes()))
	h.ep.Registry.Recv.Batches.Add(1)

	if b.Len() == 0 {
		pipe.Release(b)
		h.writeResult(w, &result)
		return
	}
	if err := pipe.SubmitWait(req.Context(), b); err != nil {
		// 종료 중이거나 클라이언트가 끊었다. 아무 줄도 넣지 않았다.
		w.Header().Set("Retry-After", retryAfterSeconds)
		h.problem(w, reqID, http.StatusServiceUnavailable, problemBackpressure, "수집 경로가 지금 받을 수 없다", "종료 중이다")
		return
	}
	first, aerr := b.Result()
	pipe.Release(b)
	if aerr != nil && first >= 0 {
		w.Header().Set("Retry-After", retryAfterSeconds)
		if first == 0 {
			h.problem(w, reqID, http.StatusServiceUnavailable, problemBackpressure, "수집 경로가 지금 받을 수 없다", journalDetail(aerr))
			return
		}
		from := sc.lineNos[first]
		result.Accepted = first
		result.UnprocessedFromLine = &from
		h.writeResult(w, &result)
		return
	}
	// 오류가 있어도 first < 0이면 모든 줄이 지속되었다(Commit은 실패했지만 앞 요청의 Commit이 이 배치까지 내보냈다). 받은 것으로
	// 답한다 — 다시 보내게 하면 같은 줄이 두 번 들어간다.
	result.Accepted = len(sc.lineNos)
	h.writeResult(w, &result)
}

// bearerToken은 "Bearer <base64url 43자>"에서 토큰 바이트를 꺼낸다. 모양이 다르면 nil이다(어떤 장비와도 맞지 않는다).
// 스킴 이름은 대소문자를 가리지 않는다(RFC 7235 §2.1). 할당하지 않는다.
func bearerToken(h string) []byte {
	const scheme = "bearer "
	if len(h) != len(scheme)+tokenLen || !strings.EqualFold(h[:len(scheme)], scheme) {
		return nil
	}
	tok := h[len(scheme):]
	for i := 0; i < len(tok); i++ {
		c := tok[i]
		if (c < 'A' || c > 'Z') && (c < 'a' || c > 'z') && (c < '0' || c > '9') && c != '-' && c != '_' {
			return nil
		}
	}
	return []byte(tok)
}

func journalDetail(err error) string {
	if strings.Contains(err.Error(), "공간") {
		return "Journal 공간이 없다"
	}
	return "Journal에 쓸 수 없다"
}

func (r *ingestResult) reject(reason string, line int) {
	r.Rejected++
	for i := range r.Rejections {
		if r.Rejections[i].Reason == reason {
			r.Rejections[i].Count++
			if len(r.Rejections[i].Lines) < maxRejectionLines {
				r.Rejections[i].Lines = append(r.Rejections[i].Lines, line)
			}
			return
		}
	}
	r.Rejections = append(r.Rejections, ingestRejection{Reason: reason, Count: 1, Lines: []int{line}})
}

func (h *HTTP) putScratch(sc *requestScratch) {
	// 상한 크기 본문 하나가 풀의 버퍼를 계속 키워 두지 않게 한다.
	if sc.body.Cap() > 16<<20 {
		return
	}
	sc.body.Reset()
	h.pool.Put(sc)
}

func (h *HTTP) writeResult(w http.ResponseWriter, r *ingestResult) {
	w.Header().Set("Content-Type", "application/json")
	if err := json.NewEncoder(w).Encode(r); err != nil {
		// 연결이 끊긴 것이다. 보내는 쪽이 다시 보낸다(at-least-once).
		h.log.Debug("응답 쓰기 실패", "listener", h.ep.Config.ID, "err", err)
	}
}

type problemBody struct {
	Type      string `json:"type"`
	Title     string `json:"title"`
	Status    int    `json:"status"`
	Detail    string `json:"detail,omitempty"`
	RequestID string `json:"request_id,omitempty"`
}

func (h *HTTP) problem(w http.ResponseWriter, reqID string, status int, typ, title, detail string) {
	if typ == "" {
		typ = "about:blank"
	}
	w.Header().Set("Content-Type", contentTypeProblem)
	w.WriteHeader(status)
	if err := json.NewEncoder(w).Encode(problemBody{Type: typ, Title: title, Status: status, Detail: detail, RequestID: reqID}); err != nil {
		h.log.Debug("응답 쓰기 실패", "listener", h.ep.Config.ID, "err", err)
	}
}

// readBody는 본문을 buf에 읽는다. 압축된 채로도, 푼 뒤에도 max를 적용한다 — 푸는 도중
// 넘으면 바로 멈춘다(압축 폭탄). 문제가 있으면 (HTTP 상태, 설명)을 돌려준다.
func readBody(w http.ResponseWriter, req *http.Request, gzipped bool, maxBytes int64, buf *bytes.Buffer) (int, string) {
	tooLarge := fmt.Sprintf("본문이 상한 %d바이트를 넘었다 (data.ingest.http.max_request_bytes)", maxBytes)
	var r io.Reader = http.MaxBytesReader(w, req.Body, maxBytes)
	if gzipped {
		zr, err := gzip.NewReader(r)
		if err != nil {
			var mbe *http.MaxBytesError
			if errors.As(err, &mbe) {
				return http.StatusRequestEntityTooLarge, tooLarge
			}
			return http.StatusBadRequest, "gzip 머리를 읽을 수 없다"
		}
		defer func() { _ = zr.Close() }() //nolint:errcheck // 읽기 전용이다. 오류는 Read에서 본다
		r = zr
	}
	n, err := buf.ReadFrom(io.LimitReader(r, maxBytes+1))
	if err != nil {
		var mbe *http.MaxBytesError
		if errors.As(err, &mbe) {
			return http.StatusRequestEntityTooLarge, tooLarge
		}
		return http.StatusBadRequest, "본문을 읽을 수 없다(깨진 압축 등)"
	}
	if n > maxBytes {
		return http.StatusRequestEntityTooLarge, tooLarge
	}
	return 0, ""
}

// countLines는 빈 줄이 아닌 줄 수다 (data.ingest.http.max_lines의 기준).
func countLines(body []byte) int {
	n := 0
	for rest := body; len(rest) > 0; {
		var ln []byte
		if i := bytes.IndexByte(rest, '\n'); i >= 0 {
			ln, rest = rest[:i], rest[i+1:]
		} else {
			ln, rest = rest, nil
		}
		if len(bytes.TrimSpace(ln)) > 0 {
			n++
		}
	}
	return n
}

func newRequestID() string {
	var b [16]byte
	if _, err := rand.Read(b[:]); err != nil {
		return strconv.FormatInt(time.Now().UnixNano(), 36)
	}
	return hex.EncodeToString(b[:])
}
