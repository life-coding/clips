// Package loadgen은 생성기(gen)와 전송(send)을 묶어 목표 EPS로 부하를 만든다.
//
// loggen 명령과 bench 시나리오가 함께 쓴다. 제어 API(opsapi)의 상태도 여기서
// 만든다.
//
// 관련 문서: docs/plan/tasks/B1.md, spec/openapi/ops-metrics.yaml의 Loadgen*.
package loadgen

import (
	"context"
	"fmt"
	"sync"
	"sync/atomic"
	"time"

	"github.com/life-coding/clips/tools/internal/gen"
	"github.com/life-coding/clips/tools/internal/metrics"
	"github.com/life-coding/clips/tools/internal/opsapi"
	"github.com/life-coding/clips/tools/internal/send"
)

// Config는 실행 하나의 설정이다. Start가 복사해서 보관한다.
type Config struct {
	Mix        []gen.ModuleWeight
	GenOptions gen.Options
	Target     send.Config

	// TargetEPS는 목표 EPS다. Unlimited가 false이고 0이면 **보내지 않는다**
	// (spec의 target_eps=0: "생성만 준비하고 보내지 않는다").
	TargetEPS int64
	// Unlimited는 속도 제한 없이 최대로 보낸다. 상한 측정에 쓴다.
	Unlimited bool
	// BurstEvents는 밀린 전송을 몰아서 보낼 수 있는 최대 이벤트 수다. BurstAuto(음수)면 목표 속도의
	// autoBurstWindow 분량(속도가 바뀌면 따라간다), 0이면 버스트 없음이다.
	//
	// 0은 2026-12-06 전까지의 기본값이다. 그때는 타이머가 늦게 깨어난 시간을 전부 용서해 목표 EPS를
	// 못 채웠다(B1 결과 §8). 옛 측정을 재현할 때만 0을 쓴다.
	BurstEvents int64

	BatchSize int
	Workers   int

	// Count는 보낼 총 건수다. 0이면 Duration이나 Stop까지 계속한다.
	Count int64
	// Duration은 이 시간이 지나면 스스로 멈춘다. 0이면 Stop까지 계속한다.
	Duration time.Duration

	// TimeStart/TimeEnd가 둘 다 있으면 event_time을 그 구간에 고르게 펴서
	// 과거 데이터셋을 만든다. 그때 Count는 필수다(구간을 나눌 분모).
	TimeStart time.Time
	TimeEnd   time.Time

	// APIModules는 제어 API가 돌려줄 모듈 구성이다. Mix와 같은 내용이지만
	// 숫자 코드로 표현한 것이다. 제어 API를 쓰지 않으면 비어 있어도 된다.
	APIModules []opsapi.Module

	// NewGenerator가 있으면 Mix·GenOptions 대신 이것으로 워커마다 생성기를 만든다(B3의 컴파일된
	// 템플릿). stream은 워커의 난수 스트림 번호(StreamBase + 워커 번호)다.
	NewGenerator func(stream uint64) LineGenerator
	// Templates는 NewGenerator가 만드는 생성기의 템플릿 수다. 템플릿별 보낸 수를 이 길이로 센다.
	Templates int
	// StreamBase는 워커 난수 스트림 번호의 시작이다. 대상 여럿이 한 seed를 쓸 때 겹치지 않게 한다.
	StreamBase uint64
}

// LineGenerator는 워커 하나가 독점하는 줄 생성기다. gen.Generator와 tmpl.Program이 맞춘다.
//
// Append는 할당하지 않아야 한다(AGENTS.md §5.6). Last는 마지막 Append가 고른 템플릿(모듈)의
// 색인이다 — 워커가 템플릿별 보낸 수를 배치 끝에 한 번 반영하려고 쓴다.
type LineGenerator interface {
	Append(dst []byte, seq uint64, t time.Time) []byte
	Last() int
}

// BurstAuto는 Config.BurstEvents의 "자동"이다(loggen --burst 기본값, 시나리오 실행 기본값).
const BurstAuto int64 = -1

// 기본값.
const (
	DefaultBatchSize = 256
	DefaultWorkers   = 1
	// lineBufferBytes는 배치 버퍼의 초기 크기다. traffic_allow 한 줄이 약
	// 600바이트이므로 배치 256건이면 150KB 남짓이다. 모자라면 append가 늘린다.
	bytesPerLineGuess = 768
)

