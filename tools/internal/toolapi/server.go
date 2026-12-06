// Package toolapi는 loggen serve가 여는 HTTP 서버다: /api/v1/loadgen/* (spec/openapi/loadgen.yaml)와
// 화면 정적 파일.
//
// 보안 규칙(B3 §결정 2, spec 머리 "보안"):
//   - 모든 API 요청에 Authorization: Bearer <토큰>. 루프백에서도. 상수 시간 비교.
//   - 토큰은 쿠키로 주고받지 않는다(CSRF 불성립). CORS 헤더를 내지 않는다.
//   - 인증 실패가 이어지면 출발지 주소마다 분당 10회에서 429.
//   - 요청 본문 1 MiB 상한(413).
//   - 토큰·질의 토큰은 로그·오류에 넣지 않는다.
package toolapi

import (
	"crypto/subtle"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"log/slog"
	"net"
	"net/http"
	"strings"
	"sync"
	"time"

	"github.com/life-coding/clips/tools/internal/allow"
	"github.com/life-coding/clips/tools/internal/library"
	"github.com/life-coding/clips/tools/internal/runctl"
)

// MaxBodyBytes는 요청 본문 상한이다 (spec Limits.max_body_bytes).
const MaxBodyBytes = 1 << 20

// 인증 실패 제한: 출발지마다 이 창 안에서 이 횟수를 넘으면 429.
const (
	authFailWindow = time.Minute
	authFailLimit  = 10
	maxTrackedIPs  = 4096 // 추적 표가 무한히 크지 않게(위조 출발지로 메모리를 채우는 것 방지)
)

// Problem 유형 (spec 머리 "오류").
const (
	ProblemTargetNotAllowed   = "urn:problem:loadgen.target-not-allowed"
	ProblemRunActive          = "urn:problem:loadgen.run-active"
	ProblemNoActiveRun        = "urn:problem:loadgen.no-active-run"
	ProblemTemplateInvalid    = "urn:problem:loadgen.template-invalid"
	ProblemBuiltinReadonly    = "urn:problem:loadgen.builtin-readonly"
	ProblemStorageUnavailable = "urn:problem:loadgen.storage-unavailable"
	ProblemQueryFailed        = "urn:problem:loadgen.query-failed"
	problemBadRequest         = "urn:problem:common.bad-request"
	problemUnauthorized       = "urn:problem:common.unauthorized"
	problemNotFound           = "urn:problem:common.not-found"
	problemConflict           = "urn:problem:common.conflict"
	problemTooLarge           = "urn:problem:common.payload-too-large"
	problemTooMany            = "urn:problem:common.too-many-requests"
	problemInternal           = "urn:problem:common.internal"
	problemUnprocessable      = "about:blank"
)

// QueryConfig는 저장 건수 대조의 시작 옵션이다(--query-url, --query-token-file).
type QueryConfig struct {
	BaseURL   string
	Token     string // 비밀. 기록하지 않는다
	TLSCAFile string
}

// Config는 서버 설정이다.
type Config struct {
	Token   string // 접근 토큰(비밀)
	Listen  string // 바인딩 주소(표시용)
	Remote  bool
	TLSMode string // none | provided | self_signed
	Version string
	Lib     *library.Library
	Allow   *allow.List
	Runs    *runctl.Controller
	Query   QueryConfig
	UI      fs.FS // nil이면 안내 페이지
	Log     *slog.Logger
	Now     func() time.Time
}

// Server는 HTTP 핸들러다. 스레드 안전하다.
type Server struct {
	cfg   Config
	mux   *http.ServeMux
	fails failTracker
}

// New는 서버를 만든다.
func New(cfg Config) *Server {
	if cfg.Now == nil {
		cfg.Now = time.Now
	}
	if cfg.Log == nil {
		cfg.Log = slog.New(slog.NewTextHandler(io.Discard, nil))
	}
	s := &Server{cfg: cfg, mux: http.NewServeMux(), fails: failTracker{m: map[string][]time.Time{}}}
	s.routes()
	return s
}

// ServeHTTP는 공통 머리를 붙이고 API·정적 파일로 나눈다.
func (s *Server) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	h := w.Header()
	h.Set("X-Content-Type-Options", "nosniff")
	h.Set("Referrer-Policy", "no-referrer")
	h.Set("X-Frame-Options", "DENY")
	h.Set("Content-Security-Policy", "default-src 'self'; img-src 'self' data:; style-src 'self' 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'")
	if s.cfg.TLSMode != "none" {
		h.Set("Strict-Transport-Security", "max-age=31536000")
	}
	if strings.HasPrefix(r.URL.Path, "/api/") {
		h.Set("Cache-Control", "no-store")
		if !s.authorize(w, r) {
			return
		}
		r.Body = http.MaxBytesReader(w, r.Body, MaxBodyBytes)
	}
	s.mux.ServeHTTP(w, r)
}

// authorize는 Bearer 토큰을 본다. 실패를 출발지마다 세고 넘치면 429다.
func (s *Server) authorize(w http.ResponseWriter, r *http.Request) bool {
	ip := clientIP(r)
	if s.fails.blocked(ip, s.cfg.Now()) {
		w.Header().Set("Retry-After", "60")
		writeProblem(w, http.StatusTooManyRequests, problemTooMany, "인증 실패가 너무 많다. 1분 뒤에 다시 한다", nil)
		return false
	}
	got, ok := strings.CutPrefix(r.Header.Get("Authorization"), "Bearer ")
	if !ok || subtle.ConstantTimeCompare([]byte(strings.TrimSpace(got)), []byte(s.cfg.Token)) != 1 {
		s.fails.add(ip, s.cfg.Now())
		// 무엇이 틀렸는지(토큰 값) 기록하지 않는다. 출발지만 남긴다.
		s.cfg.Log.Warn("인증 실패", "remote", ip, "path", r.URL.Path)
		w.Header().Set("WWW-Authenticate", `Bearer realm="loggen"`)
		writeProblem(w, http.StatusUnauthorized, problemUnauthorized, "접근 토큰이 없거나 틀렸다. 시작할 때 찍힌 주소(#token=…)로 들어오거나 토큰을 입력한다", nil)
		return false
	}
	return true
}

