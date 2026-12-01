// 시나리오 표 밖의 런너 규칙: 계약 위반, 보관 호출, 멱등 구현의 커밋 주기, 설정 검증.
package store

import (
	"context"
	"errors"
	"sync"
	"testing"
	"time"

	"github.com/life-coding/clips/journal/go/format"
)

// funcWriter는 테스트마다 동작을 갈아 끼우는 StoreWriter다.
type funcWriter struct {
	info      Info
	write     func(*RecordBatch) (WriteResult, error)
	retention func() (RetentionResult, error)

	mu        sync.Mutex
	lastNext  uint64
	closed    bool
	retCalls  int
	flushNext uint64
}

func (w *funcWriter) Info() Info { return w.info }

func (w *funcWriter) Write(_ context.Context, b *RecordBatch) (WriteResult, error) {
	w.mu.Lock()
	w.lastNext = b.NextOffset
	w.mu.Unlock()
	if w.write != nil {
		return w.write(b)
	}
	return WriteResult{Status: WriteOK, DurableNextOffset: b.NextOffset, Written: len(b.Records)}, nil
}

func (w *funcWriter) Flush(context.Context) (WriteResult, error) {
	w.mu.Lock()
	defer w.mu.Unlock()
	return WriteResult{Status: WriteOK, DurableNextOffset: w.flushNext}, nil
}

func (w *funcWriter) ApplyRetention(context.Context, time.Time) (RetentionResult, error) {
	w.mu.Lock()
	w.retCalls++
	w.mu.Unlock()
	if w.retention != nil {
		return w.retention()
	}
	return RetentionResult{}, nil
}

func (w *funcWriter) Close() error {
	w.mu.Lock()
	defer w.mu.Unlock()
	w.closed = true
	return nil
}

func (w *funcWriter) seenNext() uint64 {
	w.mu.Lock()
	defer w.mu.Unlock()
	return w.lastNext
}

func (w *funcWriter) retentionCalls() int {
	w.mu.Lock()
	defer w.mu.Unlock()
	return w.retCalls
}

func defaultInfo() Info {
	return Info{Name: "func", MaxBatchRecords: 100, SupportedStreams: []string{format.StreamReceived}}
}

func testRunnerConfig() RunnerConfig {
	return RunnerConfig{
		MaxBatchWait:        20 * time.Millisecond,
		FlushInterval:       10 * time.Millisecond,
		RetryBackoffInitial: time.Millisecond,
		RetryBackoffMax:     2 * time.Millisecond,
		Logger:              quietLogger(),
	}
}

func waitFor(t *testing.T, what string, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(scenarioTimeout)
	for !cond() {
		if time.Now().After(deadline) {
			t.Fatalf("%s를 기다리다 시간이 다 됐다", what)
		}
		time.Sleep(2 * time.Millisecond)
	}
}

// TestDurableBeyondBatchIsContractViolation: 넘겨받지 않은 offset까지 지속됐다고 하면 멈추고
// 그 값으로 커밋하지 않는다. 앞질러 커밋하면 재시작 때 그 구간을 잃는다.
func TestDurableBeyondBatchIsContractViolation(t *testing.T) {
	root := copyFixture(t)
	jcfg := scenarioJournalConfig(root, time.Now)
	w := &funcWriter{info: defaultInfo(), write: func(b *RecordBatch) (WriteResult, error) {
		return WriteResult{Status: WriteOK, DurableNextOffset: b.NextOffset + 5}, nil
	}}
	r, err := NewRunner(jcfg, w, testRunnerConfig())
	if err != nil {
		t.Fatal(err)
	}
	err = r.Run(context.Background())
	if !errors.Is(err, ErrContractViolation) {
		t.Fatalf("Run = %v, 기대 ErrContractViolation", err)
	}
	if got := committedOnDisk(t, jcfg); got != 0 {
		t.Errorf("커밋 위치 %d, 기대 0", got)
	}
	if r.Metrics().State != StateStopped || r.Metrics().LastError == "" {
		t.Errorf("상태 %+v, 기대 stopped + LastError", r.Metrics())
	}
}

