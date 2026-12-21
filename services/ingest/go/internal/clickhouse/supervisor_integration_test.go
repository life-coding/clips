//go:build integration

// ST-K4 통합 테스트: 실제 ClickHouse(clips_d) 앞에 끊을 수 있는 TCP 중계를 두고, 저장 소비자의 재시도 상한보다 오래 끊었다가
// 이어도 감독(storesup)이 런너를 다시 띄워 유실·중복 없이 따라잡는지 본다. 공유 ClickHouse를 멈추지 않는다 — 다른 흐름이 쓴다.
//
//	go test -tags integration -p 1 ./services/ingest/go/...
package clickhouse

import (
	"context"
	"io"
	"log/slog"
	"net"
	"net/url"
	"path/filepath"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	journal "github.com/life-coding/clips/journal/go"
	"github.com/life-coding/clips/journal/go/format"
	journalv1alpha1 "github.com/life-coding/clips/journal/go/gen/journalv1alpha1"
	"github.com/life-coding/clips/journal/go/store"
	"github.com/life-coding/clips/services/ingest/go/internal/storesup"
)

// cutProxy는 ClickHouse HTTP 앞의 TCP 중계다. down이면 새 연결을 바로 닫고, 내려갈 때 열린 연결도 끊는다(DB 정지 흉내).
type cutProxy struct {
	ln     net.Listener
	target string
	down   atomic.Bool
	mu     sync.Mutex
	conns  map[net.Conn]struct{}
	wg     sync.WaitGroup
}

func startCutProxy(t *testing.T, target string) *cutProxy {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	p := &cutProxy{ln: ln, target: target, conns: map[net.Conn]struct{}{}}
	p.wg.Add(1)
	go p.serve()
	t.Cleanup(func() {
		_ = ln.Close()
		p.setDown(true)
		p.wg.Wait()
	})
	return p
}

func (p *cutProxy) url() string { return "http://" + p.ln.Addr().String() }

func (p *cutProxy) serve() {
	defer p.wg.Done()
	for {
		c, err := p.ln.Accept()
		if err != nil {
			return
		}
		if p.down.Load() {
			_ = c.Close()
			continue
		}
		up, err := net.Dial("tcp", p.target)
		if err != nil {
			_ = c.Close()
			continue
		}
		p.track(c, up)
		p.wg.Add(2)
		go p.pipe(c, up)
		go p.pipe(up, c)
	}
}

func (p *cutProxy) track(cs ...net.Conn) {
	p.mu.Lock()
	defer p.mu.Unlock()
	for _, c := range cs {
		p.conns[c] = struct{}{}
	}
}

func (p *cutProxy) pipe(dst, src net.Conn) {
	defer p.wg.Done()
	_, _ = io.Copy(dst, src)
	_ = dst.Close()
	_ = src.Close()
}

func (p *cutProxy) setDown(down bool) {
	p.down.Store(down)
	if !down {
		return
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	for c := range p.conns {
		_ = c.Close()
	}
	clear(p.conns)
}

func TestSupervisorCatchesUpAfterLongStoreOutage(t *testing.T) {
	w := resetTestDatabase(t, repoRoot(t))
	target, err := url.Parse(itConfig().URL)
	if err != nil {
		t.Fatal(err)
	}
	proxy := startCutProxy(t, target.Host)

	jcfg := journal.Config{
		Root: filepath.Join(t.TempDir(), "primary"), Stream: format.StreamReceived, Mode: journal.ModeDurable,
		SegmentBytes: 1 << 20, BlockBytes: format.MinBlockBytes, MaxRecordBytes: 64 << 10,
		WriteAlignBytes: format.DefaultWriteAlignBytes, Compression: format.CompressionLZ4,
		CommitInterval: 10 * time.Millisecond, RetentionInterval: time.Hour, PollInterval: 2 * time.Millisecond,
		Logger: slog.New(slog.DiscardHandler),
	}
	jw, err := journal.OpenWriter(jcfg)
	if err != nil {
		t.Fatal(err)
	}
	defer func() {
		if cerr := jw.Close(); cerr != nil {
			t.Error(cerr)
		}
	}()
	var next int64
	appendN := func(n int) {
		t.Helper()
		for range n {
			next++
			rec := &journal.Record{EventTimeUs: baseTimeUS + next, RecvTimeUs: baseTimeUS + next, DeviceType: 1, ModuleId: 2101,
				SchemaVersion: 1, Raw: []byte("raw"),
				Fields: []*journal.Field{{FieldId: 9, Value: &journalv1alpha1.Field_Str{Str: "allow"}}}}
			if _, aerr := jw.Append(rec); aerr != nil {
				t.Fatal(aerr)
			}
		}
		if cerr := jw.Commit(); cerr != nil {
			t.Fatal(cerr)
		}
	}

	chCfg := itConfig()
	chCfg.URL = proxy.url()
	chCfg.Timeout = 2 * time.Second
	sup, err := storesup.New(storesup.Config{
		NewRunner: func() (*store.Runner, error) {
			nw, nerr := New(chCfg)
			if nerr != nil {
				return nil, nerr
			}
			// 재시도 상한을 줄여 "8분 넘는 정지"를 짧게 만든다. 감독이 없으면 이 런너는 멈춘 채로 남는다.
			return store.NewRunner(jcfg, nw, store.RunnerConfig{
				MaxRetries: 2, RetryBackoffInitial: 5 * time.Millisecond, RetryBackoffMax: 10 * time.Millisecond,
				MaxBatchWait: 20 * time.Millisecond, FlushInterval: 10 * time.Millisecond, CommitInterval: 10 * time.Millisecond,
				Logger: slog.New(slog.DiscardHandler),
			})
		},
		RestartBackoffInitial: 5 * time.Millisecond, RestartBackoffMax: 20 * time.Millisecond,
		Logger: slog.New(slog.DiscardHandler),
	})
	if err != nil {
		t.Fatal(err)
	}

	appendN(100)
	proxy.setDown(true)
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() { done <- sup.Run(ctx) }()
	waitCond(t, "런너 재기동 2회", func() bool { return sup.Restarts() >= 2 })
	appendN(100) // 정지 중에도 Journal에는 쌓인다
	proxy.setDown(false)
	appendN(50)

	waitCond(t, "따라잡기", func() bool {
		m, ok := sup.Metrics()
		return ok && m.CommittedNextOffset == 250
	})
	cancel()
	if rerr := <-done; rerr != nil {
		t.Fatalf("감독 종료: %v", rerr)
	}
	got := w.query(t, "SELECT count(), uniqExact(journal_offset), min(journal_offset), max(journal_offset) FROM log_traffic FORMAT TSVRaw")
	if want := "250\t250\t0\t249"; got != want {
		t.Fatalf("log_traffic (행, 고유 offset, 최소, 최대) = %q, 기대 %q — 유실 또는 중복", got, want)
	}
}

func waitCond(t *testing.T, what string, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(60 * time.Second)
	for !cond() {
		if time.Now().After(deadline) {
			t.Fatalf("%s: 60초 안에 되지 않았다", what)
		}
		time.Sleep(10 * time.Millisecond)
	}
}
