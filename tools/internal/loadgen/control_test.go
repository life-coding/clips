// 제어 API 테스트.
//
// 완료 기준(docs/plan/tasks/B1.md): "제어 API로 시작·정지·EPS 변경이
// 동작하고, 응답이 spec/openapi/ops-metrics.yaml과 일치한다".
//
// 필드 이름·열거값이 명세와 같은지는 opsapi/speccheck_test.go가 명세 파일과
// 직접 대조한다. 여기서는 **동작**과 **상태 전이**를 본다.
package loadgen

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"net/http"
	"testing"
	"time"

	"github.com/life-coding/clips/tools/internal/cli"
	"github.com/life-coding/clips/tools/internal/opsapi"
	"github.com/life-coding/clips/tools/internal/recv"
	"github.com/life-coding/clips/tools/internal/send"
)

// controlFixture는 제어 API 하나와 그 대상 수신기를 띄운 한 벌이다.
type controlFixture struct {
	url     string
	runner  *Runner
	counter *recv.Counter
	client  *http.Client
}

func startControl(t *testing.T) *controlFixture {
	t.Helper()
	counter, host, port := startSink(t, recv.Config{Protocol: opsapi.ProtocolUDP})

	mix := testMix(t)
	base := Config{
		Mix:        mix.Mix,
		GenOptions: probeOptions(),
		Target:     send.Config{Kind: send.KindUDP, Host: host, Port: port},
		BatchSize:  64,
		Workers:    1,
		APIModules: mix.APIModules,
	}
	runner := New()
	cs, err := NewControlServer(runner, testRegistry(t), base, "127.0.0.1:0")
	if err != nil {
		t.Fatalf("제어 서버를 만들지 못했다: %v", err)
	}
	if err := cs.Listen("127.0.0.1:0"); err != nil {
		t.Fatalf("제어 API를 바인드하지 못했다: %v", err)
	}
	cs.Serve()
	t.Cleanup(func() {
		stopCtx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		if err := runner.Stop(stopCtx); err != nil {
			t.Errorf("생성기 정지: %v", err)
		}
		if err := cs.Close(); err != nil {
			t.Errorf("제어 API 종료: %v", err)
		}
	})
	return &controlFixture{
		url:     "http://" + cs.Addr() + ControlPath,
		runner:  runner,
		counter: counter,
		client:  &http.Client{Timeout: 5 * time.Second},
	}
}

// get은 GET /api/v1/ops/loadgen을 부른다.
func (f *controlFixture) get(t *testing.T) opsapi.LoadgenState {
	t.Helper()
	req, err := http.NewRequestWithContext(context.Background(), http.MethodGet, f.url, nil)
	if err != nil {
		t.Fatalf("요청 만들기: %v", err)
	}
	status, body := f.do(t, req)
	if status != http.StatusOK {
		t.Fatalf("GET 상태가 %d다. 200을 기대했다: %s", status, body)
	}
	return decodeState(t, body)
}

// put은 PUT /api/v1/ops/loadgen을 부르고 (상태 코드, 본문)을 돌려준다.
func (f *controlFixture) put(t *testing.T, cmd opsapi.Command) (int, []byte) {
	t.Helper()
	payload, err := json.Marshal(cmd)
	if err != nil {
		t.Fatalf("명령 직렬화: %v", err)
	}
	req, err := http.NewRequestWithContext(context.Background(), http.MethodPut, f.url, bytes.NewReader(payload))
	if err != nil {
		t.Fatalf("요청 만들기: %v", err)
	}
	req.Header.Set("Content-Type", "application/json")
	return f.do(t, req)
}

func (f *controlFixture) do(t *testing.T, req *http.Request) (int, []byte) {
	t.Helper()
	resp, err := f.client.Do(req)
	if err != nil {
		t.Fatalf("%s %s: %v", req.Method, req.URL, err)
	}
	defer func() {
		if closeErr := resp.Body.Close(); closeErr != nil {
			t.Errorf("응답 본문 닫기: %v", closeErr)
		}
	}()
	body, err := io.ReadAll(resp.Body)
	if err != nil {
		t.Fatalf("응답 본문 읽기: %v", err)
	}
	// 명세가 모든 응답에 X-Request-Id를 두라고 한다 (common.yaml §4).
	if resp.Header.Get("X-Request-Id") == "" {
		t.Errorf("응답에 X-Request-Id가 없다")
	}
	return resp.StatusCode, body
}

