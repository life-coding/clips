package app

import (
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"net"
	"net/http"
	"regexp"
	"strings"
	"time"

	"github.com/life-coding/clips/services/ingest/go/internal/config"
	"github.com/life-coding/clips/services/ingest/go/internal/metrics"
)

// 리스너 조회 API (spec/openapi/ops-metrics.yaml /internal/listeners, S5: 조회만).
//
// 리스너는 server API가 PostgreSQL에 저장하고 설정 스냅샷으로만 바뀐다(docs/spec/ingest-config.md §4.5). 그래서 S4까지
// 있던 추가·삭제 경로는 없앴다 — POST·DELETE는 405다.
const (
	listenersPath = "/internal/listeners"

	problemBadRequest  = "urn:problem:common.bad-request"
	problemNotFound    = "urn:problem:common.not-found"
	problemTooLarge    = "urn:problem:common.payload-too-large"
	problemInternal    = "urn:problem:common.internal-error"
	problemUnavailable = "urn:problem:common.service-unavailable"
	problemConflict    = "urn:problem:common.conflict"
	contentTypeProblem = "application/problem+json"
)

var requestIDPattern = regexp.MustCompile(`^[A-Za-z0-9._-]{1,128}$`)

// listenerView는 응답 Listener다. 명세가 unevaluatedProperties: false라 여기 없는 칸을 더하지 않는다.
// process·instance·revision·instances는 server가 채운다(ops-metrics.yaml Listener).
type listenerView struct {
	ID              string                    `json:"id"`
	Name            string                    `json:"name"`
	Protocol        string                    `json:"protocol"`
	Bind            string                    `json:"bind"`
	Port            int                       `json:"port"`
	TLSProfile      *string                   `json:"tls_profile"`
	RecvBufferBytes *int                      `json:"recv_buffer_bytes"`
	Enabled         bool                      `json:"enabled"`
	Status          string                    `json:"status"`
	Error           *string                   `json:"error"`
	Since           *string                   `json:"since"`
	Counters        *metrics.ListenerCounters `json:"counters,omitempty"`
}

type listenerList struct {
	CollectedAt string         `json:"collected_at"`
	Status      string         `json:"status"`
	Revision    *uint64        `json:"revision"`
	Listeners   []listenerView `json:"listeners"`
}

type problemBody struct {
	Type      string `json:"type"`
	Title     string `json:"title"`
	Status    int    `json:"status"`
	Detail    string `json:"detail,omitempty"`
	RequestID string `json:"request_id,omitempty"`
}

// apiError는 problem 응답 하나다.
type apiError struct {
	status      int
	typ, detail string
}

func badRequest(format string, args ...any) *apiError {
	return &apiError{http.StatusBadRequest, problemBadRequest, fmt.Sprintf(format, args...)}
}

// mountListenerAPI는 /internal/listeners와 /internal/listeners/{id}를 mux에 단다.
func (a *App) mountListenerAPI(mux *http.ServeMux) {
	mux.HandleFunc(listenersPath, a.handleListeners)
	mux.HandleFunc(listenersPath+"/", a.handleListener)
}

func (a *App) handleListeners(w http.ResponseWriter, req *http.Request) {
	reqID := requestID(w, req)
	if req.Method != http.MethodGet {
		w.Header().Set("Allow", http.MethodGet)
		a.writeProblem(w, reqID, &apiError{http.StatusMethodNotAllowed, "about:blank",
			"조회만 받는다. 리스너는 server API(/api/v1/ops/listeners)로 바꾼다"})
		return
	}
	ls := a.listeners.list()
	rev := a.active.Load().Revision
	out := listenerList{CollectedAt: nowRFC3339(), Status: "ok", Revision: &rev, Listeners: make([]listenerView, 0, len(ls))}
	for _, ll := range ls {
		out.Listeners = append(out.Listeners, view(ll))
	}
	a.writeJSON(w, http.StatusOK, out)
}