// TestUnknownStatusIsContractViolation: 0 값 Status(구현이 채우지 않음)는 재시도하지 않고 멈춘다.
func TestUnknownStatusIsContractViolation(t *testing.T) {
	jcfg := scenarioJournalConfig(copyFixture(t), time.Now)
	w := &funcWriter{info: defaultInfo(), write: func(*RecordBatch) (WriteResult, error) {
		return WriteResult{}, nil
	}}
	r, err := NewRunner(jcfg, w, testRunnerConfig())
	if err != nil {
		t.Fatal(err)
	}
	if err := r.Run(context.Background()); !errors.Is(err, ErrContractViolation) {
		t.Fatalf("Run = %v, 기대 ErrContractViolation", err)
	}
	if r.Metrics().Retries != 0 {
		t.Errorf("재시도 %d, 기대 0", r.Metrics().Retries)
	}
}

// TestRetentionIsCalledAndMoreRepeats: 주기마다 부르고, More면 주기를 기다리지 않고 다시 부르며,
// 실패해도 런너는 멈추지 않는다.
func TestRetentionIsCalledAndMoreRepeats(t *testing.T) {
	jcfg := scenarioJournalConfig(copyFixture(t), time.Now)
	var mu sync.Mutex
	call := 0
	w := &funcWriter{info: defaultInfo(), retention: func() (RetentionResult, error) {
		mu.Lock()
		defer mu.Unlock()
		call++
		switch call {
		case 1:
			return RetentionResult{DeletedRecords: 3, DeletedBytes: 30, More: true}, nil
		case 2:
			return RetentionResult{}, errors.New("가짜 보관 실패")
		default:
			return RetentionResult{DeletedRecords: 1, DeletedBytes: 10}, nil
		}
	}}
	cfg := testRunnerConfig()
	// More 뒤의 즉시 호출과 주기 호출을 구분하려고 주기를 배치 대기보다 길게 둔다.
	cfg.RetentionInterval = 60 * time.Millisecond
	r, err := NewRunner(jcfg, w, cfg)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() { done <- r.Run(ctx) }()
	waitFor(t, "보관 호출 3번", func() bool { return w.retentionCalls() >= 3 })
	cancel()
	if err := <-done; err != nil {
		t.Fatalf("Run = %v", err)
	}
	m := r.Metrics()
	if m.RetentionRuns < 3 || m.RetentionErrors != 1 || m.RetentionDeletedRecords < 4 || m.RetentionDeletedBytes < 40 {
		t.Errorf("보관 지표 %+v", m)
	}
	if m.State != StateClosed {
		t.Errorf("보관 실패가 런너를 멈췄다: %s", m.State)
	}
}

// TestIdempotentWriterCommitsOnInterval: 멱등 구현은 CommitInterval 전에는 커밋하지 않고, 종료 때 커밋한다.
func TestIdempotentWriterCommitsOnInterval(t *testing.T) {
	jcfg := scenarioJournalConfig(copyFixture(t), time.Now)
	info := defaultInfo()
	info.Idempotent = true
	w := &funcWriter{info: info}
	cfg := testRunnerConfig()
	cfg.CommitInterval = time.Hour
	r, err := NewRunner(jcfg, w, cfg)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() { done <- r.Run(ctx) }()
	waitFor(t, "끝까지 Write", func() bool { return w.seenNext() == scenarioRecordCount })
	if got := committedOnDisk(t, jcfg); got != 0 {
		t.Errorf("CommitInterval 전에 커밋했다: %d", got)
	}
	cancel()
	if err := <-done; err != nil {
		t.Fatalf("Run = %v", err)
	}
	if got := committedOnDisk(t, jcfg); got != scenarioRecordCount {
		t.Errorf("종료 커밋 %d, 기대 %d", got, scenarioRecordCount)
	}
	m := r.Metrics()
	if m.HeadNextOffset != scenarioRecordCount || m.LagRecords != 0 {
		t.Errorf("lag 지표 %+v", m)
	}
}

