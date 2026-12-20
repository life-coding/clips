// 제어 API. PoC 콘솔(흐름 J)이 화면에서 부하를 걸기 위한 것이다.
//
// 형식은 spec/openapi/ops-metrics.yaml의 /api/v1/ops/loadgen을 그대로 쓴다.
// **인증이 없는 개발용 API이므로 루프백에만 바인딩한다** (B1 §제어 API,
// docs/coding-rules.md §3).
package loadgen

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/http"
	"strings"
	"time"

	"github.com/life-coding/clips/tools/internal/gen"
	"github.com/life-coding/clips/tools/internal/logschema"
	"github.com/life-coding/clips/tools/internal/opsapi"
	"github.com/life-coding/clips/tools/internal/send"
)

// ControlPath는 제어 API의 경로다. 명세의 경로를 그대로 쓴다.
const ControlPath = "/api/v1/ops/loadgen"

// 요청 본문 상한. 명령은 수백 바이트면 충분하다. 상한을 두지 않으면 아무나
// 메모리를 늘릴 수 있다 (docs/coding-rules.md §3.1 자원 고갈).
const maxControlBodyBytes = 64 << 10

// controlShutdownTimeout은 Close에서 요청이 끝나길 기다리는 시간이다.
const controlShutdownTimeout = 2 * time.Second

// ControlServer는 Runner를 HTTP로 조작한다.
//
// 모든 핸들러는 Runner의 스레드 안전한 메서드만 쓴다.
type ControlServer struct {
	runner *Runner
	reg    *logschema.Registry
	// base는 start/update에서 모듈·EPS만 바꿔 쓸 바탕 설정이다. CLI가 준
	// 전송 대상·분포를 제어 API가 다시 만들지 않기 위해 보관한다.
	base Config

	srv  *http.Server
	ln   net.Listener
	errc chan error
}

// NewControlServer는 제어 서버를 만든다.
//
// addr는 루프백 주소여야 한다. base.APIModules가 비어 있으면(= 숫자 코드가
// 없는 모듈이 섞여 있으면) 오류다 — 명세의 LoadgenModule.module_id가
// integer이므로 그런 구성은 API로 표현할 수 없다.
func NewControlServer(runner *Runner, reg *logschema.Registry, base Config, addr string) (*ControlServer, error) {
	if err := checkLoopback(addr); err != nil {
		return nil, err
	}
	if len(base.APIModules) == 0 {
		return nil, fmt.Errorf(
			"제어 API로 표현할 수 없는 모듈 구성이다. " +
				"spec/openapi/ops-metrics.yaml의 LoadgenModule.module_id는 integer인데 " +
				"log-schema.json의 moduleId가 숫자가 아닌 모듈(예: Aips_Event의 \"event\")이 섞여 있다. " +
				"숫자 코드가 있는 모듈만 쓰거나 --control-addr 없이 실행한다")
	}
	cs := &ControlServer{runner: runner, reg: reg, base: base, errc: make(chan error, 1)}

	mux := http.NewServeMux()
	mux.HandleFunc(ControlPath, cs.handle)
	cs.srv = &http.Server{
		Handler:           mux,
		ReadHeaderTimeout: 5 * time.Second, // Slowloris 방지
	}
	return cs, nil
}

// checkLoopback은 바인드 주소가 루프백인지 본다.
//
// 이 API에는 인증이 없다. 외부 인터페이스에 열리면 누구나 장비에 부하를
// 쏠 수 있다 (docs/coding-rules.md §3).
func checkLoopback(addr string) error {
	host, _, err := net.SplitHostPort(addr)
	if err != nil {
		return fmt.Errorf("제어 주소 %q를 host:port로 읽을 수 없다: %w", addr, err)
	}
	if host == "localhost" {
		return nil
	}
	ip := net.ParseIP(host)
	if ip == nil {
		return fmt.Errorf("제어 주소의 호스트 %q를 IP로 읽을 수 없다. 127.0.0.1을 쓴다", host)
	}
	if !ip.IsLoopback() {
		return fmt.Errorf("제어 API는 루프백에만 열 수 있다: %q는 루프백이 아니다", host)
	}
	return nil
}

// Addr는 실제로 바인드된 주소다. Listen 뒤에만 유효하다.
func (cs *ControlServer) Addr() string {
	if cs.ln == nil {
		return ""
	}
	return cs.ln.Addr().String()
}

