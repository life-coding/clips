// Package storesup은 저장 소비자 런너(journal/go/store.Runner)가 멈추면 다시 띄우는 감독이다(ST-K4, D7 할 일 1).
//
// 런너는 같은 호출을 재시도 상한(기본 20번, 약 8분)까지 다시 준 뒤 **멈추고 다시 서지 않는다**(store-writer.md §5). 그 뒤로는
// ingest를 재기동해야 저장이 이어졌다(docs/spec/mvp-gap/a-datapath.md ST-K4). 감독은 멈춘 런너를 버리고 새 런너를 열어
// 커밋된 offset부터 다시 읽게 한다 — 런너가 offset을 지속된 위치까지만 커밋하므로(store-writer.md §5) 다시 띄워도
// 빠지는 구간이 없고, 겹치는 구간은 StoreWriter의 멱등성(§4)이 거른다.
package storesup

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"runtime/debug"
	"sync"
	"sync/atomic"
	"time"

	"github.com/life-coding/clips/journal/go/store"
)

// 다시 띄우기 전 기다림의 기본값.
const (
	// DefaultRestartBackoffInitial은 첫 재기동 전 기다림이다. 런너는 이미 재시도 상한까지 기다린 뒤 멈췄으므로 바로 다시
	// 붙어 봐도 된다. 다만 런너를 여는 것 자체가 실패하는 경우(Journal 오류) 로그가 쏟아지지 않게 0으로 두지 않는다.
	DefaultRestartBackoffInitial = time.Second
	// DefaultRestartBackoffMax는 기다림의 상한이다. 런너 안의 재시도 백오프 상한(store.DefaultRetryBackoffMax 30초)의
	// 두 배로 둔다 — DB가 돌아온 뒤 따라잡기 시작이 1분 넘게 늦지 않게 한다.
	DefaultRestartBackoffMax = time.Minute
)

// NewRunnerFunc는 새 런너를 연다. 부를 때마다 **새 StoreWriter**로 만든다 — 끝난 런너가 자기 writer를 닫는다
// (store.Runner.Run 계약). 실패하면 감독이 기다렸다 다시 부른다.
type NewRunnerFunc func() (*store.Runner, error)

// Config는 감독 설정이다. 0 값인 기간은 위 기본값을 받는다.
type Config struct {
	NewRunner             NewRunnerFunc
	RestartBackoffInitial time.Duration
	RestartBackoffMax     time.Duration
	Logger                *slog.Logger
}

// Supervisor는 런너 하나를 감독한다.
//
// # 동시성
//
// Run은 goroutine 하나에서 한 번 부른다. Metrics·Restarts·Current는 어느 goroutine에서 불러도 된다.
type Supervisor struct {
	cfg Config
	log *slog.Logger

	current  atomic.Pointer[store.Runner]
	restarts atomic.Uint64

	// mu는 base를 지킨다. base는 끝난 런너들의 누적 카운터다 — 런너의 카운터는 Run 이후 누적이라 새 런너에서 0부터
	// 다시 센다. 지표(stages[].events_total 등)가 뒤로 가지 않게 끝난 런너의 몫을 더해 둔다.
	mu   sync.Mutex
	base store.RunnerMetrics
	// retired는 카운터를 base에 더한 마지막 런너다. current가 이것이면 그 카운터를 두 번 세지 않는다.
	retired *store.Runner
}

// New는 감독을 만든다. 런너는 Run이 연다.
func New(cfg Config) (*Supervisor, error) {
	if cfg.NewRunner == nil {
		return nil, errors.New("storesup: NewRunner가 nil이다")
	}
	if cfg.RestartBackoffInitial == 0 {
		cfg.RestartBackoffInitial = DefaultRestartBackoffInitial
	}
	if cfg.RestartBackoffMax == 0 {
		cfg.RestartBackoffMax = DefaultRestartBackoffMax
	}
	if cfg.RestartBackoffInitial < 0 || cfg.RestartBackoffMax < cfg.RestartBackoffInitial {
		return nil, fmt.Errorf("storesup: 재기동 백오프가 잘못됐다 (처음 %s, 상한 %s)", cfg.RestartBackoffInitial, cfg.RestartBackoffMax)
	}
	if cfg.Logger == nil {
		cfg.Logger = slog.Default()
	}
	return &Supervisor{cfg: cfg, log: cfg.Logger}, nil
}

