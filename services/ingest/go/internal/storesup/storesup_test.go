package storesup

import (
	"context"
	"errors"
	"log/slog"
	"path/filepath"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	journal "github.com/life-coding/clips/journal/go"
	"github.com/life-coding/clips/journal/go/format"
	"github.com/life-coding/clips/journal/go/store"
)

// fakeDB는 감독 테스트의 저장소다. down이면 모든 Write를 RETRY로 돌려준다(DB 정지). 런너가 바뀌어도 같은 저장소를 본다.
type fakeDB struct {
	down atomic.Bool
	mu   sync.Mutex
	rows map[uint64]int // offset → 들어간 횟수
}

func (db *fakeDB) count() (distinct, total int) {
	db.mu.Lock()
	defer db.mu.Unlock()
	for _, n := range db.rows {
		distinct++
		total += n
	}
	return distinct, total
}

// fakeWriter는 런너 하나가 쓰는 StoreWriter다. 런너마다 새로 만든다(끝난 런너가 닫는다).
type fakeWriter struct {
	db     *fakeDB
	closed atomic.Bool
}

func (w *fakeWriter) Info() store.Info {
	return store.Info{Name: "fake", Idempotent: true, MaxBatchRecords: 50, SupportedStreams: []string{format.StreamReceived}}
}

func (w *fakeWriter) Write(_ context.Context, b *store.RecordBatch) (store.WriteResult, error) {
	if w.closed.Load() {
		return store.WriteResult{}, errors.New("닫힌 writer에 썼다")
	}
	if w.db.down.Load() {
		return store.WriteResult{Status: store.WriteRetry}, errors.New("DB 정지")
	}
	w.db.mu.Lock()
	for i := range b.Records {
		w.db.rows[b.Records[i].Offset]++
	}
	w.db.mu.Unlock()
	return store.WriteResult{Status: store.WriteOK, DurableNextOffset: b.NextOffset, Written: len(b.Records)}, nil
}

func (w *fakeWriter) Flush(context.Context) (store.WriteResult, error) {
	return store.WriteResult{Status: store.WriteOK}, nil
}

func (w *fakeWriter) ApplyRetention(context.Context, time.Time) (store.RetentionResult, error) {
	return store.RetentionResult{}, nil
}

func (w *fakeWriter) Close() error { w.closed.Store(true); return nil }

func testJournal(t *testing.T) journal.Config {
	t.Helper()
	return journal.Config{
		Root:              filepath.Join(t.TempDir(), "primary"),
		Stream:            format.StreamReceived,
		Mode:              journal.ModeDurable,
		SegmentBytes:      1 << 20,
		BlockBytes:        format.MinBlockBytes,
		MaxRecordBytes:    64 << 10,
		WriteAlignBytes:   format.DefaultWriteAlignBytes,
		Compression:       format.CompressionLZ4,
		CommitInterval:    10 * time.Millisecond,
		RetentionInterval: time.Hour,
		PollInterval:      2 * time.Millisecond,
		Logger:            slog.New(slog.DiscardHandler),
	}
}

func appendN(t *testing.T, w *journal.StreamWriter, n int) {
	t.Helper()
	for range n {
		if _, err := w.Append(&journal.Record{EventTimeUs: time.Now().UnixMicro(), Raw: []byte("x")}); err != nil {
			t.Fatal(err)
		}
	}
}

// waitUntil은 cond가 참이 될 때까지 기다린다. 시간에 기대지 않고 조건을 기다리되, 영원히 막히지 않게 상한을 둔다.
func waitUntil(t *testing.T, what string, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(30 * time.Second)
	for !cond() {
		if time.Now().After(deadline) {
			t.Fatalf("%s: 30초 안에 되지 않았다", what)
		}
		time.Sleep(5 * time.Millisecond)
	}
}

