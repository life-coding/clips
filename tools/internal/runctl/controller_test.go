package runctl

import (
	"context"
	"net"
	"strconv"
	"testing"
	"time"

	"github.com/life-coding/clips/tools/internal/allow"
	"github.com/life-coding/clips/tools/internal/opsapi"
	"github.com/life-coding/clips/tools/internal/recv"
	"github.com/life-coding/clips/tools/internal/scenario"
	"github.com/life-coding/clips/tools/internal/store"
	"github.com/life-coding/clips/tools/internal/tmpl"
)

func startSink(t *testing.T, proto opsapi.Protocol) (*recv.Counter, int) {
	t.Helper()
	counter := recv.NewCounter()
	srv, err := recv.NewServer(recv.Config{Protocol: proto, Bind: "127.0.0.1:0", Framing: recv.FramingAuto}, counter)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	if err := srv.Start(ctx); err != nil {
		cancel()
		t.Fatal(err)
	}
	t.Cleanup(func() { cancel(); _ = srv.Close() })
	_, p, _ := net.SplitHostPort(srv.Addr())
	port, _ := strconv.Atoi(p)
	return counter, port
}

type memResolver struct{ t *tmpl.Template }

func (m memResolver) Target(string) (*scenario.Target, bool) { return nil, false }
func (m memResolver) Template(ref string) (*tmpl.Template, bool) {
	if ref == m.t.ID {
		return m.t, true
	}
	return nil, false
}

func testTemplate() *tmpl.Template {
	return &tmpl.Template{ID: "user:t", Name: "t", ModuleID: tmpl.Ptr(int64(7)), Format: tmpl.LineFormat{Kind: tmpl.FormatKV},
		Fields: []tmpl.Field{
			{Name: "src", Generator: tmpl.Generator{Kind: tmpl.KindIP, IP: &tmpl.GenIP{}}},
			{Name: "n", Generator: tmpl.Generator{Kind: tmpl.KindSequence, Sequence: &tmpl.GenSequence{}}},
		}}
}

func build(t *testing.T, s *scenario.Scenario) *scenario.Plan {
	t.Helper()
	al, _ := allow.Parse("")
	p, v := scenario.Build(context.Background(), s, scenario.Env{Resolver: memResolver{testTemplate()}, Allow: al})
	if !v.OK {
		t.Fatalf("점검 실패: %+v", v.Errors)
	}
	return p
}

