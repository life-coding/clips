package app

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"mime"
	"net"
	"net/http"
	"net/netip"
	"regexp"
	"strconv"
	"strings"
	"time"

	"github.com/life-coding/clips/services/ingest/go/internal/config"
	"github.com/life-coding/clips/services/ingest/go/internal/metrics"
)

// 리스너 관리 API (spec/openapi/ops-metrics.yaml /internal/listeners, 작업 S4·D2).
//
// clips-server의 /api/v1/ops/listeners*가 이 경로로 본문을 그대로 위임한다. 본문은 적대적이라고
// 본다 — 크기 상한, 모르는 칸 거절, 주소·포트·개수 검증을 소켓을 열기 전에 한다.
const (
	listenersPath = "/internal/listeners"

	// maxSpecBytes는 요청 본문 상한이다(ops-metrics.yaml POST /internal/listeners: 64 KiB).
	maxSpecBytes = 64 << 10
	// minUnprivilegedPort보다 작은 포트는 API로 열지 않는다. 설정 파일은 운영자가 쓰므로 막지 않는다
	// (syslog 514처럼 권한을 준 배포가 있다). API로 권한 있는 포트를 원격에서 열 수 없게 한다.
	minUnprivilegedPort = 1024
	// maxRecvBufferBytes는 config의 data.ingest.udp.recv_buffer_bytes 범위와 같다.
	maxRecvBufferBytes = 1 << 30
	maxBindBytes       = 64 // ListenerSpec.bind maxLength
	maxTLSProfileBytes = 64 // ListenerSpec.tls_profile maxLength
	maxFormatVersion   = 32 // ListenerSpec.format_version maxLength
	// deleteTimeout은 중지가 연결 고루틴을 기다리는 상한이다. 역압 중이면 Submit이 막혀 오래 걸릴 수 있다.
	deleteTimeout = 30 * time.Second

	problemBadRequest  = "urn:problem:common.bad-request"
	problemNotFound    = "urn:problem:common.not-found"
	problemTooLarge    = "urn:problem:common.payload-too-large"
	problemInternal    = "urn:problem:common.internal-error"
	problemUnavailable = "urn:problem:common.service-unavailable"
	problemPortInUse   = "urn:problem:data.ops.listener-port-in-use"
	problemRejected    = "urn:problem:data.ingest.listener-rejected"
	contentTypeProblem = "application/problem+json"
)