// Listen은 주소를 잡는다. Serve보다 먼저 부른다(테스트가 포트 0을 쓴다).
func (cs *ControlServer) Listen(addr string) error {
	ln, err := net.Listen("tcp", addr)
	if err != nil {
		return fmt.Errorf("제어 API %s 바인드: %w", addr, err)
	}
	cs.ln = ln
	return nil
}

// Serve는 제어 API를 돌린다. Close가 부를 때까지 goroutine 하나를 쓴다.
func (cs *ControlServer) Serve() {
	go func() {
		err := cs.srv.Serve(cs.ln)
		if errors.Is(err, http.ErrServerClosed) {
			err = nil
		}
		cs.errc <- err
	}()
}

// Close는 제어 API를 멈춘다. Serve가 돌려준 오류를 돌려준다.
func (cs *ControlServer) Close() error {
	ctx, cancel := context.WithTimeout(context.Background(), controlShutdownTimeout)
	defer cancel()
	if err := cs.srv.Shutdown(ctx); err != nil {
		return fmt.Errorf("제어 API 종료: %w", err)
	}
	return <-cs.errc
}

func (cs *ControlServer) handle(w http.ResponseWriter, req *http.Request) {
	requestID := req.Header.Get("X-Request-Id")
	if requestID == "" {
		requestID = newRequestID()
	}
	w.Header().Set("X-Request-Id", requestID)

	switch req.Method {
	case http.MethodGet:
		writeJSON(w, http.StatusOK, cs.runner.Snapshot().LoadgenState())
	case http.MethodPut:
		cs.handlePut(w, req, requestID)
	default:
		w.Header().Set("Allow", "GET, PUT")
		writeProblem(w, requestID, http.StatusMethodNotAllowed, opsapi.ProblemBlank,
			"지원하지 않는 메서드다", req.Method)
	}
}

func (cs *ControlServer) handlePut(w http.ResponseWriter, req *http.Request, requestID string) {
	var cmd opsapi.Command
	dec := json.NewDecoder(http.MaxBytesReader(w, req.Body, maxControlBodyBytes))
	// 명세의 LoadgenCommand는 additionalProperties: false다. 모르는 필드를
	// 조용히 버리면 오타가 그대로 묻힌다.
	dec.DisallowUnknownFields()
	if err := dec.Decode(&cmd); err != nil {
		writeProblem(w, requestID, http.StatusBadRequest, opsapi.ProblemBadRequest,
			"요청 본문을 읽을 수 없다", err.Error())
		return
	}

	switch cmd.Action {
	case opsapi.ActionStop:
		// 멱등: 멈춰 있어도 200이다.
		if err := cs.runner.Stop(req.Context()); err != nil {
			writeProblem(w, requestID, http.StatusInternalServerError, opsapi.ProblemBlank,
				"정지에 실패했다", err.Error())
			return
		}
	case opsapi.ActionUpdate:
		if err := cs.update(req.Context(), cmd); err != nil {
			writeCommandError(w, requestID, err)
			return
		}
	case opsapi.ActionStart:
		if err := cs.start(req.Context(), cmd); err != nil {
			writeCommandError(w, requestID, err)
			return
		}
	default:
		writeProblem(w, requestID, http.StatusBadRequest, opsapi.ProblemBadRequest,
			"action은 start, update, stop 중 하나여야 한다", string(cmd.Action))
		return
	}
	writeJSON(w, http.StatusOK, cs.runner.Snapshot().LoadgenState())
}

// errBadRequest / errUnprocessable은 HTTP 상태를 고르기 위한 표식이다.
var (
	errBadRequest    = errors.New("요청이 명세와 다르다")
	errUnprocessable = errors.New("요청을 처리할 수 없다")
)

func writeCommandError(w http.ResponseWriter, requestID string, err error) {
	switch {
	case errors.Is(err, errBadRequest):
		writeProblem(w, requestID, http.StatusBadRequest, opsapi.ProblemBadRequest,
			"부하 생성 명령을 받아들일 수 없다", err.Error())
	default:
		// 422에는 공통 문제 유형 등록부에 맞는 URN이 없다. about:blank를 쓴다
		// (spec/openapi/common.yaml §1: 모르는 type은 status로 판단한다).
		writeProblem(w, requestID, http.StatusUnprocessableEntity, opsapi.ProblemBlank,
			"부하 생성을 시작할 수 없다", err.Error())
	}
}

