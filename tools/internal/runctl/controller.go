package runctl

import (
	"context"
	"errors"
	"fmt"
	"math"
	"net/netip"
	"sort"
	"strings"
	"sync"
	"time"

	"github.com/life-coding/clips/tools/internal/counterrun"
	"github.com/life-coding/clips/tools/internal/gen"
	"github.com/life-coding/clips/tools/internal/loadgen"
	"github.com/life-coding/clips/tools/internal/scenario"
	"github.com/life-coding/clips/tools/internal/send"
	"github.com/life-coding/clips/tools/internal/store"
	"github.com/life-coding/clips/tools/internal/tmpl"
)

// 표본·보관 상수.
const (
	sampleInterval = time.Second
	ringSize       = 300   // 화면의 짧은 추이(5분)
	maxSamples     = 86400 // 기록에 남기는 1초 표본(하루). 넘으면 10초에 하나만 남긴다
	latencyWindow  = 10    // HTTP 지연 분위수 창(표본 수 = 초)
	finishedLinger = 10 * time.Second
	stopTimeout    = 15 * time.Second
	streamStride   = 1024 // 대상 사이 난수 스트림 간격(대상 하나의 워커 상한 64보다 크게)
)

// ErrRunActive는 이미 실행 중이라는 뜻이다(spec loadgen.run-active).
var ErrRunActive = errors.New("이미 실행 중이다(실행은 한 번에 하나)")

// ErrNoActiveRun은 실행 중에만 되는 명령을 멈춰 있을 때 보냈다는 뜻이다.
var ErrNoActiveRun = errors.New("실행 중이 아니다")

// ErrNotConstant는 단계 부하·제한 없음에서 EPS를 바꾸려 했다는 뜻이다.
var ErrNotConstant = errors.New("목표 EPS는 constant 실행에서만 바꿀 수 있다(단계 부하는 계획대로 가야 결과가 비교된다)")

// Options는 컨트롤러 설정이다.
type Options struct {
	Store   *store.Store // nil이면 기록을 남기지 않는다(CLI 시험용)
	Version string
	// CertPath는 대상 TLS CA 파일 이름을 경로로 바꾼다(데이터 디렉터리 certs/).
	CertPath func(name string) (string, error)
	// OnFinish는 실행 기록이 만들어진 뒤 부른다(CLI가 기다릴 때). 호출 중 잠금을 잡지 않는다.
	OnFinish func(*RunRecord)
}

// Controller는 실행을 하나씩 맡는다. 모든 메서드는 스레드 안전하다.
type Controller struct {
	opt Options

	mu      sync.Mutex
	cur     *run
	lastID  string
	lastEnd time.Time
}

// New는 컨트롤러를 만든다.
func New(opt Options) *Controller { return &Controller{opt: opt} }

type targetRun struct {
	rt     scenario.ResolvedTarget
	share  float64
	runner *loadgen.Runner
	kind   send.Kind

	// 직전 표본 값(1초 차이로 EPS·오류 증가를 본다)
	prevEvents, prevErrors, prevReconnects, prevRetries, prevFailed, prevBackpressure int64
	latHist                                                                           []send.LatencyBuckets
	status                                                                            TargetStatus
}

type run struct {
	id       string
	plan     *scenario.Plan
	started  time.Time
	ended    time.Time
	state    string
	endState string
	err      string
	targets  []*targetRun

	seq         int64
	ring        []RunSample
	samples     []RunSample
	sampleCount int64

	stepIdx     int  // -1이면 단계 부하가 아니다
	warmup      bool // 준비 구간
	stepStart   time.Time
	steps       []StepResult
	stepSamples []float64
	stepBase    [3]int64 // 단계 시작 때 누적(보냄, 오류, 재연결)

	targetEPS   int64 // 지금 목표(제한 없음이면 0)
	unlimited   bool
	expected    float64 // 목표 일정상 지금까지 보냈어야 할 건수
	rateChanges []RateChange

	modulePrev []int64
	modules    []ModuleStatus
	totals     RunCounters

	stop     chan struct{}
	stopOnce sync.Once
	done     chan struct{}
	record   *RunRecord

	counters *counterJob // 시나리오에 counters가 있을 때만(B6)
}

// counterJob은 카운터 실행기 하나다. 이벤트 실행기와 따로 연결 하나·goroutine 하나로 돈다(B6 결정 1).
type counterJob struct {
	runner *counterrun.Runner
	target string
	cancel context.CancelFunc
	done   chan struct{}
}