// Run은 ctx가 끝날 때까지 런너를 띄우고, 멈추면 기다렸다 다시 띄운다.
//
// 반환: ctx가 끝나 마지막 런너가 정리한 결과다(store.Runner.Run의 종료 정리 오류, 대개 nil). 그 전에 멈춘 런너의 오류는
// 로그로만 남긴다 — 저장이 멈춘 것은 지표(Metrics().State)로 보인다.
func (s *Supervisor) Run(ctx context.Context) error {
	wait := s.cfg.RestartBackoffInitial
	for {
		r, err := s.cfg.NewRunner()
		if err != nil {
			s.log.Error("store 소비자를 열지 못했다. 기다렸다 다시 연다", "err", err, "wait", wait)
		} else {
			s.current.Store(r)
			started := time.Now()
			err = runSafely(ctx, s.log, r)
			s.retire(r)
			if ctx.Err() != nil {
				return err
			}
			// 오래 정상으로 돌다 멈췄으면 새 장애다. 기다림을 처음부터 센다.
			if time.Since(started) > s.cfg.RestartBackoffMax {
				wait = s.cfg.RestartBackoffInitial
			}
			s.log.Error("store 소비자가 멈췄다. 커밋된 offset부터 다시 띄운다 — 그동안 Journal에는 계속 쌓인다",
				"err", err, "wait", wait)
		}
		if ctx.Err() != nil {
			return nil
		}
		t := time.NewTimer(wait)
		select {
		case <-ctx.Done():
			t.Stop()
			return nil
		case <-t.C:
		}
		s.restarts.Add(1)
		wait = min(wait*2, s.cfg.RestartBackoffMax)
	}
}

// runSafely는 런너의 panic을 오류로 바꾼다. panic 하나로 감독까지 멈추면 저장이 다시 서지 않는다.
func runSafely(ctx context.Context, log *slog.Logger, r *store.Runner) (err error) {
	defer func() {
		if p := recover(); p != nil {
			err = fmt.Errorf("store 소비자 panic: %v", p)
			log.Error("store 소비자가 panic으로 멈췄다", "panic", fmt.Sprint(p), "stack", string(debug.Stack()))
		}
	}()
	return r.Run(ctx)
}

// retire는 끝난 런너의 누적 카운터를 base에 더한다. current는 그대로 둔다 — 다음 런너가 뜰 때까지 멈춘 상태(State,
// LastError)가 지표에 보여야 한다.
func (s *Supervisor) retire(r *store.Runner) {
	m := r.Metrics()
	s.mu.Lock()
	defer s.mu.Unlock()
	addCounters(&s.base, &m)
	s.retired = r
}

// Restarts는 멈춘 런너를 다시 띄운(또는 열기를 다시 시도한) 횟수다.
func (s *Supervisor) Restarts() uint64 { return s.restarts.Load() }

// Current는 지금(또는 마지막) 런너다. 아직 하나도 못 열었으면 nil이다.
func (s *Supervisor) Current() *store.Runner { return s.current.Load() }

// Metrics는 지금 런너의 지표에 끝난 런너들의 누적 카운터를 더한 것이다. 아직 런너가 없으면 ok=false.
// 상태·위치·적체 값은 지금 런너의 것이다.
func (s *Supervisor) Metrics() (store.RunnerMetrics, bool) {
	r := s.current.Load()
	if r == nil {
		return store.RunnerMetrics{}, false
	}
	m := r.Metrics()
	s.mu.Lock()
	defer s.mu.Unlock()
	// 끝난 런너는 retire로 이미 base에 들어갔다. 다음 런너가 뜨기 전 그 런너의 카운터를 두 번 세지 않는다.
	if r == s.retired {
		zeroCounters(&m)
	}
	addCounters(&m, &s.base)
	return m, true
}

// addCounters는 누적 카운터를 dst에 더한다. 상태·위치·순간값(WriteEPS, LastBatchRecords, Lag)은 건드리지 않는다.
func addCounters(dst, src *store.RunnerMetrics) {
	dst.RecordsRead += src.RecordsRead
	dst.RecordsSkipped += src.RecordsSkipped
	dst.RecordsWritten += src.RecordsWritten
	dst.RecordsRejected += src.RecordsRejected
	dst.DecodeErrors += src.DecodeErrors
	dst.ExpandMalformed += src.ExpandMalformed
	dst.Batches += src.Batches
	dst.Retries += src.Retries
	dst.Flushes += src.Flushes
	dst.RetentionRuns += src.RetentionRuns
	dst.RetentionErrors += src.RetentionErrors
	dst.RetentionDeletedRecords += src.RetentionDeletedRecords
	dst.RetentionDeletedBytes += src.RetentionDeletedBytes
}

func zeroCounters(m *store.RunnerMetrics) {
	m.RecordsRead, m.RecordsSkipped, m.RecordsWritten, m.RecordsRejected = 0, 0, 0, 0
	m.DecodeErrors, m.ExpandMalformed, m.Batches, m.Retries, m.Flushes = 0, 0, 0, 0, 0
	m.RetentionRuns, m.RetentionErrors, m.RetentionDeletedRecords, m.RetentionDeletedBytes = 0, 0, 0, 0
}