// start는 start 명령을 처리한다. 이미 돌고 있으면 update와 같다(명세의 표).
func (cs *ControlServer) start(ctx context.Context, cmd opsapi.Command) error {
	if cs.runner.Running() {
		return cs.update(ctx, cmd)
	}
	cfg, err := cs.configFrom(cmd)
	if err != nil {
		return err
	}
	// 실행 수명은 제어 서버가 아니라 프로세스 수명이다. 요청 ctx를 쓰면
	// 응답을 돌려주는 순간 생성이 멈춘다.
	if err := cs.runner.Start(context.WithoutCancel(ctx), cfg); err != nil {
		return fmt.Errorf("%w: %s", errUnprocessable, err)
	}
	return nil
}

// update는 돌고 있는 생성기의 목표 EPS를 바꾼다.
//
// 모듈 구성 변경은 생성기를 다시 만들어야 하므로 정지 후 시작으로 처리한다.
func (cs *ControlServer) update(ctx context.Context, cmd opsapi.Command) error {
	if !cs.runner.Running() {
		return fmt.Errorf("%w: 생성 중이 아니다. start를 쓴다", errBadRequest)
	}
	if len(cmd.Modules) > 0 || cmd.Target != nil {
		// 모듈 구성이나 대상이 바뀌면 생성 계획과 소켓이 달라진다. 정지하고
		// 새 설정으로 다시 시작한다. 누적 카운터는 새 실행 기준으로 초기화된다
		// (명세의 generated_events_total: "이번 실행에서 보낸 누적 건수").
		cfg, err := cs.configFrom(cmd)
		if err != nil {
			return err
		}
		if err := cs.runner.Stop(ctx); err != nil {
			return fmt.Errorf("%w: 정지 실패: %s", errUnprocessable, err)
		}
		if err := cs.runner.Start(context.WithoutCancel(ctx), cfg); err != nil {
			return fmt.Errorf("%w: %s", errUnprocessable, err)
		}
		return nil
	}
	if cmd.TargetEPS == nil {
		return fmt.Errorf("%w: update에는 target_eps나 modules가 필요하다", errBadRequest)
	}
	if err := cs.runner.SetTargetEPS(*cmd.TargetEPS); err != nil {
		return fmt.Errorf("%w: %s", errBadRequest, err)
	}
	return nil
}

// configFrom은 명령을 실행 설정으로 바꾼다.
//
// 바탕은 CLI가 준 base다. 명령에 있는 것만 덮어쓴다(명세의 start:
// "modules를 생략하면 직전 구성을 쓴다").
func (cs *ControlServer) configFrom(cmd opsapi.Command) (Config, error) {
	cfg := cs.base
	cfg.Unlimited = false
	cfg.Count = 0 // 제어 API에는 총 건수 개념이 없다. duration_seconds만 있다

	if cmd.TargetEPS != nil {
		if *cmd.TargetEPS < 0 {
			return cfg, fmt.Errorf("%w: target_eps는 0 이상이어야 한다", errBadRequest)
		}
		cfg.TargetEPS = *cmd.TargetEPS
	}
	if cmd.DurationSeconds != nil {
		if *cmd.DurationSeconds < 1 {
			return cfg, fmt.Errorf("%w: duration_seconds는 1 이상이어야 한다", errBadRequest)
		}
		cfg.Duration = time.Duration(*cmd.DurationSeconds) * time.Second
	} else {
		cfg.Duration = 0
	}
	if cmd.Target != nil {
		target, err := targetConfig(*cmd.Target, cs.base.Target)
		if err != nil {
			return cfg, err
		}
		cfg.Target = target
	}
	if len(cmd.Modules) > 0 {
		mix, api, err := cs.resolveModules(cmd.Modules)
		if err != nil {
			return cfg, err
		}
		cfg.Mix, cfg.APIModules = mix, api
	}
	return cfg, nil
}

// maxLoadgenModules는 명세의 LoadgenCommand.modules maxItems다.
const maxLoadgenModules = 64

