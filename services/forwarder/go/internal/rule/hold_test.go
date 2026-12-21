package rule

// 보류(FW-D1)·잃은 구간(FW-D2) 시험: 대상이 꺼진 동안 Journal이 못 보낸 구간을 지우지 않고, 돌아오면 이어 보낸다. 보류 한도를
// 넘겨 지워지면 잃은 구간을 보고하고 남은 가장 오래된 곳에서 이어 간다. 시간에 기대는 곳은 모두 상한 있는 조건 대기다.

import (
	"context"
	"log/slog"
	"testing"
	"time"

	journal "github.com/life-coding/clips/journal/go"
	"github.com/life-coding/clips/services/forwarder/go/internal/hold"
	"github.com/life-coding/clips/services/forwarder/go/internal/metrics"
	"github.com/life-coding/clips/services/forwarder/go/internal/msgfmt"
	"github.com/life-coding/clips/services/forwarder/go/internal/snapshot"
	"github.com/life-coding/clips/services/forwarder/go/internal/testsink"
)

// waitFor는 cond가 참이 될 때까지 기다린다(상한 15초 — CI -race에서도 넉넉하게).
func waitFor(t *testing.T, what string, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(15 * time.Second)
	for !cond() {
		if time.Now().After(deadline) {
			t.Fatalf("기다렸지만 오지 않았다: %s", what)
		}
		time.Sleep(20 * time.Millisecond)
	}
}

// holdJournal은 보류만이 삭제를 막는 Journal이다: 필수 소비자 없음, min_retention 1ns(곧바로 지울 수 있다).
// 그래서 RunRetention이 sealed 세그먼트를 남기면 그것은 forward-* 보류 때문이다.
func holdJournal(t *testing.T, holdMaxBytes int64) *testsink.Journal {
	t.Helper()
	return testsink.NewJournalWith(t, func(c *journal.Config) {
		c.RequiredConsumers = []string{}
		c.MinRetention = time.Nanosecond
		c.HoldMaxBytes = holdMaxBytes
		// 용량을 고정한다. 파일시스템 용량을 보면 시험 머신 디스크 사용률에 따라 강제 삭제(보류 무시)가 끼어든다.
		c.PrimaryMaxBytes = 256 << 20
	})
}

// startDown은 대상이 꺼진 포트로 규칙을 시작하고, 규칙 소비자의 offset 파일(보류 소비자 — streams.md §3.4)이 생길 때까지 기다린다.
func startDown(t *testing.T, j *testsink.Journal, id int64) (*Runner, int) {
	t.Helper()
	port, err := testsink.FreePort()
	if err != nil {
		t.Fatal(err)
	}
	r := baseRule(id, "tcp", port)
	r.Format = snapshot.Format{Kind: "raw"}
	c, err := Compile(r, msgfmt.NewTables(nil), nil)
	if err != nil {
		t.Fatal(err)
	}
	run := Start(context.Background(), c, Options{
		JournalConfig: j.Config, Logger: slog.New(slog.DiscardHandler), Hold: hold.New(j.Config),
	})
	t.Cleanup(run.Stop)
	cfg, err := j.Config("received")
	if err != nil {
		t.Fatal(err)
	}
	waitFor(t, "규칙 소비자 offset 파일", func() bool {
		_, found, err := journal.ReadConsumerOffset(cfg, snapshot.ConsumerName(id))
		return err == nil && found
	})
	return run, port
}

// appendSegments는 레코드 하나씩 담은 sealed 세그먼트 n개를 만든다. 첫 offset을 돌려준다.
func appendSegments(t *testing.T, j *testsink.Journal, n int) uint64 {
	t.Helper()
	var first uint64
	for i := range n {
		off := j.Append(t, rec(i))
		if i == 0 {
			first = off
		}
		if err := j.Writer.Rotate(); err != nil {
			t.Fatal(err)
		}
	}
	return first
}