func (c *Config) normalize() error {
	if len(c.Mix) == 0 && c.NewGenerator == nil {
		return fmt.Errorf("생성할 모듈이 없다")
	}
	if c.BatchSize <= 0 {
		c.BatchSize = DefaultBatchSize
	}
	if c.Workers <= 0 {
		c.Workers = DefaultWorkers
	}
	if c.Count < 0 {
		return fmt.Errorf("count는 0 이상이어야 한다: %d", c.Count)
	}
	if c.TargetEPS < 0 {
		return fmt.Errorf("target-eps는 0 이상이어야 한다: %d", c.TargetEPS)
	}
	backfill := !c.TimeStart.IsZero() || !c.TimeEnd.IsZero()
	if backfill {
		if c.TimeStart.IsZero() || c.TimeEnd.IsZero() {
			return fmt.Errorf("과거 구간 채우기에는 start와 end가 모두 필요하다")
		}
		if !c.TimeEnd.After(c.TimeStart) {
			return fmt.Errorf("end는 start보다 뒤여야 한다: %s ~ %s", c.TimeStart, c.TimeEnd)
		}
		if c.Count <= 0 {
			return fmt.Errorf("과거 구간 채우기에는 count가 필요하다(구간을 나눌 분모)")
		}
	}
	return nil
}

// Runner는 부하 생성 한 벌이다.
//
// Start/Stop/Update/Snapshot은 **스레드 안전하다.** 제어 API 핸들러와 CLI가
// 동시에 부를 수 있다. 워커 goroutine은 Stop이나 ctx 취소, Duration 만료,
// Count 도달 중 하나로 끝난다.
type Runner struct {
	mu       sync.Mutex
	state    opsapi.State
	cfg      Config
	runErr   string
	started  time.Time
	stopAt   time.Time // 멈춘 시각. 멈춘 뒤 elapsed를 고정하기 위해 쓴다
	cancel   context.CancelFunc
	finished chan struct{}

	// targetEPS는 워커가 배치마다 읽는다. 제어 API가 실행 중에 바꾼다.
	targetEPS epsHolder

	counters metrics.Counters
	// delivery는 HTTP 전송의 응답 결과다. 워커들의 Sink가 함께 쓴다.
	delivery send.Delivery
	// stream은 TCP·TLS 전송의 기다림·재연결·실패 수다. 워커들의 Sink가 함께 쓴다.
	stream send.StreamCounters
	rate   metrics.Rate
	seq    seqCounter

	// modules는 템플릿(모듈)별 보낸 수다. Start가 만들고 워커가 배치마다 더한다. 실행 중에는
	// 슬라이스를 바꾸지 않으므로(다음 Start 전까지) 읽는 쪽은 mu 아래에서 슬라이스만 잡으면 된다.
	modules []atomic.Int64
}

// ModuleCounts는 템플릿별 보낸 수다(Config의 mix·템플릿 순서). 스레드 안전하다.
func (r *Runner) ModuleCounts() []int64 {
	r.mu.Lock()
	mods := r.modules
	r.mu.Unlock()
	out := make([]int64, len(mods))
	for i := range mods {
		out[i] = mods[i].Load()
	}
	return out
}

// Delivery는 HTTP 응답 집계다(HTTP가 아니면 0). 스레드 안전하다.
func (r *Runner) Delivery() *send.Delivery { return &r.delivery }

// StreamCounters는 TCP·TLS 전송 집계다. 스레드 안전하다.
func (r *Runner) StreamCounters() *send.StreamCounters { return &r.stream }

// New는 멈춘 상태의 Runner를 만든다.
func New() *Runner {
	return &Runner{state: opsapi.StateStopped}
}