// TestRestartsAfterRetryExhaustedAndCatchesUp은 ST-K4다: DB가 런너의 재시도 상한보다 오래 멈춰 런너가 멈춰도, 감독이 다시
// 띄워 DB가 돌아오면 수동 조치 없이 유실 0으로 따라잡는다. 재시도 상한을 아주 작게 줄여 "8분 넘는 정지"를 몇 ms로 만든다.
func TestRestartsAfterRetryExhaustedAndCatchesUp(t *testing.T) {
	jcfg := testJournal(t)
	jw, err := journal.OpenWriter(jcfg)
	if err != nil {
		t.Fatal(err)
	}
	defer func() {
		if cerr := jw.Close(); cerr != nil {
			t.Error(cerr)
		}
	}()
	db := &fakeDB{rows: map[uint64]int{}}
	appendN(t, jw, 120) // DB가 멈추기 전에 이미 있던 것
	db.down.Store(true)

	var opened atomic.Int32
	sup, err := New(Config{
		NewRunner: func() (*store.Runner, error) {
			opened.Add(1)
			return store.NewRunner(jcfg, &fakeWriter{db: db}, store.RunnerConfig{
				MaxRetries: 2, RetryBackoffInitial: time.Millisecond, RetryBackoffMax: 2 * time.Millisecond,
				MaxBatchWait: 5 * time.Millisecond, FlushInterval: 5 * time.Millisecond, CommitInterval: 5 * time.Millisecond,
				Logger: slog.New(slog.DiscardHandler),
			})
		},
		RestartBackoffInitial: time.Millisecond, RestartBackoffMax: 4 * time.Millisecond,
		Logger: slog.New(slog.DiscardHandler),
	})
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() { done <- sup.Run(ctx) }()

	// 런너가 재시도 상한을 넘겨 멈추고, 감독이 적어도 두 번 다시 띄울 때까지 DB를 멈춰 둔다.
	waitUntil(t, "런너 재기동 2회", func() bool { return sup.Restarts() >= 2 })
	appendN(t, jw, 80) // 정지 중에도 수신·Journal은 계속된다
	if d, _ := db.count(); d != 0 {
		t.Fatalf("DB가 멈춘 동안 %d건이 들어갔다", d)
	}
	db.down.Store(false)
	appendN(t, jw, 50) // 돌아온 뒤 들어오는 것

	waitUntil(t, "따라잡기", func() bool { d, _ := db.count(); return d == 250 })
	waitUntil(t, "커밋", func() bool {
		m, ok := sup.Metrics()
		return ok && m.CommittedNextOffset == 250
	})
	cancel()
	if err := <-done; err != nil {
		t.Fatalf("정상 종료가 오류를 돌려줬다: %v", err)
	}
	distinct, _ := db.count()
	if distinct != 250 {
		t.Fatalf("유실: 250건 중 %d건만 저장됐다", distinct)
	}
	for off := uint64(0); off < 250; off++ {
		if db.rows[off] == 0 {
			t.Fatalf("offset %d가 빠졌다", off)
		}
	}
	m, _ := sup.Metrics()
	if m.RecordsWritten < 250 {
		t.Fatalf("누적 RecordsWritten %d < 250 — 끝난 런너의 카운터를 잃었다", m.RecordsWritten)
	}
	if m.Retries == 0 {
		t.Fatal("끝난 런너들의 재시도 수가 누적되지 않았다")
	}
	if opened.Load() < 3 {
		t.Fatalf("런너를 %d번만 열었다", opened.Load())
	}
}

// TestRetriesOpenFailure는 런너 열기 자체가 실패해도 감독이 멈추지 않고 다시 연다는 것을 본다.
func TestRetriesOpenFailure(t *testing.T) {
	var calls atomic.Int32
	sup, err := New(Config{
		NewRunner: func() (*store.Runner, error) {
			calls.Add(1)
			return nil, errors.New("열기 실패")
		},
		RestartBackoffInitial: time.Millisecond, RestartBackoffMax: 2 * time.Millisecond,
		Logger: slog.New(slog.DiscardHandler),
	})
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() { done <- sup.Run(ctx) }()
	waitUntil(t, "열기 재시도", func() bool { return calls.Load() >= 3 })
	cancel()
	if err := <-done; err != nil {
		t.Fatal(err)
	}
	if _, ok := sup.Metrics(); ok {
		t.Fatal("런너가 없는데 지표가 있다")
	}
}

func TestConfigValidation(t *testing.T) {
	if _, err := New(Config{}); err == nil {
		t.Fatal("NewRunner 없는 설정을 받았다")
	}
	if _, err := New(Config{NewRunner: func() (*store.Runner, error) { return nil, nil },
		RestartBackoffInitial: time.Minute, RestartBackoffMax: time.Second}); err == nil {
		t.Fatal("처음 > 상한인 백오프를 받았다")
	}
}
