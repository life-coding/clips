package app

import (
	"bytes"
	"errors"
	"log/slog"
	"strings"
	"testing"
)

// TestSafeRunLogsPanic은 고루틴의 panic이 프로세스를 로그 없이 끝내지 않고, 스택과 함께 로그에 남은 오류가 되는지 본다.
func TestSafeRunLogsPanic(t *testing.T) {
	var buf bytes.Buffer
	log := slog.New(slog.NewJSONHandler(&buf, nil))
	err := safeRun(log, "시험", func() error { panic("boom") })
	if err == nil || !strings.Contains(err.Error(), "boom") {
		t.Fatalf("panic이 오류가 되지 않았다: %v", err)
	}
	if out := buf.String(); !strings.Contains(out, "panic으로 멈췄다") || !strings.Contains(out, "stack") {
		t.Fatalf("로그 %s", out)
	}
	want := errors.New("x")
	if got := safeRun(log, "시험", func() error { return want }); got != want {
		t.Fatalf("오류를 그대로 돌려주지 않았다: %v", got)
	}
}