// TestLagMetrics: 커밋한 위치와 head로 lag을 낸다. 시간 lag은 마지막 커밋 레코드의 event_time 기준이다.
func TestLagMetrics(t *testing.T) {
	jcfg := scenarioJournalConfig(copyFixture(t), time.Now)
	cfg := testRunnerConfig()
	// 마지막 레코드(offset 11)의 event_time + 30초를 "지금"으로 둔다.
	cfg.Now = func() time.Time { return time.UnixMicro(scenarioClockUS + 11*1_000_000 + 30_000_000) }
	cfg.MaxBatchRecords = 4
	w := &funcWriter{info: defaultInfo()}
	r, err := NewRunner(jcfg, w, cfg)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() { done <- r.Run(ctx) }()
	waitFor(t, "커밋 12", func() bool { return r.Metrics().CommittedNextOffset == scenarioRecordCount })
	waitFor(t, "lag 갱신", func() bool { return r.Metrics().LagSeconds > 0 })
	cancel()
	if err := <-done; err != nil {
		t.Fatal(err)
	}
	m := r.Metrics()
	if m.LagRecords != 0 || m.HeadNextOffset != scenarioRecordCount || m.LagSeconds != 30 {
		t.Errorf("lag 지표 %+v", m)
	}
}

func TestNewRunnerValidates(t *testing.T) {
	jcfg := scenarioJournalConfig(copyFixture(t), time.Now)
	if _, err := NewRunner(jcfg, nil, RunnerConfig{}); err == nil {
		t.Error("nil writer를 받았다")
	}
	other := defaultInfo()
	other.SupportedStreams = []string{format.StreamEvent}
	if _, err := NewRunner(jcfg, &funcWriter{info: other}, RunnerConfig{}); err == nil {
		t.Error("지원하지 않는 스트림을 받았다")
	}
	zero := defaultInfo()
	zero.MaxBatchRecords = 0
	if _, err := NewRunner(jcfg, &funcWriter{info: zero}, RunnerConfig{}); !errors.Is(err, ErrContractViolation) {
		t.Errorf("MaxBatchRecords 0: %v", err)
	}
	if _, err := NewRunner(jcfg, &funcWriter{info: defaultInfo()}, RunnerConfig{MaxRetries: -1}); err == nil {
		t.Error("음수 MaxRetries를 받았다")
	}
	if _, err := NewRunner(jcfg, &funcWriter{info: defaultInfo()}, RunnerConfig{Consumer: "../x"}); err == nil {
		t.Error("경로를 벗어나는 소비자 이름을 받았다")
	}
}

func TestRunOnlyOnceAndCloseWithoutRun(t *testing.T) {
	jcfg := scenarioJournalConfig(copyFixture(t), time.Now)
	w := &funcWriter{info: defaultInfo()}
	r, err := NewRunner(jcfg, w, testRunnerConfig())
	if err != nil {
		t.Fatal(err)
	}
	if err := r.Close(); err != nil {
		t.Fatal(err)
	}
	if !w.closed {
		t.Error("Close가 writer를 닫지 않았다")
	}
	if err := r.Run(context.Background()); !errors.Is(err, ErrAlreadyRun) {
		t.Errorf("Close 뒤 Run = %v, 기대 ErrAlreadyRun", err)
	}
}

func TestBackoff(t *testing.T) {
	r := &Runner{cfg: RunnerConfig{RetryBackoffInitial: 100 * time.Millisecond, RetryBackoffMax: time.Second}}
	cases := []struct {
		attempt    int
		retryAfter time.Duration
		want       time.Duration
	}{
		{0, 0, 100 * time.Millisecond},
		{1, 0, 200 * time.Millisecond},
		{3, 0, 800 * time.Millisecond},
		{4, 0, time.Second},
		{1000, 0, time.Second}, // 오버플로 없이 상한
		{0, 500 * time.Millisecond, 500 * time.Millisecond},
		{0, time.Hour, time.Second}, // 구현이 준 값도 상한을 넘지 않는다
	}
	for _, c := range cases {
		if got := r.backoff(c.attempt, c.retryAfter); got != c.want {
			t.Errorf("backoff(%d, %s) = %s, 기대 %s", c.attempt, c.retryAfter, got, c.want)
		}
	}
}