// resolveModules는 숫자 모듈 코드를 생성 대상으로 바꾼다.
func (cs *ControlServer) resolveModules(mods []opsapi.Module) ([]gen.ModuleWeight, []opsapi.Module, error) {
	if len(mods) > maxLoadgenModules {
		return nil, nil, fmt.Errorf("%w: modules는 %d개를 넘을 수 없다", errBadRequest, maxLoadgenModules)
	}
	mix := make([]gen.ModuleWeight, 0, len(mods))
	api := make([]opsapi.Module, 0, len(mods))
	for _, m := range mods {
		if m.Weight <= 0 {
			return nil, nil, fmt.Errorf("%w: 모듈 %d의 weight는 0보다 커야 한다", errBadRequest, m.ModuleID)
		}
		if m.DeviceType != nil {
			// 장비 종류 코드 사전의 주인은 흐름 A다(spec/journal/record.proto의
			// device_type). 아직 없으므로 값을 해석하지 않고 거절한다.
			return nil, nil, fmt.Errorf("%w: device_type 코드 사전이 아직 없다(흐름 A). 생략한다", errUnprocessable)
		}
		mod, err := cs.reg.ModuleByNumericID(m.ModuleID)
		if err != nil {
			return nil, nil, fmt.Errorf("%w: %s", errUnprocessable, err)
		}
		mix = append(mix, gen.ModuleWeight{Module: mod, Weight: m.Weight})
		api = append(api, opsapi.Module{ModuleID: m.ModuleID, Weight: m.Weight})
	}
	return mix, api, nil
}

// targetConfig는 명세의 LoadgenTarget을 전송 설정으로 바꾼다.
//
// 프로토콜별 세부 설정(TCP 프레이밍, TLS CA, HTTP 경로)은 명세에 없다.
// CLI가 준 값을 그대로 쓴다.
func targetConfig(t opsapi.Target, base send.Config) (send.Config, error) {
	out := base
	out.Host, out.Port = t.Host, t.Port
	if t.Host == "" {
		return out, fmt.Errorf("%w: target.host가 비어 있다", errBadRequest)
	}
	if t.Port < 1 || t.Port > 65535 {
		return out, fmt.Errorf("%w: target.port는 1~65535여야 한다: %d", errBadRequest, t.Port)
	}
	switch t.Protocol {
	case opsapi.ProtocolUDP:
		out.Kind = send.KindUDP
	case opsapi.ProtocolTCP:
		out.Kind = send.KindTCP
	case opsapi.ProtocolTLS:
		out.Kind = send.KindTLS
	case opsapi.ProtocolHTTP:
		out.Kind = send.KindHTTP
	default:
		return out, fmt.Errorf("%w: target.protocol은 %v 중 하나여야 한다", errBadRequest, opsapi.Protocols)
	}
	return out, nil
}

func writeJSON(w http.ResponseWriter, status int, body any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	// 여기서 쓰기 실패는 클라이언트가 끊은 경우다. 헤더를 이미 보냈으므로
	// 상태 코드를 바꿀 수도 없다.
	_ = json.NewEncoder(w).Encode(body) //nolint:errcheck // 위 주석 참고
}

func writeProblem(w http.ResponseWriter, requestID string, status int, kind, title, detail string) {
	w.Header().Set("Content-Type", "application/problem+json")
	w.WriteHeader(status)
	// writeJSON과 같은 이유로 쓰기 오류에 할 수 있는 일이 없다.
	_ = json.NewEncoder(w).Encode(opsapi.Problem{ //nolint:errcheck // 위 주석 참고
		Type:      kind,
		Title:     title,
		Status:    status,
		Detail:    sanitizeDetail(detail),
		RequestID: requestID,
	})
}

// sanitizeDetail은 오류 설명을 응답에 담기 전에 다듬는다.
//
// 요청에서 온 값이 섞일 수 있으므로 제어문자를 지우고 길이를 자른다
// (docs/coding-rules.md §3.2 로그 출력).
func sanitizeDetail(s string) string {
	const maxDetail = 512
	var b strings.Builder
	for i := 0; i < len(s) && b.Len() < maxDetail; i++ {
		c := s[i]
		if c < 0x20 || c == 0x7f {
			b.WriteByte(' ')
			continue
		}
		b.WriteByte(c)
	}
	return b.String()
}