// decodeState는 응답을 LoadgenState로 읽는다.
//
// 모르는 필드를 거절한다 — 명세에 없는 필드를 보내고 있으면 콘솔(흐름 J)이
// 생성한 타입과 어긋난다.
func decodeState(t *testing.T, body []byte) opsapi.LoadgenState {
	t.Helper()
	dec := json.NewDecoder(bytes.NewReader(body))
	dec.DisallowUnknownFields()
	var state opsapi.LoadgenState
	if err := dec.Decode(&state); err != nil {
		t.Fatalf("응답을 LoadgenState로 읽을 수 없다: %v\n본문: %s", err, body)
	}
	return state
}

// TestControlStartUpdateStop은 명세의 action 표대로 동작하는지 본다.
func TestControlStartUpdateStop(t *testing.T) {
	f := startControl(t)

	// 처음에는 멈춰 있다.
	state := f.get(t)
	if state.State != opsapi.StateStopped {
		t.Fatalf("처음 상태가 %s다. stopped를 기대했다", state.State)
	}
	if state.StartedAt != nil {
		t.Errorf("시작하지 않았는데 started_at이 %q다", *state.StartedAt)
	}
	if state.ActualEPS != nil {
		t.Errorf("멈춰 있는데 actual_eps가 %v다. null이어야 한다", *state.ActualEPS)
	}
	// 한 번도 시작하지 않았으면 목표 EPS는 **모르는** 값이다. 0은
	// "생성만 준비하고 보내지 않는다"는 뜻이라 섞이면 안 된다
	// (spec/openapi/common.yaml §6).
	if state.TargetEPS != nil {
		t.Errorf("시작하지 않았는데 target_eps가 %d다. null이어야 한다", *state.TargetEPS)
	}

	// start: 목표 EPS와 모듈 구성을 함께 준다.
	const startEPS = 300
	status, body := f.put(t, opsapi.Command{
		Action:    opsapi.ActionStart,
		TargetEPS: opsapi.Int64(startEPS),
		Modules:   []opsapi.Module{{ModuleID: 2101, Weight: 1}},
	})
	if status != http.StatusOK {
		t.Fatalf("start 상태가 %d다. 200을 기대했다: %s", status, body)
	}
	state = decodeState(t, body)
	if state.State != opsapi.StateRunning {
		t.Fatalf("start 뒤 상태가 %s다. running을 기대했다 (오류: %v)", state.State, strOr(state.Error))
	}
	if state.TargetEPS == nil || *state.TargetEPS != startEPS {
		t.Errorf("target_eps가 %v다. %d를 기대했다", state.TargetEPS, startEPS)
	}
	if len(state.Modules) != 1 || state.Modules[0].ModuleID != 2101 {
		t.Errorf("modules가 %+v다. module_id 2101 하나를 기대했다", state.Modules)
	}
	if state.StartedAt == nil {
		t.Errorf("start 뒤 started_at이 null이다")
	}

	// 돌고 있으면 start는 update와 같다(명세의 표).
	status, body = f.put(t, opsapi.Command{Action: opsapi.ActionStart, TargetEPS: opsapi.Int64(startEPS * 2)})
	if status != http.StatusOK {
		t.Fatalf("돌고 있을 때 start 상태가 %d다. 200을 기대했다: %s", status, body)
	}

	// update: 목표 EPS만 바꾼다.
	const updatedEPS = 100
	status, body = f.put(t, opsapi.Command{Action: opsapi.ActionUpdate, TargetEPS: opsapi.Int64(updatedEPS)})
	if status != http.StatusOK {
		t.Fatalf("update 상태가 %d다. 200을 기대했다: %s", status, body)
	}
	state = decodeState(t, body)
	if state.TargetEPS == nil || *state.TargetEPS != updatedEPS {
		t.Errorf("update 뒤 target_eps가 %v다. %d를 기대했다", state.TargetEPS, updatedEPS)
	}
	if state.State != opsapi.StateRunning {
		t.Errorf("update 뒤 상태가 %s다. running을 기대했다", state.State)
	}

	// 실제로 생성되고 있어야 한다.
	waitFor(t, 5*time.Second, func() bool { return f.get(t).GeneratedEventsTotal != nil && *f.get(t).GeneratedEventsTotal > 0 })

	// stop.
	status, body = f.put(t, opsapi.Command{Action: opsapi.ActionStop})
	if status != http.StatusOK {
		t.Fatalf("stop 상태가 %d다. 200을 기대했다: %s", status, body)
	}
	state = decodeState(t, body)
	if state.State != opsapi.StateStopped {
		t.Errorf("stop 뒤 상태가 %s다. stopped를 기대했다 (오류: %v)", state.State, strOr(state.Error))
	}
	if state.GeneratedEventsTotal == nil || *state.GeneratedEventsTotal == 0 {
		t.Errorf("한 건도 생성하지 않았다")
	}

	// stop은 멱등이다. 멈춰 있어도 200이다 (명세의 표).
	if status, body := f.put(t, opsapi.Command{Action: opsapi.ActionStop}); status != http.StatusOK {
		t.Errorf("두 번째 stop 상태가 %d다. 200을 기대했다: %s", status, body)
	}
}