var (
	// deviceTypePattern은 ListenerSpec.device_type의 pattern이다.
	deviceTypePattern = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$`)
	requestIDPattern  = regexp.MustCompile(`^[A-Za-z0-9._-]{1,128}$`)
)

// listenerSpec은 요청 본문(ListenerSpec)이다. 포인터는 "생략·null"과 값을 가른다.
type listenerSpec struct {
	Name            *string   `json:"name"`
	Protocol        *string   `json:"protocol"`
	Bind            *string   `json:"bind"`
	Port            *int      `json:"port"`
	TLSProfile      *string   `json:"tls_profile"`
	RecvBufferBytes *int64    `json:"recv_buffer_bytes"`
	DeviceType      optString `json:"device_type"`
	FormatVersion   *string   `json:"format_version"` // null은 생략과 같다(파서가 하나면 그것)
	Enabled         *bool     `json:"enabled"`
}

// optString은 "칸 없음"과 "null"을 가른다. device_type은 없으면 422(열 수 없다)지만 null은 스키마
// 위반(type: string)이라 400이다 — ingest-java(E2)와 같은 규칙.
type optString struct {
	set, null bool
	v         string
}

// UnmarshalJSON은 칸이 있을 때만 불린다(null이면 b가 "null"이다).
func (o *optString) UnmarshalJSON(b []byte) error {
	o.set = true
	if string(b) == "null" {
		o.null = true
		return nil
	}
	return json.Unmarshal(b, &o.v)
}

// listenerView는 응답 Listener다. 명세가 unevaluatedProperties: false라 여기 없는 칸을 더하지 않는다.
// process·instance는 server가 채운다(ops-metrics.yaml Listener).
type listenerView struct {
	ID              string                   `json:"id"`
	Name            string                   `json:"name"`
	Protocol        string                   `json:"protocol"`
	Bind            string                   `json:"bind"`
	Port            int                      `json:"port"`
	TLSProfile      *string                  `json:"tls_profile"`
	RecvBufferBytes *int                     `json:"recv_buffer_bytes"`
	DeviceType      string                   `json:"device_type"`
	FormatVersion   *string                  `json:"format_version"`
	Enabled         bool                     `json:"enabled"`
	Status          string                   `json:"status"`
	Error           *string                  `json:"error"`
	Since           string                   `json:"since"`
	Counters        metrics.ListenerCounters `json:"counters"`
}

type listenerList struct {
	CollectedAt string         `json:"collected_at"`
	Status      string         `json:"status"`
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

func rejected(format string, args ...any) *apiError {
	return &apiError{http.StatusUnprocessableEntity, problemRejected, fmt.Sprintf(format, args...)}
}

func portInUse(format string, args ...any) *apiError {
	return &apiError{http.StatusConflict, problemPortInUse, fmt.Sprintf(format, args...)}
}

// mountListenerAPI는 /internal/listeners와 /internal/listeners/{id}를 mux에 단다.
func (a *App) mountListenerAPI(mux *http.ServeMux) {
	mux.HandleFunc(listenersPath, a.handleListeners)
	mux.HandleFunc(listenersPath+"/", a.handleListener)
}

func (a *App) handleListeners(w http.ResponseWriter, req *http.Request) {
	reqID := requestID(w, req)
	switch req.Method {
	case http.MethodGet:
		ls := a.listeners.list()
		out := listenerList{CollectedAt: nowRFC3339(), Status: "ok", Listeners: make([]listenerView, 0, len(ls))}
		for _, ll := range ls {
			out.Listeners = append(out.Listeners, view(ll))
		}
		a.writeJSON(w, http.StatusOK, out)
	case http.MethodPost:
		ll, aerr := a.createListener(req)
		if aerr != nil {
			a.log.Warn("리스너 추가를 거절했다", "request_id", reqID, "status", aerr.status, "detail", aerr.detail)
			a.writeProblem(w, reqID, aerr)
			return
		}
		a.log.Info("리스너 API로 리스너를 열었다", "request_id", reqID, "id", ll.cfg.ID)
		w.Header().Set("Location", listenersPath+"/"+ll.cfg.ID)
		a.writeJSON(w, http.StatusCreated, view(ll))
	default:
		w.Header().Set("Allow", "GET, POST")
		a.writeProblem(w, reqID, &apiError{http.StatusMethodNotAllowed, "about:blank", "GET·POST만 받는다"})
	}
}

func (a *App) handleListener(w http.ResponseWriter, req *http.Request) {
	reqID := requestID(w, req)
	id := strings.TrimPrefix(req.URL.Path, listenersPath+"/")
	// 패턴 밖의 id(빈 값, '/', 대문자 등)는 만들 수 없는 id라 "없다"와 같다.
	valid := config.ValidListenerID(id)
	switch req.Method {
	case http.MethodGet:
		var ll *liveListener
		if valid {
			ll = a.listeners.get(id)
		}
		if ll == nil {
			a.writeProblem(w, reqID, &apiError{http.StatusNotFound, problemNotFound, "리스너가 없다"})
			return
		}
		a.writeJSON(w, http.StatusOK, view(ll))
	case http.MethodDelete:
		if valid {
			if err := a.deleteListener(id); err != nil {
				a.log.Error("리스너 중지 중 오류", "request_id", reqID, "id", id, "err", err)
				a.writeProblem(w, reqID, &apiError{http.StatusInternalServerError, problemInternal,
					"리스너를 닫는 중 오류가 났다. 소켓은 닫았고 목록에서 뺐다"})
				return
			}
			a.log.Info("리스너 API 중지 요청을 처리했다", "request_id", reqID, "id", id)
		}
		w.WriteHeader(http.StatusNoContent) // 멱등: 없던 리스너도 204
	default:
		w.Header().Set("Allow", "GET, DELETE")
		a.writeProblem(w, reqID, &apiError{http.StatusMethodNotAllowed, "about:blank", "GET·DELETE만 받는다"})
	}
}

// createListener는 본문을 검증하고 리스너를 연다. 성공하면 바인드가 이미 끝났다(동기).
// 실패하면 아무것도 남기지 않는다 — 같은 요청을 다시 보내도 409가 되지 않는다.
func (a *App) createListener(req *http.Request) (*liveListener, *apiError) {
	spec, aerr := readSpec(req)
	if aerr != nil {
		return nil, aerr
	}
	// 검사 순서는 모양(400) → 종료 중(503) → 값(422) → 중복(409) → 상한(422) → 소켓 열기다.
	// ingest-java(E2)와 같게 해서 같은 요청에 두 구현이 같은 코드를 낸다.
	if aerr := checkShape(spec); aerr != nil {
		return nil, aerr
	}
	if a.listeners.stopping.Load() {
		return nil, shuttingDown()
	}
	l, aerr := a.toListener(spec)
	if aerr != nil {
		return nil, aerr
	}

	a.listeners.ops.Lock()
	defer a.listeners.ops.Unlock()
	if a.listeners.stopping.Load() { // 값 검사 사이에 Stop이 시작했다
		return nil, shuttingDown()
	}
	l.ID = protocolPortID(l.Protocol, l.Port)
	for _, ll := range a.listeners.list() {
		if ll.cfg.Protocol == l.Protocol && listenPort(ll) == l.Port {
			return nil, portInUse("이 프로세스에 %s/%d 리스너 %s가 이미 있다", l.Protocol, l.Port, ll.cfg.ID)
		}
		if ll.cfg.ID == l.ID {
			// 설정 파일 리스너가 다른 포트에 이 id를 쓴다. 다른 id를 지어내면 server·화면이 id로
			// 포트를 짐작하는 규칙(<protocol>-<port>)이 깨지므로 충돌로 답한다.
			return nil, portInUse("id %s를 다른 리스너(%s/%d)가 쓴다", l.ID, ll.cfg.Protocol, listenPort(ll))
		}
	}
	if n, maxN := a.listeners.count(), a.cfg.Ingest.ListenersMax; n >= maxN {
		return nil, rejected("리스너 수가 상한 %d에 닿았다 (%s)", maxN, config.KeyListenersMax)
	}
	if l.Name == "" {
		l.Name = l.ID
	}
	ll, err := a.openListener(l)
	if err != nil {
		if isAddrInUse(err) {
			return nil, portInUse("%s/%d를 OS가 이미 쓰고 있다", l.Protocol, l.Port)
		}
		a.log.Warn("리스너를 열지 못했다", "protocol", l.Protocol, "bind", l.Bind, "port", l.Port, "err", err)
		if reason := bindReason(err); reason != "" {
			return nil, rejected("%s %s: %s", l.Protocol, net.JoinHostPort(l.Bind, strconv.Itoa(l.Port)), reason)
		}
		// 권한·주소 문제로 분류하지 못한 소켓 오류는 요청이 아니라 프로세스 쪽 문제로 본다(E2와 같은 500).
		return nil, &apiError{http.StatusInternalServerError, problemInternal, "소켓을 열지 못했다"}
	}
	return ll, nil
}

// deleteListener는 리스너를 닫는다. 없으면 아무것도 하지 않는다(멱등).
func (a *App) deleteListener(id string) error {
	a.listeners.ops.Lock()
	defer a.listeners.ops.Unlock()
	ll := a.listeners.get(id)
	if ll == nil {
		return nil
	}
	// 요청 ctx를 쓰지 않는다: server가 끊어도 닫기는 끝까지 한다(반쯤 닫힌 리스너를 남기지 않는다).
	ctx, cancel := context.WithTimeout(context.Background(), deleteTimeout)
	defer cancel()
	return a.closeListener(ctx, ll)
}

// readSpec은 본문을 상한 안에서 읽고 ListenerSpec으로 해석한다.
func readSpec(req *http.Request) (*listenerSpec, *apiError) {
	tooLarge := &apiError{http.StatusRequestEntityTooLarge, problemTooLarge, fmt.Sprintf("본문이 상한 %d바이트를 넘었다", maxSpecBytes)}
	if req.ContentLength > maxSpecBytes {
		return nil, tooLarge // 읽기 전에 거절한다(common.yaml §7)
	}
	if ct := req.Header.Get("Content-Type"); ct != "" {
		mt, _, err := mime.ParseMediaType(ct)
		if err != nil || mt != "application/json" {
			return nil, badRequest("Content-Type은 application/json이어야 한다")
		}
	}
	if ce := req.Header.Get("Content-Encoding"); ce != "" && !strings.EqualFold(ce, "identity") {
		return nil, badRequest("Content-Encoding을 받지 않는다")
	}
	// 길이를 모르면(chunked) 상한 + 1바이트까지만 읽는다.
	body, err := io.ReadAll(io.LimitReader(req.Body, maxSpecBytes+1))
	if err != nil {
		return nil, badRequest("본문을 읽을 수 없다")
	}
	if len(body) > maxSpecBytes {
		return nil, tooLarge
	}
	dec := json.NewDecoder(bytes.NewReader(body))
	// 모르는 칸은 거절한다: server가 그대로 넘긴 본문의 오타(예: devicetype)를 조용히 버리면
	// 운영자가 고른 적 없는 값으로 리스너가 열린다.
	dec.DisallowUnknownFields()
	var spec listenerSpec
	if err := dec.Decode(&spec); err != nil {
		return nil, badRequest("본문이 ListenerSpec과 다르다: %s", jsonReason(err))
	}
	if dec.More() {
		return nil, badRequest("본문에 JSON 값이 둘 이상이다")
	}
	return &spec, nil
}

// jsonReason은 해석 오류를 짧게 줄인다. 본문 조각을 그대로 되돌려 주지 않는다.
func jsonReason(err error) string {
	var te *json.UnmarshalTypeError
	var se *json.SyntaxError
	switch {
	case errors.As(err, &te):
		return te.Field + "의 타입이 다르다"
	case errors.As(err, &se):
		return fmt.Sprintf("%d바이트째 JSON 문법 오류", se.Offset)
	case strings.HasPrefix(err.Error(), "json: unknown field "):
		return "모르는 칸이 있다"
	case errors.Is(err, io.EOF):
		return "본문이 비었다"
	}
	return "JSON이 아니다"
}

// shuttingDown은 종료 중 추가 요청의 응답이다. 열 수 없는 리스너(422)가 아니라 잠시 뒤에도 안 되는 상태라
// ingest-java(E2)와 같은 503이다.
func shuttingDown() *apiError {
	return &apiError{http.StatusServiceUnavailable, problemUnavailable, "프로세스가 종료 중이다"}
}

// checkShape는 본문이 ListenerSpec 스키마와 맞는지 본다(400).
func checkShape(s *listenerSpec) *apiError {
	if s.Protocol == nil {
		return badRequest("protocol이 필요하다")
	}
	switch *s.Protocol {
	case "udp", "tcp", "http", "tls":
	default:
		return badRequest("protocol은 udp·tcp·tls·http 중 하나다")
	}
	if s.Port == nil {
		return badRequest("port가 필요하다")
	}
	if *s.Port < 1 || *s.Port > 65535 {
		return badRequest("port는 1~65535다")
	}
	if s.Name != nil && len(*s.Name) > config.MaxListenerNameBytes {
		return badRequest("name은 %d바이트 이하다", config.MaxListenerNameBytes)
	}
	if s.Bind != nil && len(*s.Bind) > maxBindBytes {
		return badRequest("bind는 %d바이트 이하다", maxBindBytes)
	}
	if s.TLSProfile != nil && len(*s.TLSProfile) > maxTLSProfileBytes {
		return badRequest("tls_profile은 %d바이트 이하다", maxTLSProfileBytes)
	}
	if s.RecvBufferBytes != nil && *s.RecvBufferBytes < 0 {
		return badRequest("recv_buffer_bytes는 0 이상이다")
	}
	if s.DeviceType.null {
		return badRequest("device_type은 문자열이다(null 불가)")
	}
	if s.DeviceType.set && !deviceTypePattern.MatchString(s.DeviceType.v) {
		return badRequest("device_type은 %s이어야 한다", deviceTypePattern)
	}
	if s.FormatVersion != nil && len(*s.FormatVersion) > maxFormatVersion {
		return badRequest("format_version은 %d바이트 이하다", maxFormatVersion)
	}
	if s.Enabled != nil && !*s.Enabled {
		// 리스너 API는 열린 리스너만 만든다. 꺼진 리스너를 목록에 두면 "실패한 요청은 흔적을 남기지
		// 않는다"와 포트 중복 판정이 흐려진다(ingest-java E2와 같은 400).
		return badRequest("enabled=false로는 추가하지 않는다. 리스너 API는 열린 리스너만 만든다")
	}
	return nil
}

// toListener는 모양 검사(checkShape)를 지난 ListenerSpec을 설정 모양으로 바꾼다. 열 수 없는 값이면 422.
func (a *App) toListener(s *listenerSpec) (config.Listener, *apiError) {
	var l config.Listener
	// --- 422: 모양은 맞지만 이 프로세스가 열 수 없다 ---
	if *s.Protocol == "tls" {
		return l, rejected("tls는 v0에서 지원하지 않는다")
	}
	if s.TLSProfile != nil {
		return l, rejected("tls_profile은 v0에서 지원하지 않는다(아는 프로파일이 없다)")
	}
	if *s.Port < minUnprivilegedPort {
		return l, rejected("특권 포트(%d 미만)는 리스너 API로 열지 않는다", minUnprivilegedPort)
	}
	bind := "0.0.0.0" // ListenerSpec.bind 기본값
	if s.Bind != nil {
		// IP 리터럴만 받는다: 호스트 이름은 DNS 조회를 부르고, 조회 결과에 따라 바인드 대상이 바뀐다.
		ip, err := netip.ParseAddr(*s.Bind)
		if err != nil {
			return l, rejected("bind는 IP 주소여야 한다(호스트 이름을 받지 않는다)")
		}
		bind = ip.String()
	}
	if s.RecvBufferBytes != nil && *s.RecvBufferBytes > maxRecvBufferBytes {
		return l, rejected("recv_buffer_bytes는 %d 이하다", maxRecvBufferBytes)
	}
	if !s.DeviceType.set {
		return l, rejected("device_type이 필요하다(파서를 고르는 값이다)")
	}
	code, ok := a.catalog.DeviceTypeCode(s.DeviceType.v)
	if !ok {
		return l, rejected("장비 종류 사전에 없는 device_type이다")
	}
	formatVersion := ""
	if s.FormatVersion != nil {
		formatVersion = *s.FormatVersion
	}
	if _, err := a.catalog.ParserFor(code, formatVersion); err != nil {
		return l, rejected("파서를 하나로 고를 수 없다: %v", err)
	}

	l = config.Listener{
		Protocol: *s.Protocol, Bind: bind, Port: *s.Port,
		DeviceType: s.DeviceType.v, FormatVersion: formatVersion,
	}
	if s.Name != nil {
		l.Name = *s.Name
	}
	if s.RecvBufferBytes != nil {
		l.RecvBufferBytes = int(*s.RecvBufferBytes)
	}
	return l, nil
}

// protocolPortID는 API 리스너의 id다(권고 형식 <protocol>-<port>, 예: udp-5514).
func protocolPortID(protocol string, port int) string { return protocol + "-" + strconv.Itoa(port) }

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
	v := listenerView{
		ID: c.ID, Name: c.Name, Protocol: c.Protocol, Bind: c.Bind, Port: listenPort(ll),
		DeviceType: c.DeviceType, Enabled: true, Status: "listening",
		Since: ll.since.Format(time.RFC3339Nano), Counters: ll.ep.Metrics.Counters(),
	}
	if v.Name == "" {
		v.Name = c.ID
	}
	if v.Bind == "" {
		// 설정 파일에서 bind를 생략하면 모든 인터페이스에 묶인다. 실제 주소를 보여 준다.
		if host, _, err := net.SplitHostPort(ll.addr.String()); err == nil {
			v.Bind = host
		}
	}
	if c.FormatVersion != "" {
		fv := c.FormatVersion
		v.FormatVersion = &fv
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