func clientIP(r *http.Request) string {
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		return r.RemoteAddr
	}
	return host
}

type failTracker struct {
	mu sync.Mutex
	m  map[string][]time.Time
}

func (f *failTracker) prune(ip string, now time.Time) []time.Time {
	list := f.m[ip]
	keep := list[:0]
	for _, t := range list {
		if now.Sub(t) < authFailWindow {
			keep = append(keep, t)
		}
	}
	if len(keep) == 0 {
		delete(f.m, ip)
		return nil
	}
	f.m[ip] = keep
	return keep
}

func (f *failTracker) blocked(ip string, now time.Time) bool {
	f.mu.Lock()
	defer f.mu.Unlock()
	return len(f.prune(ip, now)) >= authFailLimit
}

func (f *failTracker) add(ip string, now time.Time) {
	f.mu.Lock()
	defer f.mu.Unlock()
	if len(f.m) >= maxTrackedIPs {
		for k := range f.m {
			f.prune(k, now)
		}
		if len(f.m) >= maxTrackedIPs {
			return // 표가 꽉 찼다. 새 출발지는 세지 않는다(늦추기보다 메모리를 지킨다)
		}
	}
	f.m[ip] = append(f.m[ip], now)
}

// ---------------------------------------------------------------------------
// 응답 도우미

type problem struct {
	Type   string        `json:"type"`
	Title  string        `json:"title"`
	Status int           `json:"status"`
	Detail string        `json:"detail,omitempty"`
	Errors []problemItem `json:"errors,omitempty"`
}

type problemItem struct {
	Reason string `json:"reason"`
	Field  string `json:"field,omitempty"`
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	enc := json.NewEncoder(w)
	enc.SetEscapeHTML(true)
	_ = enc.Encode(v) //nolint:errcheck // 응답 쓰기 실패는 연결이 끊긴 것이다. 알릴 상대가 없다
}

func writeProblem(w http.ResponseWriter, status int, typ, detail string, items []problemItem) {
	w.Header().Set("Content-Type", "application/problem+json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(problem{Type: typ, Title: http.StatusText(status), Status: status, Detail: detail, Errors: items}) //nolint:errcheck // 위와 같다
}

// readJSON은 본문을 엄격하게 읽는다(모르는 필드 거절). 상한을 넘으면 413을 쓰고 false다.
func readJSON(w http.ResponseWriter, r *http.Request, v any) bool {
	dec := json.NewDecoder(r.Body)
	dec.DisallowUnknownFields()
	if err := dec.Decode(v); err != nil {
		var tooBig *http.MaxBytesError
		if errors.As(err, &tooBig) {
			writeProblem(w, http.StatusRequestEntityTooLarge, problemTooLarge, fmt.Sprintf("요청 본문이 %d바이트를 넘는다", MaxBodyBytes), nil)
			return false
		}
		writeProblem(w, http.StatusBadRequest, problemBadRequest, "본문을 읽지 못했다: "+sanitize(err.Error()), nil)
		return false
	}
	if dec.More() {
		writeProblem(w, http.StatusBadRequest, problemBadRequest, "JSON 값 뒤에 다른 내용이 있다", nil)
		return false
	}
	return true
}

// sanitize는 오류 문자열의 제어 문자를 지우고 길이를 줄인다(로그 위조·응답 부풀리기 방지).
func sanitize(s string) string {
	s = strings.Map(func(r rune) rune {
		if r < 0x20 || r == 0x7f {
			return ' '
		}
		return r
	}, s)
	if len(s) > 512 {
		s = s[:512]
	}
	return s
}

// ---------------------------------------------------------------------------
// 정적 화면

func (s *Server) serveUI(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet && r.Method != http.MethodHead {
		writeProblem(w, http.StatusMethodNotAllowed, problemBadRequest, "GET만 받는다", nil)
		return
	}
	if s.cfg.UI == nil {
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		_, _ = io.WriteString(w, placeholderPage) //nolint:errcheck // 위와 같다
		return
	}
	name := strings.TrimPrefix(r.URL.Path, "/")
	if name == "" || strings.Contains(name, "..") {
		name = "index.html"
	}
	if _, err := fs.Stat(s.cfg.UI, name); err != nil {
		name = "index.html" // 화면 안의 주소(SPA). 정적 파일이 아니면 index를 준다
	}
	if strings.HasPrefix(name, "assets/") {
		w.Header().Set("Cache-Control", "public, max-age=31536000, immutable") // 파일 이름에 해시가 있다
	} else {
		w.Header().Set("Cache-Control", "no-cache")
	}
	http.ServeFileFS(w, r, s.cfg.UI, name) //nolint:gosec // name은 바이너리에 넣은 정적 파일 안의 이름이다(.. 거절, 없으면 index.html)
}

const placeholderPage = `<!doctype html><html lang="ko"><meta charset="utf-8"><title>loggen</title>
<body style="font-family:system-ui;margin:3em;color:#37352f">
<h1 style="font-size:18px">화면이 이 바이너리에 들어 있지 않다</h1>
<p>tools/loggen/build.sh로 빌드하면 화면이 들어간다. API(/api/v1/loadgen/*)는 그대로 쓸 수 있다.</p>
</body></html>`