// Start는 계획을 실행한다. 즉시 돌아온다. 이미 실행 중이면 ErrRunActive.
func (c *Controller) Start(plan *scenario.Plan) (*RunStatus, error) {
	c.mu.Lock()
	if c.cur != nil && (c.cur.state == StateStarting || c.cur.state == StateRunning || c.cur.state == StateStopping) {
		c.mu.Unlock()
		return nil, ErrRunActive
	}
	now := time.Now()
	id := "run-" + now.UTC().Format("20060102-150405")
	if c.opt.Store != nil {
		id = c.opt.Store.NewID(store.KindRuns, "run-", now)
	}
	r := &run{
		id: id, plan: plan, started: now, state: StateStarting, stepIdx: -1,
		stop: make(chan struct{}), done: make(chan struct{}),
		modulePrev: make([]int64, len(plan.Templates)),
	}
	c.cur = r
	c.mu.Unlock()

	if err := c.launch(r); err != nil {
		c.mu.Lock()
		r.state, r.err, r.endState, r.ended = StateError, err.Error(), EndError, time.Now()
		c.mu.Unlock()
		c.finalize(r)
		close(r.done)
		return c.Status(0), err
	}
	go c.loop(r)
	return c.Status(0), nil
}

// launch는 대상마다 부하 실행기를 띄운다. 하나라도 실패하면 띄운 것을 내리고 오류를 돌려준다.
func (c *Controller) launch(r *run) error {
	p := r.plan
	s := p.Scenario
	var totalW float64
	for _, t := range p.Targets {
		totalW += t.Weight
	}
	batch := loadgen.DefaultBatchSize
	if s.Options != nil && s.Options.BatchSize > 0 {
		batch = s.Options.BatchSize
	}
	eps, unlimited := initialEPS(s)
	r.targetEPS, r.unlimited = eps, unlimited
	if s.Rate.Mode == scenario.RateSteps {
		// Status가 다른 goroutine에서 읽으므로 잠금 아래에서 쓴다.
		c.mu.Lock()
		r.stepIdx = 0
		r.warmup = s.Rate.WarmupSeconds > 0
		r.stepStart = r.started
		c.mu.Unlock()
	}
	var assignedCount int64
	for i, t := range p.Targets {
		share := t.Weight / totalW
		cfg, err := c.sendConfig(t)
		if err != nil {
			c.stopRunners(r)
			return err
		}
		lc := loadgen.Config{
			Target:       cfg,
			TargetEPS:    shareEPS(eps, share),
			Unlimited:    unlimited,
			BatchSize:    batch,
			Workers:      maxInt(t.Workers, 1),
			NewGenerator: func(stream uint64) loadgen.LineGenerator { return p.Program.Clone(stream) },
			Templates:    p.Program.Len(),
			StreamBase:   uint64(i) * streamStride,
			TimeStart:    p.TimeStart,
			TimeEnd:      p.TimeEnd,
		}
		if s.Rate.Mode == scenario.RateConstant && s.Rate.Burst != nil {
			lc.BurstEvents = *s.Rate.Burst
		} else {
			// 자동: 지금 목표의 100ms 분량. 0이면 타이머 오차를 전부 용서해 목표를 못 채운다
			// (WSL: 200k 목표에 183k, 400k에 292k).
			lc.BurstEvents = loadgen.BurstAuto
		}
		if p.Count > 0 {
			n := int64(math.Round(float64(p.Count) * share))
			if i == len(p.Targets)-1 {
				n = p.Count - assignedCount
			}
			assignedCount += n
			if n < 1 {
				continue // 비율이 너무 작아 이 대상 몫이 없다
			}
			lc.Count = n
		}
		tr := &targetRun{rt: t, share: share, runner: loadgen.New(), kind: cfg.Kind}
		tr.status = TargetStatus{Name: t.Name, Protocol: t.Protocol, Address: netip.AddrPortFrom(t.Addr, uint16(t.Port)).String(), ConnState: ConnConnecting}
		if err := tr.runner.Start(context.Background(), lc); err != nil {
			c.stopRunners(r)
			return fmt.Errorf("대상 %s(%s): %w", t.Name, tr.status.Address, err)
		}
		c.mu.Lock()
		r.targets = append(r.targets, tr)
		c.mu.Unlock()
	}
	if p.Counters != nil {
		if err := c.startCounters(r); err != nil {
			c.stopRunners(r)
			return err
		}
	}
	c.mu.Lock()
	r.state = StateRunning
	c.mu.Unlock()
	return nil
}