// Start는 부하 생성을 시작한다.
//
// 이미 돌고 있으면 오류다(설정을 바꾸려면 Update를 쓴다). 대상에 연결하지
// 못하면 상태를 StateError로 두고 오류를 돌려준다 — 그래야 제어 API가
// LoadgenState.error로 이유를 내려줄 수 있다.
//
// ctx는 실행 전체의 수명이다. ctx가 끝나면 워커도 끝난다. 호출자는 Wait로
// 끝날 때까지 기다릴 수 있다.
func (r *Runner) Start(ctx context.Context, cfg Config) error {
	if err := cfg.normalize(); err != nil {
		return fmt.Errorf("부하 설정: %w", err)
	}
	newGen := cfg.NewGenerator
	if newGen == nil {
		baseGen, err := gen.New(cfg.Mix, cfg.GenOptions)
		if err != nil {
			return err
		}
		newGen = func(stream uint64) LineGenerator { return baseGen.Clone(stream) }
		cfg.Templates = len(cfg.Mix)
	}

	r.mu.Lock()
	if r.state == opsapi.StateRunning || r.state == opsapi.StateFinishing {
		r.mu.Unlock()
		return fmt.Errorf("이미 생성 중이다. 설정을 바꾸려면 update를 쓴다")
	}
	r.mu.Unlock()

	// HTTP Sink들이 응답 결과를 한곳에 모으게 한다. 열기 전에 비워야 이전 실행의
	// 값이 섞이지 않는다.
	r.delivery.Reset()
	cfg.Target.Delivery = &r.delivery
	r.stream.Reset()
	cfg.Target.Stream = &r.stream
	sinks, err := openSinks(ctx, cfg)
	if err != nil {
		r.mu.Lock()
		r.state, r.runErr = opsapi.StateError, err.Error()
		r.mu.Unlock()
		return err
	}

	runCtx, cancel := context.WithCancel(ctx)
	if cfg.Duration > 0 {
		runCtx, cancel = context.WithTimeout(ctx, cfg.Duration)
	}

	r.mu.Lock()
	r.cfg = cfg
	r.state = opsapi.StateRunning
	r.runErr = ""
	r.started = time.Now()
	r.stopAt = time.Time{}
	r.cancel = cancel
	r.finished = make(chan struct{})
	finished := r.finished
	r.counters.Reset()
	r.rate.Reset()
	r.seq.reset()
	r.modules = make([]atomic.Int64, cfg.Templates)
	r.targetEPS.set(cfg.TargetEPS, cfg.Unlimited)
	r.mu.Unlock()

	var wg sync.WaitGroup
	for i := 0; i < cfg.Workers; i++ {
		wg.Add(1)
		w := &worker{
			runner: r,
			gen:    newGen(cfg.StreamBase + uint64(i)),
			sink:   sinks[i],
			cfg:    cfg,
		}
		// 워커는 runCtx가 끝나거나 Count에 도달하면 스스로 끝난다.
		go func() {
			defer wg.Done()
			w.run(runCtx)
		}()
	}

	// 감시 goroutine: 실제 EPS를 재고, 워커가 모두 끝나면 상태를 내린다.
	// 끝내는 쪽은 워커들이다(wg.Wait이 돌아오면 끝난다).
	go func() {
		defer close(finished)
		r.monitor(runCtx, &wg, sinks)
	}()
	return nil
}

// openSinks는 워커마다 Sink 하나를 연다.
//
// Sink는 스레드 안전하지 않다. 하나를 공유하면 TCP 프레임이 섞인다.
func openSinks(ctx context.Context, cfg Config) ([]send.Sink, error) {
	sinks := make([]send.Sink, 0, cfg.Workers)
	for i := 0; i < cfg.Workers; i++ {
		target := cfg.Target
		if target.Kind == send.KindFile && i > 0 {
			// 파일 하나에 여러 워커가 쓰면 줄이 섞인다. 파일 출력은 워커 하나로
			// 제한한다(재현성도 그때만 보장된다).
			break
		}
		s, err := send.Open(ctx, target)
		if err != nil {
			for _, opened := range sinks {
				// 열기 실패로 되돌리는 중이다. 아직 아무것도 보내지 않았으므로
				// 닫기 실패로 사라질 이벤트가 없다.
				_ = opened.Close() //nolint:errcheck // 위 주석 참고
			}
			return nil, err
		}
		sinks = append(sinks, s)
	}
	if len(sinks) < cfg.Workers {
		// 파일 출력에서 워커 수를 1로 줄인 경우다. 나머지 자리를 비워 두면
		// 워커가 nil Sink를 받으므로 설정을 고친다.
		for len(sinks) < cfg.Workers {
			sinks = append(sinks, nil)
		}
	}
	return sinks, nil
}

// rateSampleInterval은 실제 EPS 표본 간격이다. 제어 API를 보는 화면이 1초
// 주기로 폴링하므로(ops-metrics.yaml §수집 구조) 그보다 짧게 둔다.
const rateSampleInterval = 500 * time.Millisecond