// 대상이 꺼진 동안 보류가 못 보낸 세그먼트를 지키고(hold_ratio로 보인다), 대상이 돌아오면 빠짐없이 이어 보낸다(FW-R8·FW-D1).
// 다 보내고 확정하면 보류가 풀려 일반 삭제가 지운다.
func TestHoldResumesAfterTargetReturns(t *testing.T) {
	j := holdJournal(t, 16<<20)
	run, port := startDown(t, j, 21)
	first := appendSegments(t, j, 3)

	report, err := j.Writer.RunRetention()
	if err != nil {
		t.Fatal(err)
	}
	cfg, _ := j.Config("received")
	earliest, err := journal.EarliestOffset(cfg)
	if err != nil {
		t.Fatal(err)
	}
	if len(report.Deleted) != 0 || earliest != first {
		t.Fatalf("보류 중인 세그먼트를 지웠다: deleted=%v earliest=%d first=%d", report.Deleted, earliest, first)
	}
	var v metrics.RuleView
	waitFor(t, "hold_ratio > 0", func() bool {
		v, _ = run.View(time.Second)
		return v.HoldRatio != nil && *v.HoldRatio > 0 && *v.HoldRatio < 1
	})
	if v.State != metrics.StateReconnecting || v.DisconnectedSince == nil {
		t.Fatalf("대상이 꺼졌는데 상태가 %q, disconnected_since=%v", v.State, v.DisconnectedSince)
	}

	sink, err := testsink.StartTCPAt(port, nil, false)
	if err != nil {
		t.Fatal(err)
	}
	defer sink.Close()
	msgs := sink.WaitFor(3, 15*time.Second)
	want := map[string]bool{"line 0": true, "line 1": true, "line 2": true}
	for _, m := range msgs {
		delete(want, m)
	}
	if len(want) != 0 {
		t.Fatalf("돌아온 대상에 빠진 것이 있다: %v (받은 것 %q)", want, msgs)
	}
	v, _ = run.View(time.Second)
	if *v.GapsTotal != 0 {
		t.Fatalf("보류 한도 안인데 잃은 구간이 생겼다: %+v", v.Gaps)
	}

	// 확정이 세그먼트를 지나가면 보류가 풀린다(TCP는 다음 확정 시점 뒤라 1~2초).
	waitFor(t, "보낸 위치 확정", func() bool {
		off, _, rerr := journal.ReadConsumerOffset(cfg, snapshot.ConsumerName(21))
		return rerr == nil && off.CommittedNextOffset >= first+3
	})
	report, err = j.Writer.RunRetention()
	if err != nil {
		t.Fatal(err)
	}
	if len(report.Deleted) != 3 {
		t.Fatalf("다 보낸 세그먼트의 보류가 풀리지 않았다: %+v", report)
	}
}

// 보류 크기 한도를 넘으면 writer가 보류를 풀고 지운다. forwarder는 대상이 꺼진 동안에도 잃은 구간을 보고하고(FW-R10), 대상이
// 돌아오면 Journal의 잃은 구간 알림과 합쳐(같은 세대·from_offset) 하나로 두고 남은 가장 오래된 곳에서 이어 보낸다(FW-D2).
func TestHoldLimitExceededReportsGap(t *testing.T) {
	j := holdJournal(t, 1) // 1바이트: sealed 세그먼트 하나만 붙잡아도 한도를 넘는다
	run, port := startDown(t, j, 22)
	first := appendSegments(t, j, 3)
	j.Append(t, rec(3)) // 쓰는 중인 세그먼트의 레코드 — 지워지지 않는다

	report, err := j.Writer.RunRetention()
	if err != nil {
		t.Fatal(err)
	}
	if len(report.HoldReleased) == 0 {
		t.Fatalf("보류 한도를 넘었는데 풀지 않았다: %+v", report)
	}
	cfg, _ := j.Config("received")
	earliest, err := journal.EarliestOffset(cfg)
	if err != nil || earliest != first+3 {
		t.Fatalf("earliest=%d err=%v (first=%d)", earliest, err, first)
	}

	// 대상이 꺼진 동안: 재연결 시도마다 확정 위치가 지워졌는지 보고 잃은 구간을 보인다.
	var v metrics.RuleView
	waitFor(t, "끊긴 동안 잃은 구간 보고", func() bool {
		v, _ = run.View(time.Second)
		return *v.GapsTotal == 1
	})
	g := v.Gaps[0]
	if g.FromOffset != first || g.ToOffset != earliest || g.Records != earliest-first {
		t.Fatalf("잃은 구간: %+v", g)
	}
	// JournalGap.generation은 세대 ID를 소문자 16진수 32자로 쓴다(S29).
	gen, err := journal.ReadGeneration(cfg)
	if err != nil {
		t.Fatal(err)
	}
	if g.Generation == nil || *g.Generation != gen.String() || len(*g.Generation) != 32 {
		t.Fatalf("잃은 구간 세대: %v, 기대 %s", g.Generation, gen)
	}

	sink, err := testsink.StartTCPAt(port, nil, false)
	if err != nil {
		t.Fatal(err)
	}
	defer sink.Close()
	msgs := sink.WaitFor(1, 15*time.Second)
	if len(msgs) == 0 || msgs[0] != "line 3" {
		t.Fatalf("남은 가장 오래된 레코드부터 보내지 않았다: %q", msgs)
	}
	// Journal의 알림(to_time 포함)이 끊긴 동안의 보고와 합쳐졌다: 여전히 하나, to_time이 채워졌다.
	waitFor(t, "Journal 잃은 구간 알림과 합침", func() bool {
		v, _ = run.View(time.Second)
		return len(v.Gaps) == 1 && v.Gaps[0].ToTime != nil
	})
	if *v.GapsTotal != 1 || v.Gaps[0].FromOffset != first || v.Gaps[0].ToOffset != earliest {
		t.Fatalf("합친 잃은 구간: total=%d %+v", *v.GapsTotal, v.Gaps)
	}
	// 건너뛴 위치를 확정한다(잃은 구간을 기록한 뒤 — streams.md §3.5).
	waitFor(t, "건너뛴 위치 확정", func() bool {
		off, _, err := journal.ReadConsumerOffset(cfg, snapshot.ConsumerName(22))
		return err == nil && off.CommittedNextOffset > earliest
	})
}