// 단계 부하: 단계가 자동으로 넘어가고 단계별 결과·모듈별 수·기록이 남는다.
func TestStepsRoundTrip(t *testing.T) {
	counter, port := startSink(t, opsapi.ProtocolTCP)
	st, err := store.Open(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	seed := uint64(5)
	s := &scenario.Scenario{FormatVersion: 1, Name: "steps", Seed: &seed,
		Targets: []scenario.TargetEntry{{Def: &scenario.Target{Name: "sink", Protocol: "tcp", Host: "127.0.0.1", Port: port}}},
		Mix:     []scenario.MixEntry{{Template: "user:t", Weight: 1}},
		Rate:    scenario.RatePlan{Mode: scenario.RateSteps, Steps: []scenario.Step{{EPS: 500, DurationSeconds: 2}, {EPS: 1500, DurationSeconds: 2}}},
	}
	c := New(Options{Store: st, Version: "test"})
	if _, startErr := c.Start(build(t, s)); startErr != nil {
		t.Fatal(startErr)
	}
	if _, againErr := c.Start(build(t, s)); againErr != ErrRunActive {
		t.Fatalf("두 번째 시작: %v", againErr)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	rec, err := c.Wait(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if rec.Summary.State != EndFinished || rec.Error != nil {
		t.Fatalf("끝 상태 %s, 오류 %v", rec.Summary.State, rec.Error)
	}
	if len(rec.Steps) != 2 {
		t.Fatalf("단계 결과 %d개", len(rec.Steps))
	}
	sent := deref(rec.Totals.SentEvents)
	if sent < 3000 || sent > 4700 {
		t.Fatalf("보낸 수 %d (약 500×2 + 1500×2 = 4000)", sent)
	}
	if a, b := deref(rec.Steps[0].SentEvents), deref(rec.Steps[1].SentEvents); b < 2*a {
		t.Fatalf("둘째 단계(%d)가 첫 단계(%d)의 2배를 넘지 않는다", b, a)
	}
	if len(rec.Modules) != 1 || deref(rec.Modules[0].SentEvents) != sent {
		t.Fatalf("모듈별 수 %+v != 보낸 수 %d", rec.Modules, sent)
	}
	time.Sleep(200 * time.Millisecond)
	if got := counter.Snapshot().Frames; got != sent {
		t.Fatalf("수신 %d != 보낸 %d (TCP 유실 0이어야 한다)", got, sent)
	}
	var saved RunRecord
	if err := st.Get(store.KindRuns, rec.Summary.RunID, &saved); err != nil {
		t.Fatalf("기록 저장: %v", err)
	}
	if saved.Seed != 5 || len(saved.Scenario.Targets) != 1 || len(saved.Scenario.Templates) != 0 && saved.Scenario.Templates[0].ID != "user:t" {
		t.Fatalf("기록의 시나리오가 다시 돌릴 수 있는 모양이 아니다: %+v", saved.Scenario)
	}
}

// 건수로 끝나는 실행과 UDP 대상, 대상 둘로 나누기.
func TestCountSplitAcrossTargets(t *testing.T) {
	_, p1 := startSink(t, opsapi.ProtocolUDP)
	c2, p2 := startSink(t, opsapi.ProtocolTCP)
	count := int64(3000)
	s := &scenario.Scenario{FormatVersion: 1, Name: "count",
		Targets: []scenario.TargetEntry{
			{Def: &scenario.Target{Name: "u", Protocol: "udp", Host: "127.0.0.1", Port: p1, Weight: 1}},
			{Def: &scenario.Target{Name: "t", Protocol: "tcp", Host: "127.0.0.1", Port: p2, Weight: 2}},
		},
		Mix:  []scenario.MixEntry{{Template: "user:t", Weight: 1}},
		Rate: scenario.RatePlan{Mode: scenario.RateConstant, EPS: 20000},
		Stop: &scenario.StopCondition{Count: &count},
	}
	c := New(Options{})
	if _, err := c.Start(build(t, s)); err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	rec, err := c.Wait(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if got := deref(rec.Totals.SentEvents); got != count {
		t.Fatalf("보낸 수 %d != %d", got, count)
	}
	if got := deref(rec.Targets[1].SentEvents); got != 2000 {
		t.Fatalf("TCP 대상 몫 %d != 2000", got)
	}
	time.Sleep(200 * time.Millisecond)
	if got := c2.Snapshot().Frames; got != 2000 {
		t.Fatalf("TCP 수신 %d", got)
	}
	if rec.Targets[0].ConnState != ConnNA {
		t.Fatalf("UDP 연결 상태 %s", rec.Targets[0].ConnState)
	}
}

// 정지 요청과 constant EPS 바꾸기.
func TestStopAndSetRate(t *testing.T) {
	_, port := startSink(t, opsapi.ProtocolTCP)
	s := &scenario.Scenario{FormatVersion: 1, Name: "stop",
		Targets: []scenario.TargetEntry{{Def: &scenario.Target{Name: "sink", Protocol: "tcp", Host: "127.0.0.1", Port: port}}},
		Mix:     []scenario.MixEntry{{Template: "user:t", Weight: 1}},
		Rate:    scenario.RatePlan{Mode: scenario.RateConstant, EPS: 1000},
	}
	c := New(Options{})
	if _, err := c.SetRate(10); err != ErrNoActiveRun {
		t.Fatalf("멈춘 상태의 SetRate: %v", err)
	}
	if _, err := c.Start(build(t, s)); err != nil {
		t.Fatal(err)
	}
	time.Sleep(1500 * time.Millisecond)
	st, err := c.SetRate(2000)
	if err != nil || deref(st.TargetEPS) != 2000 {
		t.Fatalf("SetRate: %v %+v", err, st)
	}
	if got := c.Status(0); got.State != StateRunning || len(got.Samples) == 0 || got.Targets[0].ConnState != ConnConnected {
		t.Fatalf("상태 %+v", got)
	}
	c.Stop()
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	rec, err := c.Wait(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if rec.Summary.State != EndStopped || len(rec.RateChanges) != 1 {
		t.Fatalf("기록 %+v", rec.Summary)
	}
}