// monitor는 실제 EPS를 재고 종료를 정리한다.
//
// 워커가 모두 끝나면 Sink를 닫고 상태를 StateStopped로 내린다. Duration이
// 만료되어 끝난 경우에는 잠깐 StateFinishing을 지난다.
func (r *Runner) monitor(ctx context.Context, wg *sync.WaitGroup, sinks []send.Sink) {
	done := make(chan struct{})
	go func() {
		wg.Wait()
		close(done)
	}()

	ticker := time.NewTicker(rateSampleInterval)
	defer ticker.Stop()
	for {
		select {
		case <-done:
			r.finish(sinks)
			return
		case now := <-ticker.C:
			r.rate.Sample(r.counters.Events(), now)
		case <-ctx.Done():
			// 워커가 정리를 마칠 때까지 기다린다. 여기서 상태를 먼저
			// 내리면 화면이 "멈춤"으로 보이는데 아직 보내고 있을 수 있다.
			r.setState(opsapi.StateFinishing)
			<-done
			r.finish(sinks)
			return
		}
	}
}

func (r *Runner) finish(sinks []send.Sink) {
	r.flushSinks(sinks)
	var closeErr error
	for _, s := range sinks {
		if s == nil {
			continue
		}
		if err := s.Close(); err != nil && closeErr == nil {
			closeErr = err
		}
	}
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.cancel != nil {
		r.cancel()
		r.cancel = nil
	}
	r.stopAt = time.Now()
	if closeErr != nil && r.runErr == "" {
		// 버퍼를 비우지 못한 것은 사라진 이벤트다. 삼키지 않는다.
		r.runErr = closeErr.Error()
		r.state = opsapi.StateError
		return
	}
	if r.state != opsapi.StateError {
		r.state = opsapi.StateStopped
	}
}

// flushSinks는 재시도 버퍼를 든 Sink(HTTP)에 남은 줄을 보내고 그 수를 센다.
//
// 워커가 모두 끝난 뒤에만 부른다 — Sink는 스레드 안전하지 않다. Sink마다 goroutine
// 하나가 맡으므로 한 Sink를 두 곳에서 만지지 않는다. Retry-After를 기다려야 할 수
// 있어 Sink들을 동시에 비운다(워커 수 × 대기 시간이 되지 않게).
func (r *Runner) flushSinks(sinks []send.Sink) {
	var wg sync.WaitGroup
	for _, s := range sinks {
		f, ok := s.(send.Flusher)
		if !ok {
			continue
		}
		wg.Add(1)
		go func() {
			defer wg.Done()
			ctx, cancel := context.WithTimeout(context.Background(), f.DrainTimeout())
			defer cancel()
			events, bytes, err := f.Flush(ctx)
			r.counters.Add(events, bytes)
			if err != nil {
				r.counters.AddSendError()
			}
		}()
	}
	wg.Wait()
}

func (r *Runner) setState(s opsapi.State) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.state == opsapi.StateError {
		return // 실패 이유를 덮지 않는다
	}
	r.state = s
}

// Stop은 생성을 멈추고 워커가 끝날 때까지 기다린다.
//
// 멈춰 있으면 아무 일도 하지 않는다(멱등). ctx가 먼저 끝나면 ctx.Err()를
// 돌려주지만 멈추기는 계속 진행된다.
func (r *Runner) Stop(ctx context.Context) error {
	r.mu.Lock()
	cancel, finished := r.cancel, r.finished
	r.mu.Unlock()
	if cancel == nil {
		return nil
	}
	cancel()
	if finished == nil {
		return nil
	}
	select {
	case <-finished:
		return nil
	case <-ctx.Done():
		return ctx.Err()
	}
}

// Wait는 생성이 끝날 때까지 기다린다. 멈춰 있으면 바로 돌아온다.
func (r *Runner) Wait(ctx context.Context) error {
	r.mu.Lock()
	finished := r.finished
	r.mu.Unlock()
	if finished == nil {
		return nil
	}
	select {
	case <-finished:
		return nil
	case <-ctx.Done():
		return ctx.Err()
	}
}

// SetTargetEPS는 돌고 있는 생성기의 목표 EPS를 바꾼다.
//
// 멈춰 있으면 오류다 (spec의 update: "멈춰 있으면 400").
func (r *Runner) SetTargetEPS(eps int64) error {
	if eps < 0 {
		return fmt.Errorf("target-eps는 0 이상이어야 한다: %d", eps)
	}
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.state != opsapi.StateRunning {
		return fmt.Errorf("생성 중이 아니다")
	}
	r.cfg.TargetEPS = eps
	r.cfg.Unlimited = false
	r.targetEPS.set(eps, false)
	return nil
}

// Running은 생성 중인지 돌려준다.
func (r *Runner) Running() bool {
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.state == opsapi.StateRunning || r.state == opsapi.StateFinishing
}
