package runctl

// B6: 시나리오 counters — 카운터 줄은 이벤트와 따로 세고(totals에 섞이지 않는다), 과거 구간이면 구간 전부를 보낸다.

import (
	"context"
	"testing"
	"time"

	"github.com/life-coding/clips/tools/internal/allow"
	"github.com/life-coding/clips/tools/internal/library"
	"github.com/life-coding/clips/tools/internal/opsapi"
	"github.com/life-coding/clips/tools/internal/scenario"
	"github.com/life-coding/clips/tools/internal/store"
)

func TestCountersBackfillRun(t *testing.T) {
	counter, port := startSink(t, opsapi.ProtocolTCP)
	st, err := store.Open(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	lib, err := library.Load("", st)
	if err != nil {
		t.Skipf("내장 원천을 찾지 못했다: %v", err)
	}
	seed, count, zones, interval := uint64(3), int64(500), 2, 10
	s := &scenario.Scenario{FormatVersion: 1, Name: "counters", Seed: &seed,
		Targets:   []scenario.TargetEntry{{Def: &scenario.Target{Name: "sink", Protocol: "tcp", Host: "127.0.0.1", Port: port}}},
		Mix:       []scenario.MixEntry{{Template: "user:t", Weight: 1}},
		Rate:      scenario.RatePlan{Mode: scenario.RateConstant, EPS: 2000},
		Stop:      &scenario.StopCondition{Count: &count},
		TimeRange: &scenario.TimeRange{Start: "2026-12-10T00:00:00Z", End: "2026-12-10T00:10:00Z"},
		Counters: &scenario.CounterPlan{Modules: []string{"bridgePort", "Attack_Start", "Attack_End"}, Zones: &zones,
			IntervalSeconds: &interval, Attacks: &scenario.AttackPlan{EverySeconds: 120}},
	}
	al, _ := allow.Parse("")
	p, v := scenario.Build(context.Background(), s, scenario.Env{Resolver: memResolver{testTemplate()}, Allow: al, Counters: lib})
	if !v.OK {
		t.Fatalf("점검 실패: %+v", v.Errors)
	}
	if v.CounterLinesPerTick == nil || *v.CounterLinesPerTick < 3 {
		t.Fatalf("구간당 줄 수 %v", v.CounterLinesPerTick)
	}
	c := New(Options{Store: st, Version: "test"})
	if _, startErr := c.Start(p); startErr != nil {
		t.Fatal(startErr)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	rec, err := c.Wait(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if rec.Error != nil {
		t.Fatalf("오류: %s", *rec.Error)
	}
	if deref(rec.Totals.SentEvents) != count {
		t.Fatalf("이벤트 %d, 기대 %d — 카운터 줄이 이벤트 수에 섞이면 안 된다", deref(rec.Totals.SentEvents), count)
	}
	cs := rec.Counters
	if cs == nil || cs.Ticks != 60 || cs.SentLines < 60*3 || cs.SendErrors != 0 || cs.AttacksStarted < 1 {
		t.Fatalf("카운터 %+v (10분 ÷ 10초 = 60구간, 공격 ≥ 1)", cs)
	}
	if cs.LastTickAt == nil || *cs.LastTickAt != "2026-12-10T00:10:00Z" || cs.Target == nil || *cs.Target != "sink" {
		t.Fatalf("마지막 구간·대상 %+v", cs)
	}
	if rec.Scenario.Counters == nil {
		t.Fatal("기록의 시나리오에 counters가 남아야 다시 돌릴 수 있다")
	}
	deadline := time.Now().Add(3 * time.Second)
	for counter.Snapshot().Frames < count+cs.SentLines && time.Now().Before(deadline) {
		time.Sleep(50 * time.Millisecond)
	}
	if got := counter.Snapshot().Frames; got != count+cs.SentLines {
		t.Fatalf("수신 %d != 이벤트 %d + 카운터 %d", got, count, cs.SentLines)
	}
}

func TestCountersStopWithRealtimeRun(t *testing.T) {
	_, port := startSink(t, opsapi.ProtocolTCP)
	st, err := store.Open(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	lib, err := library.Load("", st)
	if err != nil {
		t.Skipf("내장 원천을 찾지 못했다: %v", err)
	}
	seed, dur, interval := uint64(4), int64(3), 1
	s := &scenario.Scenario{FormatVersion: 1, Name: "rt", Seed: &seed,
		Targets:  []scenario.TargetEntry{{Def: &scenario.Target{Name: "sink", Protocol: "tcp", Host: "127.0.0.1", Port: port}}},
		Mix:      []scenario.MixEntry{{Template: "user:t", Weight: 1}},
		Rate:     scenario.RatePlan{Mode: scenario.RateConstant, EPS: 100},
		Stop:     &scenario.StopCondition{DurationSeconds: &dur},
		Counters: &scenario.CounterPlan{Modules: []string{"stat_interface"}, IntervalSeconds: &interval},
	}
	al, _ := allow.Parse("")
	p, v := scenario.Build(context.Background(), s, scenario.Env{Resolver: memResolver{testTemplate()}, Allow: al, Counters: lib})
	if !v.OK {
		t.Fatalf("점검 실패: %+v", v.Errors)
	}
	c := New(Options{Store: st})
	if _, startErr := c.Start(p); startErr != nil {
		t.Fatal(startErr)
	}
	time.Sleep(1500 * time.Millisecond)
	if st := c.Status(0); st.Counters == nil {
		t.Fatal("실행 중 상태에 counters가 없다")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	rec, err := c.Wait(ctx)
	if err != nil {
		t.Fatal(err)
	}
	// 3초 실행, 1초 구간: 벽시계 경계에 맞춰 2~4구간. 실행이 끝나면 카운터도 멈춘다.
	if rec.Counters == nil || rec.Counters.Ticks < 2 || rec.Counters.Ticks > 4 || rec.Counters.AttacksStarted != 0 {
		t.Fatalf("카운터 %+v", rec.Counters)
	}
}