// startCounters는 카운터 실행기를 띄운다. 과거 구간이면 (start, end]를 한 번 채우고 끝나고, 아니면 실행이 멈출 때까지
// 벽시계 구간 경계마다 보낸다. 실패해도 실행을 끝내지 않는다(전송 실패는 CounterStatus.send_errors로 센다).
func (c *Controller) startCounters(r *run) error {
	p := r.plan
	cs := p.Counters
	t := p.Targets[cs.TargetIndex]
	opts := gen.DefaultOptions()
	opts.Seed = p.Seed
	g, err := gen.NewCounter(cs.Modules, cs.Config, opts)
	if err != nil {
		return fmt.Errorf("카운터: %w", err)
	}
	cfg, err := c.sendConfig(t)
	if err != nil {
		return err
	}
	ctx, cancel := context.WithCancel(context.Background())
	sink, err := send.Open(ctx, cfg)
	if err != nil {
		cancel()
		return fmt.Errorf("카운터 대상 %s: %w", t.Name, err)
	}
	job := &counterJob{runner: counterrun.New(g, sink), target: t.Name, cancel: cancel, done: make(chan struct{})}
	c.mu.Lock()
	r.counters = job
	c.mu.Unlock()
	go func() {
		defer close(job.done)
		if !p.TimeStart.IsZero() {
			_ = job.runner.Backfill(ctx, p.TimeStart, p.TimeEnd) //nolint:errcheck // 취소만 돌려준다
		} else {
			_ = job.runner.Realtime(ctx, 0) //nolint:errcheck // 취소만 돌려준다
		}
		_, _ = job.runner.Close() //nolint:errcheck // 닫기 실패는 다음 실행과 무관하다. 보낸 수는 Stats에 남는다
	}()
	return nil
}

// counterStatus는 카운터 누적이다. 잠금 아래에서 부른다.
func counterStatus(r *run) *CounterStatus {
	if r.counters == nil {
		return nil
	}
	st := r.counters.runner.Stats()
	out := &CounterStatus{Ticks: st.Ticks, SentLines: st.Lines, SentBytes: st.Bytes, SendErrors: st.SendErrors,
		AttacksStarted: st.AttacksStarted}
	if !st.LastTick.IsZero() {
		at := st.LastTick.UTC().Format(time.RFC3339)
		out.LastTickAt = &at
	}
	name := r.counters.target
	out.Target = &name
	return out
}

func maxInt(a, b int) int {
	if a > b {
		return a
	}
	return b
}

func initialEPS(s *scenario.Scenario) (int64, bool) {
	switch s.Rate.Mode {
	case scenario.RateConstant:
		return s.Rate.EPS, false
	case scenario.RateSteps:
		return s.Rate.Steps[0].EPS, false
	}
	return 0, true
}

// shareEPS는 대상 몫의 EPS다. 몫이 있으면 최소 1(0은 "보내지 않음"이라 뜻이 다르다).
func shareEPS(eps int64, share float64) int64 {
	if eps == 0 {
		return 0
	}
	v := int64(math.Round(float64(eps) * share))
	if v < 1 {
		v = 1
	}
	return v
}

// sendConfig는 대상을 전송 설정으로 바꾼다. 연결은 **이름을 푼 주소**로 한다(allow 패키지).
func (c *Controller) sendConfig(t scenario.ResolvedTarget) (send.Config, error) {
	host := t.Host
	if t.Addr.IsValid() {
		host = t.Addr.String()
	}
	cfg := send.Config{Host: host, Port: t.Port}
	if t.SourceIP != nil {
		cfg.LocalAddr = *t.SourceIP
	}
	serverName := ""
	if _, err := netip.ParseAddr(t.Host); err != nil {
		serverName = t.Host // 이름으로 연결하던 대상: 인증서는 그 이름으로 검증한다
	}
	if t.TLS != nil {
		if t.TLS.ServerName != "" {
			serverName = t.TLS.ServerName
		}
		if t.TLS.CAFile != "" {
			if c.opt.CertPath == nil {
				return cfg, fmt.Errorf("대상 %s: CA 파일을 찾을 데이터 디렉터리가 없다", t.Name)
			}
			p, err := c.opt.CertPath(t.TLS.CAFile)
			if err != nil {
				return cfg, err
			}
			cfg.TLSCAFile = p
		}
	}
	cfg.TLSServerName = serverName
	switch t.Protocol {
	case scenario.ProtoUDP:
		cfg.Kind = send.KindUDP
	case scenario.ProtoTCP, scenario.ProtoTLS:
		cfg.Kind = send.KindTCP
		if t.Protocol == scenario.ProtoTLS {
			cfg.Kind = send.KindTLS
		}
		cfg.Framing = send.FramingOctetCounting
		if t.TCPFraming == "newline" {
			cfg.Framing = send.FramingNewline
		}
	case scenario.ProtoHTTP, scenario.ProtoHTTPS:
		cfg.Kind = send.KindHTTP
		cfg.HTTPScheme = t.Protocol
		if t.HTTP != nil {
			cfg.HTTPPath = t.HTTP.Path
			cfg.HTTPGzip = t.HTTP.Gzip
			cfg.HTTPLimits.MaxRequestBytes = t.HTTP.MaxRequestBytes
			cfg.HTTPLimits.MaxLines = t.HTTP.MaxLines
		}
	default:
		return cfg, fmt.Errorf("대상 %s: 프로토콜 %q를 모른다", t.Name, t.Protocol)
	}
	return cfg, nil
}