func (a *App) handleListener(w http.ResponseWriter, req *http.Request) {
	reqID := requestID(w, req)
	if req.Method != http.MethodGet {
		w.Header().Set("Allow", http.MethodGet)
		a.writeProblem(w, reqID, &apiError{http.StatusMethodNotAllowed, "about:blank", "조회만 받는다"})
		return
	}
	id := strings.TrimPrefix(req.URL.Path, listenersPath+"/")
	// 패턴 밖의 id(빈 값, '/', 대문자 등)는 만들 수 없는 id라 "없다"와 같다.
	var ll *liveListener
	if config.ValidListenerID(id) {
		ll = a.listeners.get(id)
	}
	if ll == nil {
		a.writeProblem(w, reqID, &apiError{http.StatusNotFound, problemNotFound, "리스너가 없다"})
		return
	}
	a.writeJSON(w, http.StatusOK, view(ll))
}

// listenPort는 실제로 묶인 포트다(설정 포트 0으로 연 리스너도 맞게 비교한다).
func listenPort(ll *liveListener) int {
	switch addr := ll.addr.(type) {
	case *net.UDPAddr:
		return addr.Port
	case *net.TCPAddr:
		return addr.Port
	}
	return ll.cfg.Port
}

func view(ll *liveListener) listenerView {
	c := ll.cfg
	v := listenerView{ID: c.ID, Name: c.Name, Protocol: c.Protocol, Bind: c.Bind, Port: listenPort(ll), Enabled: true,
		Status: "listening"}
	if v.Name == "" {
		v.Name = c.ID
	}
	if ll.err != "" {
		v.Status, v.Error = "error", &ll.err
	} else {
		since := ll.since.Format(time.RFC3339Nano)
		v.Since = &since
		cnt := ll.ep.Metrics.Counters()
		v.Counters = &cnt
		// 소켓은 열렸지만 연결을 받지 못하고 있다(fd 한도 등). 수신이 멈췄으므로 error로 보인다. 다시 받으면 listening이다.
		if msg := ll.ep.AcceptError(); msg != "" {
			v.Status, v.Error = "error", &msg
		}
	}
	if v.Bind == "" && ll.addr != nil {
		// 설정에서 bind를 생략하면 모든 인터페이스에 묶인다. 실제 주소를 보여 준다.
		if host, _, err := net.SplitHostPort(ll.addr.String()); err == nil {
			v.Bind = host
		}
	}
	if c.TLSProfile != "" {
		p := c.TLSProfile
		v.TLSProfile = &p
	}
	if c.RecvBufferBytes > 0 {
		n := c.RecvBufferBytes
		v.RecvBufferBytes = &n
	}
	return v
}

// requestID는 X-Request-Id를 그대로 돌려준다(server 요청과 ingest 로그를 잇는다). 없거나 모양이
// 다르면 새로 만든다 — 로그에 임의 문자열을 그대로 찍지 않는다.
func requestID(w http.ResponseWriter, req *http.Request) string {
	id := req.Header.Get("X-Request-Id")
	if !requestIDPattern.MatchString(id) {
		var b [8]byte
		_, _ = rand.Read(b[:]) //nolint:errcheck // crypto/rand.Read는 실패하지 않는다(Go 1.24+)
		id = hex.EncodeToString(b[:])
	}
	w.Header().Set("X-Request-Id", id)
	return id
}

func (a *App) writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	if err := json.NewEncoder(w).Encode(v); err != nil {
		a.log.Debug("응답 쓰기 실패", "err", err)
	}
}

func (a *App) writeProblem(w http.ResponseWriter, reqID string, e *apiError) {
	if e.status == http.StatusRequestEntityTooLarge {
		// 남은 본문을 읽어 연결을 재사용하려 하지 않게 닫는다(상한을 넘는 본문을 끝까지 읽지 않는다).
		w.Header().Set("Connection", "close")
	}
	w.Header().Set("Content-Type", contentTypeProblem)
	w.WriteHeader(e.status)
	body := problemBody{Type: e.typ, Title: http.StatusText(e.status), Status: e.status, Detail: e.detail, RequestID: reqID}
	if err := json.NewEncoder(w).Encode(body); err != nil {
		a.log.Debug("응답 쓰기 실패", "err", err)
	}
}

func nowRFC3339() string { return time.Now().UTC().Format(time.RFC3339Nano) }
