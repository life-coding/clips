package snapshot

import (
	"context"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"
)

// TestNotModifiedDoesNotBusyLoop: server가 기다리지 않고 304를 바로 돌려줘도 다음 요청까지 최소 간격을 둔다. 예전에는 쉬지 않고
// 다시 물어 server 내부 API를 바쁜 고리로 두드렸다.
func TestNotModifiedDoesNotBusyLoop(t *testing.T) {
	var polls atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == SnapshotPath {
			polls.Add(1)
			w.WriteHeader(http.StatusNotModified)
			return
		}
		w.WriteHeader(http.StatusNoContent)
	}))
	defer srv.Close()
	c := NewClient(Options{ServerURL: srv.URL, Wait: time.Second, MaxBytes: 1 << 20, Logger: slog.New(slog.DiscardHandler)})
	ctx, cancel := context.WithTimeout(context.Background(), 1500*time.Millisecond)
	defer cancel()
	c.Run(ctx)
	if n := polls.Load(); n > 3 {
		t.Fatalf("1.5초 동안 %d번 물었다(바쁜 고리)", n)
	}
}
