package app

import (
	"context"
	"log/slog"
	"os"
	"testing"

	"github.com/life-coding/clips/services/forwarder/go/internal/snapshot"
	"github.com/life-coding/clips/services/forwarder/go/internal/testsink"
)

func offsetRule(id int64, stream string, enabled bool) snapshot.Rule {
	framing := "lf"
	return snapshot.Rule{
		RuleID: id, Name: "t", Enabled: enabled, Stream: stream,
		Dest:   snapshot.Dest{Host: "127.0.0.1", Port: 9, Protocol: "tcp"},
		Format: snapshot.Format{Kind: "raw"}, Framing: &framing, MaxMessageBytes: 65536,
	}
}

// TestDisabledStreamChangeRemovesOldOffset: 꺼 둔 규칙의 스트림을 바꾸면 옛 스트림의 위치 파일을 지운다(켜 둔 채 바꿀 때와 같다).
// 예전에는 옛 위치 파일이 남아, 아무도 읽지 않는 소비자가 옛 스트림의 보류를 잡았다(남은 소비자로도 보고되지 않았다).
func TestDisabledStreamChangeRemovesOldOffset(t *testing.T) {
	j := testsink.NewJournal(t)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	a := New(ctx, Options{JournalConfig: j.Config, Logger: slog.New(slog.DiscardHandler)})
	defer a.Stop()
	if res := a.Apply(&snapshot.Snapshot{Revision: 1, Rules: []snapshot.Rule{offsetRule(41, "received", true)}}); res.Rules[0].Result != "applied" {
		t.Fatalf("적용: %+v", res.Rules[0])
	}
	waitUntil(t, "위치 파일", func() bool { _, err := os.Stat(consumerFile(j, 41)); return err == nil })
	a.Apply(&snapshot.Snapshot{Revision: 2, Rules: []snapshot.Rule{offsetRule(41, "event", false)}})
	if _, err := os.Stat(consumerFile(j, 41)); !os.IsNotExist(err) {
		t.Fatalf("꺼 둔 채 스트림을 바꿨는데 옛 위치 파일이 남았다: %v", err)
	}
}

// TestFailedRuleDeletionRemovesOffset: 기동 때 컴파일에 실패한 규칙도 어느 스트림의 위치 파일을 가졌는지 기억한다. 그 규칙을
// 지우면 지난 실행이 남긴 위치 파일을 지운다. 예전에는 스트림을 모른다고 보고 지우지 않아 보류가 계속 잡혔다.
func TestFailedRuleDeletionRemovesOffset(t *testing.T) {
	j := testsink.NewJournal(t)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	log := slog.New(slog.DiscardHandler)
	a1 := New(ctx, Options{JournalConfig: j.Config, Logger: log})
	a1.Apply(&snapshot.Snapshot{Revision: 1, Rules: []snapshot.Rule{offsetRule(42, "received", true)}})
	waitUntil(t, "위치 파일", func() bool { _, err := os.Stat(consumerFile(j, 42)); return err == nil })
	a1.Stop()

	// 새 판에서 같은 규칙이 컴파일에 실패한다(다시 띄운 forwarder).
	a2 := New(ctx, Options{JournalConfig: j.Config, Logger: log})
	defer a2.Stop()
	bad := offsetRule(42, "received", true)
	bad.Scope = []byte(`{"op": "regex", "field": "user", "pattern": "a.*"}`)
	if res := a2.Apply(&snapshot.Snapshot{Revision: 2, Rules: []snapshot.Rule{bad}}); res.Rules[0].Result != "failed" {
		t.Fatalf("실패해야 한다: %+v", res.Rules[0])
	}
	a2.Apply(&snapshot.Snapshot{Revision: 3})
	if _, err := os.Stat(consumerFile(j, 42)); !os.IsNotExist(err) {
		t.Fatalf("지운 규칙의 위치 파일이 남았다: %v", err)
	}
}
