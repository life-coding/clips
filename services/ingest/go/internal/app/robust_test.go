package app

import (
	"context"
	"crypto/rand"
	"fmt"
	"net"
	"net/http"
	"testing"
	"time"

	"github.com/life-coding/clips/services/ingest/go/internal/config"
)

// TestReconcileUnderBackpressureFinishes: Journal이 가득 차 TCP 연결이 Submit에서 막혀 있어도, 설정 교체로 그 리스너를 빼면
// 닫기 시한 뒤 수신을 끊고 끝난다(다른 리스너는 그대로). 종료도 끝난다. 예전에는 교체가 ops 잠금을 쥔 채 끝없이 기다려
// 설정 따라가기와 종료가 함께 멈췄다.
func TestReconcileUnderBackpressureFinishes(t *testing.T) {
	old := reconcileCloseTimeout
	reconcileCloseTimeout = 300 * time.Millisecond
	t.Cleanup(func() { reconcileCloseTimeout = old })
	a := startApp(t, map[string]string{"data.journal.primary_max_bytes": "2MiB", "data.ingest.queue_batches": "1"}, "")

	c, err := net.Dial("tcp", a.addr("ddos-tcp"))
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	go func() {
		// 압축이 되지 않게 줄마다 난수를 붙인다(TestJournalFullBackpressure와 같은 이유).
		pad := make([]byte, 1500)
		for i := 0; i < 20000; i++ {
			_, _ = rand.Read(pad)
			if _, err := fmt.Fprintf(c, "<14>fill %d %x\n", i, pad); err != nil {
				return
			}
		}
	}()
	waitFor(t, "역압", func() bool { return a.Registry().Recv.Backpressure.Load() })

	var keep []config.Listener
	for _, ll := range a.listeners.list() {
		if ll.cfg.ID != "ddos-tcp" {
			keep = append(keep, ll.cfg)
		}
	}
	done := make(chan struct{})
	go func() {
		defer close(done)
		a.Reconcile(context.Background(), keep)
	}()
	select {
	case <-done:
	case <-time.After(15 * time.Second):
		t.Fatal("역압 중 리스너 교체가 끝나지 않는다")
	}
	if a.Addr("ddos-tcp") != nil || a.Addr("ngfw-udp") == nil {
		t.Fatal("뺀 리스너만 닫혀야 한다")
	}
	stopped := make(chan struct{})
	go func() {
		defer close(stopped)
		a.stopped = true
		_ = a.Stop(context.Background())
	}()
	select {
	case <-stopped:
	case <-time.After(15 * time.Second):
		t.Fatal("역압 중 교체 뒤 종료가 끝나지 않는다")
	}
}

// TestReprocessRejectsBrowserRequests: 재처리 명령은 server가 보낸 모양(JSON 본문, Origin 없음)만 받는다.
func TestReprocessRejectsBrowserRequests(t *testing.T) {
	a := startApp(t, nil, "")
	const body = `{"candidate_id": "0123456789abcdef0123456789abcdef", "min_revision": 0}`
	if r := a.api(http.MethodPost, reprocessPath, body, map[string]string{"Content-Type": "text/plain"}); r.status != http.StatusUnsupportedMediaType {
		t.Errorf("text/plain → %d %s", r.status, r.body)
	}
	if r := a.api(http.MethodPost, reprocessPath, body, map[string]string{"Origin": "http://example.test"}); r.status != http.StatusForbidden {
		t.Errorf("Origin → %d %s", r.status, r.body)
	}
	if r := a.api(http.MethodPost, reprocessPath, body, nil); r.status == http.StatusUnsupportedMediaType || r.status == http.StatusForbidden {
		t.Errorf("server 모양의 요청을 거절했다: %d %s", r.status, r.body)
	}
}