func (c *Controller) stopRunners(r *run) {
	ctx, cancel := context.WithTimeout(context.Background(), stopTimeout)
	defer cancel()
	c.mu.Lock()
	job := r.counters
	c.mu.Unlock()
	if job != nil {
		job.cancel()
		select {
		case <-job.done:
		case <-ctx.Done():
		}
	}
	var wg sync.WaitGroup
	for _, t := range r.targets {
		wg.Add(1)
		go func(t *targetRun) {
			defer wg.Done()
			_ = t.runner.Stop(ctx) //nolint:errcheck // 시간 안에 못 멈추면 Wait가 끝까지 기다린다. 아래 finalize가 상태를 읽는다
		}(t)
	}
	wg.Wait()
}

// loop는 1초마다 표본을 만들고 단계·끝 조건을 본다. 실행이 끝나면 돌아온다.
func (c *Controller) loop(r *run) {
	defer close(r.done)
	tick := time.NewTicker(sampleInterval)
	defer tick.Stop()
	stopped := false
	for {
		select {
		case <-r.stop:
			stopped = true
		case <-tick.C:
		}
		now := time.Now()
		c.sample(r, now)
		if stopped {
			c.setState(r, StateStopping)
			c.stopRunners(r)
			c.sample(r, time.Now())
			c.end(r, EndStopped, "")
			return
		}
		if done, why := c.advance(r, now); done {
			c.setState(r, StateStopping)
			c.stopRunners(r)
			c.sample(r, time.Now())
			end, msg := EndFinished, ""
			if why != "" {
				end, msg = EndError, why
			}
			c.end(r, end, msg)
			return
		}
	}
}

func (c *Controller) setState(r *run, s string) {
	c.mu.Lock()
	r.state = s
	c.mu.Unlock()
}

// advance는 단계 전환·끝 조건을 본다. 끝났으면 true와 (실패면) 이유를 돌려준다.
func (c *Controller) advance(r *run, now time.Time) (bool, string) {
	p := r.plan
	elapsed := now.Sub(r.started)
	// 실행기가 모두 스스로 끝났다(건수 도달 또는 오류).
	allDone := true
	var firstErr string
	for _, t := range r.targets {
		if t.runner.Running() {
			allDone = false
		}
		if st := t.runner.Snapshot(); st.Error != "" && firstErr == "" {
			firstErr = fmt.Sprintf("대상 %s: %s", t.rt.Name, st.Error)
		}
	}
	if allDone {
		return true, firstErr
	}
	if p.PlannedSeconds > 0 && elapsed >= time.Duration(p.PlannedSeconds)*time.Second {
		c.closeStep(r, now)
		return true, ""
	}
	if r.stepIdx < 0 {
		return false, ""
	}
	s := p.Scenario
	if r.warmup && now.Sub(r.stepStart) >= time.Duration(s.Rate.WarmupSeconds)*time.Second {
		c.mu.Lock()
		r.warmup = false
		c.mu.Unlock()
		c.beginStep(r, now)
		return false, ""
	}
	if !r.warmup && now.Sub(r.stepStart) >= time.Duration(s.Rate.Steps[r.stepIdx].DurationSeconds)*time.Second {
		c.closeStep(r, now)
		if r.stepIdx+1 >= len(s.Rate.Steps) {
			return true, ""
		}
		c.mu.Lock()
		r.stepIdx++
		c.mu.Unlock()
		c.beginStep(r, now)
		c.setEPS(r, s.Rate.Steps[r.stepIdx].EPS)
	}
	return false, ""
}

func (c *Controller) beginStep(r *run, now time.Time) {
	c.mu.Lock()
	defer c.mu.Unlock()
	r.stepStart = now
	r.stepSamples = r.stepSamples[:0]
	r.stepBase = [3]int64{deref(r.totals.SentEvents), deref(r.totals.SendErrors), sumReconnects(r)}
}