// TestControlRejectsBadCommands는 명세와 어긋나는 명령의 상태 코드를 본다.
func TestControlRejectsBadCommands(t *testing.T) {
	f := startControl(t)

	for _, tc := range []struct {
		name string
		cmd  opsapi.Command
		want int
	}{
		{
			// 명세: update는 "멈춰 있으면 400".
			name: "멈춰 있을 때 update",
			cmd:  opsapi.Command{Action: opsapi.ActionUpdate, TargetEPS: opsapi.Int64(100)},
			want: http.StatusBadRequest,
		},
		{
			name: "모르는 action",
			cmd:  opsapi.Command{Action: "resume"},
			want: http.StatusBadRequest,
		},
		{
			name: "음수 target_eps",
			cmd:  opsapi.Command{Action: opsapi.ActionStart, TargetEPS: opsapi.Int64(-1)},
			want: http.StatusBadRequest,
		},
		{
			name: "범위를 벗어난 port",
			cmd: opsapi.Command{Action: opsapi.ActionStart, TargetEPS: opsapi.Int64(10),
				Target: &opsapi.Target{Protocol: opsapi.ProtocolUDP, Host: "127.0.0.1", Port: 0}},
			want: http.StatusBadRequest,
		},
		{
			name: "모르는 protocol",
			cmd: opsapi.Command{Action: opsapi.ActionStart, TargetEPS: opsapi.Int64(10),
				Target: &opsapi.Target{Protocol: "sctp", Host: "127.0.0.1", Port: 514}},
			want: http.StatusBadRequest,
		},
		{
			// 코드 사전이 없는 모듈은 처리할 수 없다(422).
			name: "모르는 module_id",
			cmd: opsapi.Command{Action: opsapi.ActionStart, TargetEPS: opsapi.Int64(10),
				Modules: []opsapi.Module{{ModuleID: 999999, Weight: 1}}},
			want: http.StatusUnprocessableEntity,
		},
		{
			// device_type 코드 사전의 주인은 흐름 A다. 값을 해석하지 않고 거절한다.
			name: "device_type 지정",
			cmd: opsapi.Command{Action: opsapi.ActionStart, TargetEPS: opsapi.Int64(10),
				Modules: []opsapi.Module{{ModuleID: 2101, DeviceType: opsapi.Uint32(1), Weight: 1}}},
			want: http.StatusUnprocessableEntity,
		},
		{
			name: "0 이하 weight",
			cmd: opsapi.Command{Action: opsapi.ActionStart, TargetEPS: opsapi.Int64(10),
				Modules: []opsapi.Module{{ModuleID: 2101, Weight: 0}}},
			want: http.StatusBadRequest,
		},
	} {
		t.Run(tc.name, func(t *testing.T) {
			status, body := f.put(t, tc.cmd)
			if status != tc.want {
				t.Fatalf("상태가 %d다. %d를 기대했다: %s", status, tc.want, body)
			}
			var problem opsapi.Problem
			if err := json.Unmarshal(body, &problem); err != nil {
				t.Fatalf("응답을 Problem으로 읽을 수 없다: %v\n본문: %s", err, body)
			}
			if problem.Status != tc.want {
				t.Errorf("Problem.status가 %d다. %d를 기대했다", problem.Status, tc.want)
			}
			if problem.Title == "" || problem.Type == "" {
				t.Errorf("Problem에 type이나 title이 없다: %+v", problem)
			}
			if f.runner.Running() {
				t.Errorf("거절된 명령으로 생성이 시작되었다")
			}
		})
	}
}

// TestControlRejectsUnknownFields는 오타가 묻히지 않는지 본다.
//
// 명세의 LoadgenCommand는 additionalProperties: false다. 모르는 필드를 조용히
// 버리면 콘솔이 "EPS를 바꿨다"고 믿는데 바뀌지 않은 상태가 된다.
func TestControlRejectsUnknownFields(t *testing.T) {
	f := startControl(t)
	req, err := http.NewRequestWithContext(context.Background(), http.MethodPut, f.url,
		bytes.NewReader([]byte(`{"action":"start","target_epss":100}`)))
	if err != nil {
		t.Fatalf("요청 만들기: %v", err)
	}
	status, body := f.do(t, req)
	if status != http.StatusBadRequest {
		t.Errorf("상태가 %d다. 400을 기대했다: %s", status, body)
	}
}

// TestControlRejectsOversizedBody는 본문 상한이 걸리는지 본다
// (docs/coding-rules.md §3.1 자원 고갈).
func TestControlRejectsOversizedBody(t *testing.T) {
	f := startControl(t)
	huge := make([]byte, maxControlBodyBytes+1024)
	for i := range huge {
		huge[i] = 'a'
	}
	req, err := http.NewRequestWithContext(context.Background(), http.MethodPut, f.url, bytes.NewReader(huge))
	if err != nil {
		t.Fatalf("요청 만들기: %v", err)
	}
	status, body := f.do(t, req)
	if status != http.StatusBadRequest {
		t.Errorf("상태가 %d다. 400을 기대했다: %s", status, body)
	}
}

// TestControlRejectsUnsupportedMethod는 GET·PUT 외의 메서드를 막는지 본다.
func TestControlRejectsUnsupportedMethod(t *testing.T) {
	f := startControl(t)
	req, err := http.NewRequestWithContext(context.Background(), http.MethodDelete, f.url, nil)
	if err != nil {
		t.Fatalf("요청 만들기: %v", err)
	}
	status, _ := f.do(t, req)
	if status != http.StatusMethodNotAllowed {
		t.Errorf("상태가 %d다. 405를 기대했다", status)
	}
}

// TestControlBindsLoopbackOnly는 제어 API가 외부 인터페이스에 열리지 않는지
// 본다.
//
// **이 API에는 인증이 없다.** 외부에 열리면 누구나 장비에 부하를 쏠 수 있다
// (B1 §제어 API, docs/coding-rules.md §3).
func TestControlBindsLoopbackOnly(t *testing.T) {
	mix := testMix(t)
	base := Config{Mix: mix.Mix, APIModules: mix.APIModules}
	for _, addr := range []string{
		"0.0.0.0:9900",
		":9900",
		"192.0.2.10:9900",
		"example.com:9900",
		"9900",
	} {
		if _, err := NewControlServer(New(), testRegistry(t), base, addr); err == nil {
			t.Errorf("%q로 제어 API를 열 수 있었다. 루프백만 허용해야 한다", addr)
		}
	}
	for _, addr := range []string{"127.0.0.1:0", "localhost:0", "[::1]:0"} {
		if _, err := NewControlServer(New(), testRegistry(t), base, addr); err != nil {
			t.Errorf("루프백 %q를 거절했다: %v", addr, err)
		}
	}
}

// TestControlRejectsUnrepresentableMix는 숫자 코드가 없는 모듈이 섞인 구성을
// 거절하는지 본다.
//
// 명세의 LoadgenModule.module_id는 integer다. Aips_Event의 logId는 "event"
// 이므로 이 API로 표현할 수 없다. 조용히 빠뜨리면 콘솔이 보여 주는 구성과
// 실제로 생성하는 구성이 달라진다.
func TestControlRejectsUnrepresentableMix(t *testing.T) {
	reg := testRegistry(t)
	mix, err := cli.ParseModuleMix(reg, "", "traffic_allow=50,Aips_Event=50")
	if err != nil {
		t.Fatal(err)
	}
	if mix.APIModules != nil {
		t.Fatalf("Aips_Event가 섞였는데 APIModules가 채워졌다: %+v", mix.APIModules)
	}
	base := Config{Mix: mix.Mix, APIModules: mix.APIModules}
	if _, err := NewControlServer(New(), reg, base, "127.0.0.1:0"); err == nil {
		t.Errorf("제어 API로 표현할 수 없는 구성을 받아들였다")
	}
}

// waitFor는 cond가 참이 될 때까지 기다린다. 타임아웃이면 테스트를 실패시킨다.
//
// 생성은 비동기다. "start 응답이 200이다"와 "이벤트가 나갔다" 사이에는
// 워커가 첫 배치를 만드는 시간이 있다.
func waitFor(t *testing.T, timeout time.Duration, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		if cond() {
			return
		}
		time.Sleep(20 * time.Millisecond)
	}
	t.Fatalf("%s 안에 조건이 참이 되지 않았다", timeout)
}

func strOr(p *string) string {
	if p == nil {
		return "없음"
	}
	return *p
}