// closeStep은 지금 단계의 결과를 남긴다. 준비 구간은 결과에서 뺀다.
func (c *Controller) closeStep(r *run, now time.Time) {
	if r.stepIdx < 0 || r.warmup || r.stepIdx >= len(r.plan.Scenario.Rate.Steps) || len(r.steps) > r.stepIdx {
		return
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	st := r.plan.Scenario.Rate.Steps[r.stepIdx]
	res := StepResult{Index: r.stepIdx, EPS: st.EPS, DurationSeconds: st.DurationSeconds}
	if st.Label != "" {
		l := st.Label
		res.Label = &l
	}
	sent := deref(r.totals.SentEvents) - r.stepBase[0]
	errs := deref(r.totals.SendErrors) - r.stepBase[1]
	rec := sumReconnects(r) - r.stepBase[2]
	res.SentEvents, res.SendErrors, res.Reconnects = &sent, &errs, &rec
	if secs := now.Sub(r.stepStart).Seconds(); secs > 0 {
		avg := float64(sent) / secs
		res.AvgEPS = &avg
	}
	// 단계 첫 1초는 전환 중이라 최솟값에서 뺀다.
	if len(r.stepSamples) > 1 {
		m := math.Inf(1)
		for _, v := range r.stepSamples[1:] {
			m = math.Min(m, v)
		}
		res.MinEPS = &m
	}
	r.steps = append(r.steps, res)
}

func sumReconnects(r *run) int64 {
	var n int64
	for _, t := range r.targets {
		n += deref(t.status.Reconnects)
	}
	return n
}

func deref(p *int64) int64 {
	if p == nil {
		return 0
	}
	return *p
}

func (c *Controller) setEPS(r *run, eps int64) {
	for _, t := range r.targets {
		// 멈추는 중인 실행기는 오류를 낸다. 곧 끝나므로 무시해도 된다.
		_ = t.runner.SetTargetEPS(shareEPS(eps, t.share)) //nolint:errcheck // 위 주석 참고
	}
	c.mu.Lock()
	r.targetEPS = eps
	c.mu.Unlock()
}

// SetRate는 constant 실행의 목표 EPS를 바꾼다.
func (c *Controller) SetRate(eps int64) (*RunStatus, error) {
	if eps < 1 || eps > scenario.MaxEPS {
		return nil, fmt.Errorf("EPS는 1~%d다", scenario.MaxEPS)
	}
	c.mu.Lock()
	r := c.cur
	if r == nil || r.state != StateRunning {
		c.mu.Unlock()
		return nil, ErrNoActiveRun
	}
	if r.plan.Scenario.Rate.Mode != scenario.RateConstant {
		c.mu.Unlock()
		return nil, ErrNotConstant
	}
	r.rateChanges = append(r.rateChanges, RateChange{At: time.Now().UTC().Format(time.RFC3339), EPS: eps})
	c.mu.Unlock()
	c.setEPS(r, eps)
	return c.Status(0), nil
}

// Stop은 지금 실행에 정지를 요청한다. 멈춰 있으면 아무것도 하지 않는다(멱등).
func (c *Controller) Stop() *RunStatus {
	c.mu.Lock()
	r := c.cur
	c.mu.Unlock()
	if r != nil {
		r.stopOnce.Do(func() { close(r.stop) })
	}
	return c.Status(0)
}

// Wait는 지금 실행이 끝날 때까지 기다리고 기록을 돌려준다.
func (c *Controller) Wait(ctx context.Context) (*RunRecord, error) {
	c.mu.Lock()
	r := c.cur
	c.mu.Unlock()
	if r == nil {
		return nil, ErrNoActiveRun
	}
	select {
	case <-r.done:
	case <-ctx.Done():
		return nil, ctx.Err()
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	return r.record, nil
}

// sample은 1초 표본 하나를 만든다. 실행기의 원자 카운터를 읽을 뿐이다.
func (c *Controller) sample(r *run, now time.Time) {
	var sumEPS float64
	var sumEvents, sumBytes, sumErrors, sumFailed, newErrors, newReconnects int64
	byTarget := make([]*float64, len(r.targets))
	statuses := make([]TargetStatus, len(r.targets))
	for i, t := range r.targets {
		st := t.runner.Snapshot()
		// 사본에 채우고 아래 잠금 안에서 바꿔 넣는다(Status가 다른 goroutine에서 읽는다).
		c.mu.Lock()
		cur := t.status
		c.mu.Unlock()
		ts := &cur
		dEvents := st.Events - t.prevEvents
		eps := float64(dEvents)
		ts.EPS = &eps
		byTarget[i] = &eps
		ts.SentEvents, ts.SentBytes, ts.SendErrors = ptr(st.Events), ptr(st.Bytes), ptr(st.SendErrors)
		newErrors += st.SendErrors - t.prevErrors
		t.prevEvents, t.prevErrors = st.Events, st.SendErrors
		var failed int64
		switch t.kind {
		case send.KindTCP, send.KindTLS:
			ss := t.runner.StreamCounters().Snapshot()
			open := t.runner.StreamCounters().Open()
			ts.Connections = ptr(open)
			ts.Reconnects, ts.TruncatedFrames, ts.SlowWrites = ptr(ss.Reconnects), ptr(ss.TruncatedFrames), ptr(ss.SlowWrites)
			failed = ss.FailedEvents
			ts.ConnState = streamState(t, open, ss, string(st.State))
			newReconnects += ss.Reconnects - t.prevReconnects
			t.prevReconnects, t.prevRetries, t.prevFailed = ss.Reconnects, ss.Retries, ss.FailedEvents
		case send.KindHTTP:
			d := t.runner.Delivery()
			ds := d.Snapshot()
			pending := d.PendingBytes()
			ts.RetryBufferBytes, ts.RetryBufferDropped = ptr(pending), ptr(ds.RetryBufferDropped)
			failed = ds.NotRetried + ds.UnsentAtClose + ds.RetryBufferDropped
			h := &HTTPStatus{Accepted: ptr(ds.Accepted), Rejected: ptr(ds.Rejected), Backpressure: ptr(ds.Backpressure)}
			if len(ds.RejectedByReason) > 0 {
				h.RejectedByReason = ds.RejectedByReason
			}
			t.latHist = append(t.latHist, d.Latency())
			if len(t.latHist) > latencyWindow+1 {
				t.latHist = t.latHist[1:]
			}
			win := t.latHist[len(t.latHist)-1].Sub(t.latHist[0])
			if len(t.latHist) == 1 {
				win = t.latHist[0]
			}
			if v, ok := win.Quantile(0.5); ok {
				h.LatencyP50MS = &v
			}
			if v, ok := win.Quantile(0.99); ok {
				h.LatencyP99MS = &v
			}
			ts.HTTP = h
			ts.ConnState = httpState(t, ds, pending, newErrors > 0)
			t.prevBackpressure = ds.Backpressure
		default:
			ts.ConnState = ConnNA
		}
		ts.BacklogEvents = backlog(t, ts)
		statuses[i] = cur
		sumEPS += eps
		sumEvents += st.Events
		sumBytes += st.Bytes
		sumErrors += st.SendErrors
		sumFailed += failed
	}
	counts := moduleCounts(r)

	c.mu.Lock()
	defer c.mu.Unlock()
	for i, t := range r.targets {
		t.status = statuses[i]
	}
	r.seq++
	r.totals = RunCounters{EPS: &sumEPS, SentEvents: &sumEvents, SentBytes: &sumBytes, SendErrors: &sumErrors, FailedEvents: &sumFailed}
	if !r.unlimited {
		r.expected += float64(r.targetEPS) * sampleInterval.Seconds()
		behind := int64(r.expected) - sumEvents
		if behind < 0 {
			behind = 0
		}
		r.totals.BehindEvents = &behind
	}
	r.modules = r.modules[:0]
	for i, n := range counts {
		eps := float64(n - r.modulePrev[i])
		r.modulePrev[i] = n
		r.modules = append(r.modules, ModuleStatus{Template: r.plan.Program.TemplateID(i), ModuleID: r.plan.Program.ModuleID(i), SentEvents: ptr(n), EPS: &eps})
	}
	smp := RunSample{Seq: r.seq, T: now.UTC().Format(time.RFC3339), EPS: &sumEPS, Errors: ptr(newErrors), Reconnects: ptr(newReconnects), ByTargetEPS: byTarget}
	if !r.unlimited {
		smp.TargetEPS = ptr(r.targetEPS)
	}
	r.ring = append(r.ring, smp)
	if len(r.ring) > ringSize {
		r.ring = r.ring[len(r.ring)-ringSize:]
	}
	r.sampleCount++
	if len(r.samples) < maxSamples || r.sampleCount%10 == 0 {
		r.samples = append(r.samples, smp)
	}
	if r.stepIdx >= 0 && !r.warmup {
		r.stepSamples = append(r.stepSamples, sumEPS)
	}
}

func ptr[T any](v T) *T { return &v }

func moduleCounts(r *run) []int64 {
	out := make([]int64, len(r.modulePrev))
	for _, t := range r.targets {
		for i, n := range t.runner.ModuleCounts() {
			if i < len(out) {
				out[i] += n
			}
		}
	}
	return out
}

// streamState는 TCP·TLS 대상의 연결 상태를 카운터로 어림한다.
func streamState(t *targetRun, open int64, ss send.StreamStats, runnerState string) string {
	workers := int64(maxInt(t.rt.Workers, 1))
	switch {
	case runnerState != "running" && runnerState != "finishing":
		if open > 0 {
			return ConnConnected
		}
		return ConnNA
	case ss.FailedEvents > t.prevFailed:
		return ConnDown
	case open >= workers:
		return ConnConnected
	case ss.Retries > t.prevRetries || ss.Reconnects > 0:
		return ConnReconnecting
	}
	return ConnConnecting
}

func httpState(t *targetRun, ds send.DeliveryStats, pending int64, newErrors bool) string {
	switch {
	case ds.Backpressure > t.prevBackpressure || pending > 0:
		return ConnBackoff
	case newErrors:
		return ConnDown
	case ds.Accepted+ds.Rejected > 0:
		return ConnConnected
	}
	return ConnConnecting
}

// backlog는 만들었지만 아직 나가지 않은 이벤트의 어림이다. HTTP는 재시도 버퍼 바이트를 평균 줄
// 크기로 나눈다. 그 밖은 보내던 배치뿐이라 0으로 본다(배치 하나는 1초 표본보다 짧다).
func backlog(t *targetRun, ts *TargetStatus) *int64 {
	if ts.RetryBufferBytes == nil || ts.SentEvents == nil || ts.SentBytes == nil || *ts.SentEvents == 0 {
		return ptr(int64(0))
	}
	per := float64(*ts.SentBytes) / float64(*ts.SentEvents)
	if per <= 0 {
		return ptr(int64(0))
	}
	return ptr(int64(float64(*ts.RetryBufferBytes) / per))
}

// end는 실행을 끝내고 기록을 남긴다.
func (c *Controller) end(r *run, endState, msg string) {
	c.mu.Lock()
	r.ended = time.Now()
	r.endState = endState
	if msg != "" {
		r.err = msg
		r.state = StateError
	} else {
		r.state = StateFinished
	}
	c.mu.Unlock()
	c.finalize(r)
}

func (c *Controller) finalize(r *run) {
	rec := c.buildRecord(r)
	if c.opt.Store != nil {
		if err := c.opt.Store.Put(store.KindRuns, rec.Summary.RunID, rec); err == nil {
			_ = c.opt.Store.PruneRuns(rec.Summary.RunID) //nolint:errcheck // 보관 정리 실패는 다음 실행에서 다시 한다
		} else if rec.Error == nil {
			e := "실행 기록을 저장하지 못했다: " + err.Error()
			rec.Error = &e
		}
	}
	c.mu.Lock()
	r.record = rec
	c.lastID, c.lastEnd = r.id, r.ended
	c.mu.Unlock()
	if c.opt.OnFinish != nil {
		c.opt.OnFinish(rec)
	}
}

func (c *Controller) buildRecord(r *run) *RunRecord {
	c.mu.Lock()
	defer c.mu.Unlock()
	p := r.plan
	sc := recordScenario(p)
	started := r.started.UTC().Format(time.RFC3339)
	ended := r.ended.UTC().Format(time.RFC3339)
	sum := RunSummary{RunID: r.id, ScenarioName: sc.Name, State: r.endState, StartedAt: started, EndedAt: &ended}
	sum.SentEvents, sum.SendErrors = r.totals.SentEvents, r.totals.SendErrors
	if secs := r.ended.Sub(r.started).Seconds(); secs > 0 && r.totals.SentEvents != nil {
		avg := float64(*r.totals.SentEvents) / secs
		sum.AvgEPS = &avg
	}
	rec := &RunRecord{
		Summary: sum, Scenario: sc, Seed: p.Seed, ToolVersion: c.opt.Version, Totals: r.totals,
		Steps: r.steps, RateChanges: r.rateChanges, Samples: r.samples,
	}
	for _, t := range r.targets {
		rec.Targets = append(rec.Targets, t.status)
	}
	rec.Modules = append(rec.Modules, r.modules...)
	rec.Counters = counterStatus(r)
	if r.err != "" {
		e := r.err
		rec.Error = &e
	}
	return rec
}

// recordScenario는 실행한 시나리오를 다시 돌릴 수 있는 모양으로 남긴다: seed를 박고, 저장한
// 대상 참조를 정의로 펴고, 쓴 사용자 템플릿을 넣고, 질의 토큰을 뺀다.
func recordScenario(p *scenario.Plan) *scenario.Scenario {
	sc := p.Scenario.WithoutSecrets()
	seed := p.Seed
	sc.Seed = &seed
	sc.Targets = nil
	for _, t := range p.Targets {
		def := t.Target
		def.Weight = t.Weight
		sc.Targets = append(sc.Targets, scenario.TargetEntry{Def: &def})
	}
	seen := map[string]bool{}
	sc.Templates = nil
	for _, t := range p.Templates {
		if t.Source() == tmpl.SourceUser && !seen[t.ID] {
			seen[t.ID] = true
			sc.Templates = append(sc.Templates, *t)
		}
	}
	return sc
}

// Status는 지금 실행의 상태다. sinceSeq 뒤의 표본만 담는다(0이면 최근 300개).
func (c *Controller) Status(sinceSeq int64) *RunStatus {
	c.mu.Lock()
	defer c.mu.Unlock()
	r := c.cur
	if r == nil {
		return &RunStatus{State: StateIdle}
	}
	state := r.state
	if (state == StateFinished || state == StateError) && time.Since(r.ended) > finishedLinger {
		id := r.id
		return &RunStatus{State: StateIdle, Seq: r.seq, RunID: &id}
	}
	st := &RunStatus{State: state, Seq: r.seq}
	id, name, seed := r.id, r.plan.Scenario.Name, r.plan.Seed
	started := r.started.UTC().Format(time.RFC3339)
	st.RunID, st.ScenarioName, st.Seed, st.StartedAt = &id, &name, &seed, &started
	end := time.Now()
	if !r.ended.IsZero() {
		end = r.ended
	}
	el := end.Sub(r.started).Seconds()
	st.ElapsedSeconds = &el
	if r.plan.PlannedSeconds > 0 {
		ps := r.plan.PlannedSeconds
		st.PlannedSeconds = &ps
	}
	if !r.unlimited {
		st.TargetEPS = ptr(r.targetEPS)
	}
	if r.stepIdx >= 0 {
		steps := r.plan.Scenario.Rate.Steps
		idx := minInt(r.stepIdx, len(steps)-1)
		ss := &StepStatus{Index: idx, Count: len(steps), EPS: steps[idx].EPS, Warmup: r.warmup}
		if steps[idx].Label != "" {
			l := steps[idx].Label
			ss.Label = &l
		}
		dur := float64(steps[idx].DurationSeconds)
		if r.warmup {
			dur = float64(r.plan.Scenario.Rate.WarmupSeconds)
		}
		rem := math.Max(0, dur-end.Sub(r.stepStart).Seconds())
		ss.RemainingSeconds = &rem
		st.Step = ss
	}
	totals := r.totals
	st.Totals = &totals
	for _, t := range r.targets {
		st.Targets = append(st.Targets, t.status)
	}
	st.Modules = append([]ModuleStatus(nil), r.modules...)
	st.Counters = counterStatus(r)
	for _, s := range r.ring {
		if s.Seq > sinceSeq {
			st.Samples = append(st.Samples, s)
		}
	}
	if r.err != "" {
		e := r.err
		st.Error = &e
	}
	return st
}

func minInt(a, b int) int {
	if a < b {
		return a
	}
	return b
}

// SummaryOf는 기록의 이력 한 줄이다(대조 판정을 붙인다).
func SummaryOf(rec *RunRecord) RunSummary {
	s := rec.Summary
	if rec.Stored != nil {
		v := rec.Stored.Verdict
		s.Verdict = &v
	}
	return s
}

// SortSummaries는 시작 시각 내림차순으로 정렬한다.
func SortSummaries(list []RunSummary) {
	sort.SliceStable(list, func(i, j int) bool { return list[i].StartedAt > list[j].StartedAt })
}

// IsActive는 실행 중인지 본다.
func (c *Controller) IsActive() bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.cur != nil && (c.cur.state == StateStarting || c.cur.state == StateRunning || c.cur.state == StateStopping)
}

// ActiveID는 실행 중인 실행의 ID다(없으면 "").
func (c *Controller) ActiveID() string {
	if !c.IsActive() {
		return ""
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.cur.id
}

// HasUDP는 기록의 대상 중 UDP가 있는지 본다(대조에서 유실을 판정하지 않으려고).
func HasUDP(rec *RunRecord) bool {
	if rec.Scenario == nil {
		return false
	}
	for _, t := range rec.Scenario.Targets {
		if t.Def != nil && strings.EqualFold(t.Def.Protocol, scenario.ProtoUDP) {
			return true
		}
	}
	return false
}

// SourceIPs는 기록의 대상별 송신 주소다.
func SourceIPs(rec *RunRecord) []string {
	var out []string
	if rec.Scenario == nil {
		return out
	}
	for _, t := range rec.Scenario.Targets {
		if t.Def != nil && t.Def.SourceIP != nil && *t.Def.SourceIP != "" {
			out = append(out, *t.Def.SourceIP)
		}
	}
	return out
}
