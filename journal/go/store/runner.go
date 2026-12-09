// 소비자 런너: Journal을 읽어 StoreWriter에 배치로 넘기고, 지속된 위치까지만 커밋한다.
// 기준: spec/interfaces/store-writer.md §1(책임 분담), §4(멱등성), §5(실패와 offset), §6(보관)
//
//	spec/journal/streams.md §2(소비자), spec/journal/segment-format.md §9(offset 파일)
//
// Java 쪽 dev.clipsplatform.data.store.ConsumerRunner와 **같은 동작**이어야 한다. 두 런너는
// 같은 시나리오 표(testdata/scenarios.json)로 검증한다.
package store

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"slices"
	"sync"
	"sync/atomic"
	"time"

	journal "github.com/life-coding/clips/journal/go"
)

// 호출자가 분기해야 하는 오류. errors.Is로 판별한다.
var (
	// ErrRetryExhausted는 같은 Write·Flush가 MaxRetries번 다시 줘도 RETRY·오류였다는 뜻이다.
	// 런너는 **offset을 진행시키지 않고 멈췄다.** 운영자가 저장소를 고친 뒤 다시 띄우면 커밋된
	// 위치부터 다시 받는다 (store-writer.md §5).
	ErrRetryExhausted = errors.New("store: 재시도 상한을 넘겨 런너가 멈췄다")

	// ErrContractViolation은 StoreWriter가 store-writer.md의 규약을 어겼다는 뜻이다
	// (모르는 Status, 넘겨받지 않은 offset까지 지속됐다는 결과 등). 재시도로 낫지 않으므로 바로 멈춘다.
	ErrContractViolation = errors.New("store: StoreWriter가 규약을 어겼다")

	// ErrAlreadyRun은 Run을 두 번 부른 것이다. 런너는 한 번 쓰고 버린다.
	ErrAlreadyRun = errors.New("store: Run은 한 번만 부를 수 있다")
)

// source는 런너가 쓰는 Journal reader의 부분이다. *journal.StreamReader가 만족한다.
type source interface {
	Next(ctx context.Context) (bool, error)
	RecordBytes() []byte
	Offset() uint64
	EventTimeUS() int64
	NextReadOffset() uint64
	CommitOffset(next uint64, lastEventTimeUS int64) error
	HeadNextOffset() (uint64, error)
	Close() error
}

var _ source = (*journal.StreamReader)(nil)

// pendingBatch는 Write가 받았지만 아직 지속 위치가 지나가지 않은 배치의 끝이다.
// 커밋할 때 last_event_time_us를 채우는 데만 쓴다.
type pendingBatch struct {
	nextOffset      uint64
	lastEventTimeUS int64
}

// Runner는 스트림 하나를 소비자 하나의 이름으로 읽어 StoreWriter에 넣는다.
//
// # 동시성
//
// Run은 goroutine 하나에서 한 번 부른다. Metrics는 다른 goroutine에서 언제든 불러도 된다.
// 같은 스트림·소비자 이름으로 런너를 둘 이상 띄우면 안 된다(offset 파일이 하나다,
// streams.md §2). 이 패키지는 프로세스 간 잠금을 걸지 않는다.
//
// # 자원
//
// Run이 끝나면 StoreWriter와 reader는 닫혀 있다. Run을 부르지 않고 버릴 때는 Close를 부른다.
type Runner struct {
	cfg             RunnerConfig
	stream          string
	writer          StoreWriter
	info            Info
	src             source
	log             *slog.Logger
	maxBatchRecords int

	batch   batchBuilder
	pending []pendingBatch

	// committed는 offset 파일에 적은 위치, durable은 StoreWriter가 지속됐다고 알린 위치다.
	// durable >= committed이고, 그 차이는 커밋 주기 때문에 아직 적지 않은 구간이다.
	committed            uint64
	committedEventTimeUS int64
	durable              uint64
	durableEventTimeUS   int64
	// handedOut은 Write가 받아 간 가장 큰 NextOffset이다. 지속 위치가 이보다 크면 계약 위반이다.
	handedOut uint64

	writesSinceFlush bool
	retentionMore    bool
	lastFlush        time.Time
	lastCommit       time.Time
	lastRetention    time.Time
	epsWindowStart   time.Time
	epsWindowRecords uint64
	// lastReadAt은 reader에서 레코드를 마지막으로 받은 때(없으면 Run 시작)다. 멈춤 감지에 쓴다.
	lastReadAt time.Time

	ran atomic.Bool

	mu      sync.Mutex
	metrics RunnerMetrics
}

// NewRunner는 jcfg 스트림을 cfg.Consumer 이름으로 읽는 런너를 만든다.
//
// reader를 여기서 열므로 커밋된 offset이 현존 세그먼트보다 과거면 journal.ErrOffsetOutOfRange가
// 바로 나온다(자동으로 건너뛰지 않는다, streams.md §3.2).
//
// writer의 Info를 한 번 읽어 고정한다. 스트림을 지원하지 않거나 MaxBatchRecords가 양수가
// 아니면 거절한다. 오류가 나면 writer는 **닫지 않는다** — 호출자가 닫는다.
func NewRunner(jcfg journal.Config, writer StoreWriter, cfg RunnerConfig) (*Runner, error) {
	if writer == nil {
		return nil, errors.New("store: StoreWriter가 nil이다")
	}
	cfg = cfg.withDefaults()
	if err := cfg.validate(); err != nil {
		return nil, err
	}
	info := writer.Info()
	if !slices.Contains(info.SupportedStreams, jcfg.Stream) {
		return nil, fmt.Errorf("store: StoreWriter %q는 스트림 %q를 지원하지 않는다 (%v)",
			info.Name, jcfg.Stream, info.SupportedStreams)
	}
	if info.MaxBatchRecords <= 0 {
		return nil, fmt.Errorf("%w: Info.MaxBatchRecords가 양수가 아니다 (%d)",
			ErrContractViolation, info.MaxBatchRecords)
	}
	reader, err := journal.OpenReader(jcfg, journal.ReaderConfig{Consumer: cfg.Consumer})
	if err != nil {
		return nil, err
	}
	// 세대를 모르는 채로 저장소에 넘기지 않는다(segment-format.md §8.1). writer가 스트림을 연 뒤라면 늘 있다.
	gen, err := reader.Generation()
	if err != nil {
		return nil, errors.Join(err, reader.Close())
	}
	r := newRunner(jcfg.Stream, reader, writer, info, cfg)
	r.batch.generation = gen.String()
	return r, nil
}

// newRunner는 열린 source로 런너를 만든다. 설정은 이미 검증됐다.
func newRunner(stream string, src source, writer StoreWriter, info Info, cfg RunnerConfig) *Runner {
	start := src.NextReadOffset()
	r := &Runner{
		cfg:             cfg,
		stream:          stream,
		writer:          writer,
		info:            info,
		src:             src,
		log:             cfg.Logger.With("stream", stream, "consumer", cfg.Consumer, "store", info.Name),
		maxBatchRecords: min(cfg.MaxBatchRecords, info.MaxBatchRecords),
		committed:       start,
		durable:         start,
		handedOut:       start,
	}
	// 커서 모드는 구현이 신고했을 때만 켠다. 신고하지 않은 옛 구현은 Fields를 받는다(store-writer.md §3.1.1).
	r.batch.cursorMode = info.UsesFieldCursor
	r.metrics = RunnerMetrics{
		Stream:              stream,
		Consumer:            cfg.Consumer,
		State:               StateIdle,
		CommittedNextOffset: start,
	}
	return r
}

// Metrics는 지금 지표의 사본을 돌려준다. 어느 goroutine에서 불러도 된다.
func (r *Runner) Metrics() RunnerMetrics {
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.metrics
}

// Close는 Run을 부르지 않은 런너의 자원(StoreWriter, reader)을 닫는다.
// Run을 부른 뒤에는 Run이 이미 닫았으므로 아무 일도 하지 않는다.
func (r *Runner) Close() error {
	if !r.ran.CompareAndSwap(false, true) {
		return nil
	}
	return errors.Join(r.writer.Close(), r.src.Close())
}

// Run은 ctx가 끝나거나 멈춰야 할 일이 생길 때까지 읽고·쓰고·커밋한다.
//
// 끝날 때는 언제나 Flush → 커밋 → StoreWriter.Close → reader.Close 순서로 정리하고, 그 오류를
// 삼키지 않고 함께 돌려준다 (C3 "종료").
//
// 반환:
//   - nil: ctx가 끝나 정상 종료했다. 상태는 StateClosed다.
//   - ErrRetryExhausted: 재시도 상한을 넘겼다. offset은 마지막 지속 위치에 머문다. 상태는 StateStopped다.
//   - ErrContractViolation: StoreWriter가 규약을 어겼다. 상태는 StateStopped다.
//   - 그 밖: Journal 읽기·커밋 오류(journal.ErrOffsetOutOfRange 등). 상태는 StateStopped다.
//
// 종료 정리에서 난 오류는 errors.Join으로 함께 붙는다. ctx 종료로 끝났더라도 종료 Flush가
// 실패하면 nil이 아니다.
func (r *Runner) Run(ctx context.Context) error {
	if !r.ran.CompareAndSwap(false, true) {
		return ErrAlreadyRun
	}
	now := r.cfg.Now()
	r.lastFlush, r.lastCommit, r.lastRetention, r.epsWindowStart, r.lastReadAt = now, now, now, now, now
	r.setState(StateRunning, nil)

	runErr := r.loop(ctx)
	if runErr != nil {
		r.setState(StateStopped, runErr)
		r.log.Error("store 소비자 런너가 멈췄다. offset은 지속된 위치에 머문다", "error", runErr,
			"committed_next_offset", r.committed)
	}
	shutdownErr := r.shutdown()
	if runErr == nil {
		if shutdownErr != nil {
			r.setState(StateStopped, shutdownErr)
		} else {
			r.setState(StateClosed, nil)
		}
	}
	return errors.Join(runErr, shutdownErr)
}

// loop는 Run의 본체다. ctx 종료는 nil, 그 밖의 멈춤은 오류로 돌려준다.
func (r *Runner) loop(ctx context.Context) error {
	for {
		if ctx.Err() != nil {
			return nil
		}
		if err := r.housekeeping(ctx); err != nil {
			return stopOrNil(ctx, err)
		}
		if err := r.fillBatch(ctx); err != nil {
			return stopOrNil(ctx, err)
		}
		if r.batch.empty() {
			// 아무것도 지나가지 않았다. 빈 배치는 Write로 넘기지 않는다.
			continue
		}
		if err := r.writeBatch(ctx); err != nil {
			return stopOrNil(ctx, err)
		}
	}
}

// stopOrNil은 ctx가 끝나서 생긴 오류를 정상 종료(nil)로 바꾼다.
// 재시도 대기나 Next 대기가 ctx로 끊긴 것은 멈춤이 아니라 종료 요청이다 — 처리 중이던 배치는
// 커밋하지 않았으므로 다음 시작 때 다시 받는다(최소 1회).
func stopOrNil(ctx context.Context, err error) error {
	if ctx.Err() != nil && (errors.Is(err, context.Canceled) || errors.Is(err, context.DeadlineExceeded)) {
		return nil
	}
	return err
}

// housekeeping은 배치 사이에 주기 작업을 한다: Flush, 커밋, 보관, lag 갱신.
func (r *Runner) housekeeping(ctx context.Context) error {
	now := r.cfg.Now()
	if r.writesSinceFlush && now.Sub(r.lastFlush) >= r.cfg.FlushInterval {
		if err := r.flush(ctx); err != nil {
			return err
		}
	}
	if err := r.maybeCommit(false); err != nil {
		return err
	}
	if r.retentionMore || now.Sub(r.lastRetention) >= r.cfg.RetentionInterval {
		r.applyRetention(ctx, now)
	}
	r.refreshLag()
	return nil
}

// fillBatch는 MaxBatchRecords·MaxBatchBytes를 채우거나 MaxBatchWait가 지날 때까지 읽는다.
//
// FLAG_SKIP_STORE 레코드는 배치에 넣지 않지만 offset은 지나간다(streams.md §2). 그래서
// 레코드가 하나도 없는 배치(모두 건너뜀)도 Write로 넘긴다 — 그래야 지속 위치가 그 구간을
// 넘어가고, 버퍼형 구현이 앞서 들고 있는 구간을 런너가 앞질러 커밋하지 않는다.
func (r *Runner) fillBatch(ctx context.Context) error {
	r.batch.reset(r.stream, r.src.NextReadOffset())
	// 배치 하나에 deadline 하나다. 레코드마다 만들지 않는다.
	batchCtx, cancel := context.WithTimeout(ctx, r.cfg.MaxBatchWait)
	defer cancel()

	var read, skipped, decodeErrors, expandMalformed uint64
	defer func() {
		if read > 0 {
			r.lastReadAt = r.cfg.Now()
		}
		r.addReadCounters(read, skipped, decodeErrors, expandMalformed)
	}()
	for r.batch.recordCount() < r.maxBatchRecords && r.batch.bytes() < r.cfg.MaxBatchBytes {
		if _, err := r.src.Next(batchCtx); err != nil {
			if ctx.Err() == nil && errors.Is(err, context.DeadlineExceeded) {
				break // 배치 시간이 다 됐다. 있는 만큼 보낸다.
			}
			return err
		}
		offset := r.src.Offset()
		read++
		r.batch.passed(offset, r.src.EventTimeUS())
		rec, err := r.batch.add(offset, r.src.RecordBytes())
		if err != nil {
			// CRC를 통과했는데 풀 수 없다. reader가 손상 레코드를 다루는 규칙(경고 + 건너뜀 +
			// 계수, segment-format.md §6)을 따른다. 멈추면 한 건 때문에 저장이 전부 선다.
			decodeErrors++
			r.log.Warn("레코드를 풀 수 없어 건너뛴다", "offset", offset, "error", err)
			continue
		}
		if rec.expandMalformed {
			// X2(expand.md §4.4): 경고하고 펼치지 않은 레코드로 저장한다. 한 건 때문에 멈추지 않는다.
			expandMalformed++
			r.log.Warn("펼치기 칸이 형식 위반이라 0으로 보고 저장한다", "offset", offset)
		}
		if rec.Flags&flagSkipStore != 0 {
			r.batch.drop()
			skipped++
		}
	}
	r.batch.seal()
	return nil
}

// writeBatch는 배치를 넘기고 결과에 따라 store-writer.md §5 표대로 처리한다.
func (r *Runner) writeBatch(ctx context.Context) error {
	batch := &r.batch.batch
	res, err := r.callWithRetry(ctx, "Write", func(ctx context.Context) (WriteResult, error) {
		return r.writer.Write(ctx, batch)
	})
	if err != nil {
		return err
	}
	// 받아 갔다. 이제 지속 위치가 batch.NextOffset까지 갈 수 있다.
	r.handedOut = batch.NextOffset
	r.pending = append(r.pending, pendingBatch{nextOffset: batch.NextOffset, lastEventTimeUS: r.batch.lastEventTimeUS})
	r.writesSinceFlush = true
	r.recordBatchWritten(res, len(batch.Records))
	return r.applyResult(res, "Write")
}

// flush는 Flush를 부르고 결과의 지속 위치를 반영한다.
func (r *Runner) flush(ctx context.Context) error {
	res, err := r.callWithRetry(ctx, "Flush", r.writer.Flush)
	r.lastFlush = r.cfg.Now()
	r.addFlush()
	if err != nil {
		return err
	}
	r.writesSinceFlush = false
	r.addFlushWritten(res)
	return r.applyResult(res, "Flush")
}

// callWithRetry는 op를 RETRY·오류가 아닐 때까지 다시 준다(store-writer.md §5).
//
// 커밋하지 않고 기다렸다 **같은 호출**을 다시 준다. 기다림은 지수 백오프이고 RetryAfter가 더
// 길면 그것을 따르되 RetryBackoffMax를 넘지 않는다 — 구현이 준 값으로 무한정 멈추지 않게 한다.
// MaxRetries번 다시 줘도 안 되면 ErrRetryExhausted다. ctx가 끝나면 ctx 오류다.
func (r *Runner) callWithRetry(ctx context.Context, what string,
	op func(context.Context) (WriteResult, error),
) (WriteResult, error) {
	for attempt := 0; ; attempt++ {
		res, err := op(ctx)
		if err == nil && res.Status != WriteRetry {
			if res.Status != WriteOK && res.Status != WritePartial {
				return res, fmt.Errorf("%w: %s가 모르는 Status %d를 돌려줬다", ErrContractViolation, what, res.Status)
			}
			if attempt > 0 {
				r.setState(StateRunning, nil)
			}
			return res, nil
		}
		if ctx.Err() != nil {
			return res, ctx.Err()
		}
		cause := err
		if cause == nil {
			cause = errors.New("RETRY")
		}
		if attempt >= r.cfg.MaxRetries {
			return res, fmt.Errorf("%w: %s가 %d번 다시 줘도 실패했다: %w", ErrRetryExhausted, what, attempt, cause)
		}
		wait := r.backoff(attempt, res.RetryAfter)
		r.setState(StateRetrying, cause)
		r.addRetry()
		r.log.Warn("저장소가 받지 못했다. 커밋하지 않고 같은 호출을 다시 준다",
			"call", what, "attempt", attempt+1, "wait", wait, "error", cause)
		if err := sleepCtx(ctx, wait); err != nil {
			return res, err
		}
	}
}

// backoff는 attempt번째 재시도 전에 기다릴 시간이다.
func (r *Runner) backoff(attempt int, retryAfter time.Duration) time.Duration {
	wait := r.cfg.RetryBackoffInitial
	for i := 0; i < attempt && wait < r.cfg.RetryBackoffMax; i++ {
		wait *= 2
	}
	wait = max(wait, retryAfter)
	return min(wait, r.cfg.RetryBackoffMax)
}

// applyResult는 OK·PARTIAL 결과의 지속 위치를 반영하고 거절 레코드를 남긴다.
func (r *Runner) applyResult(res WriteResult, what string) error {
	if res.Status == WritePartial || len(res.Rejected) > 0 {
		r.reportRejected(res.Rejected)
	}
	durable := res.DurableNextOffset
	if durable > r.handedOut {
		return fmt.Errorf("%w: %s가 지속 위치 %d를 돌려줬는데 넘겨준 것은 %d까지다",
			ErrContractViolation, what, durable, r.handedOut)
	}
	// 지금 지속 위치보다 앞이면 새로 지속된 것이 없다는 뜻이다. 되돌리지 않는다.
	// 아무것도 받지 않은 구현의 Flush는 시작 위치를 모르므로 0을 줄 수 있다(C3 결과 절 참고).
	if durable <= r.durable {
		return nil
	}
	r.durable = durable
	r.advancePending(durable)
	return r.maybeCommit(false)
}

// advancePending은 지속 위치가 지나간 배치를 pending에서 빼고 그 끝 event_time을 기억한다.
func (r *Runner) advancePending(durable uint64) {
	n := 0
	for n < len(r.pending) && r.pending[n].nextOffset <= durable {
		r.durableEventTimeUS = r.pending[n].lastEventTimeUS
		n++
	}
	if n > 0 {
		r.pending = append(r.pending[:0], r.pending[n:]...)
	}
}

// maybeCommit은 지속 위치가 커밋 위치보다 앞이면 offset 파일에 적는다.
//
// 비멱등 구현이면 나아갈 때마다, 멱등 구현이면 CommitInterval마다 적는다(store-writer.md §4.3).
// force면 주기와 무관하게 적는다(종료 때).
func (r *Runner) maybeCommit(force bool) error {
	if r.durable <= r.committed {
		return nil
	}
	now := r.cfg.Now()
	if !force && r.info.Idempotent && now.Sub(r.lastCommit) < r.cfg.CommitInterval {
		return nil
	}
	if err := r.src.CommitOffset(r.durable, r.durableEventTimeUS); err != nil {
		return fmt.Errorf("store: offset %d 커밋 실패: %w", r.durable, err)
	}
	r.committed, r.committedEventTimeUS = r.durable, r.durableEventTimeUS
	r.lastCommit = now
	r.mu.Lock()
	r.metrics.CommittedNextOffset = r.committed
	r.mu.Unlock()
	return nil
}

// reportRejected는 거절 레코드를 경고 로그와 지표에 남긴다 (store-writer.md §5, W1: v0는 여기까지).
func (r *Runner) reportRejected(rejected []RejectedRecord) {
	for i, rej := range rejected {
		if i == maxLoggedRejects {
			r.log.Warn("거절 레코드가 더 있다. 나머지는 수만 남긴다", "remaining", len(rejected)-i)
			break
		}
		version, found := r.batch.schemaVersionOf(rej.Offset)
		attrs := []any{"offset", rej.Offset, "reason", rej.Reason}
		if found {
			attrs = append(attrs, "schema_version", version)
		}
		r.log.Warn("저장소가 레코드를 영구히 거절했다", attrs...)
	}
	r.mu.Lock()
	r.metrics.RecordsRejected += uint64(len(rejected))
	r.mu.Unlock()
}

// applyRetention은 ApplyRetention을 한 번 부른다.
//
// 실패해도 런너를 멈추지 않는다: 보관 삭제가 늦어지는 것은 저장소 디스크 문제이고, 그 때문에
// 수신 데이터 저장까지 세우면 Journal이 쌓여 유실로 번진다(streams.md §3.2). 경고 + 지표로
// 남기고 다음 주기에 다시 부른다.
func (r *Runner) applyRetention(ctx context.Context, now time.Time) {
	res, err := r.writer.ApplyRetention(ctx, now)
	r.lastRetention = now
	r.mu.Lock()
	defer r.mu.Unlock()
	r.metrics.RetentionRuns++
	if err != nil {
		r.retentionMore = false
		r.metrics.RetentionErrors++
		r.metrics.RetentionActive = false
		r.log.Warn("보관 삭제 실패. 다음 주기에 다시 부른다", "error", err)
		return
	}
	r.retentionMore = res.More
	r.metrics.RetentionActive = res.More
	r.metrics.RetentionDeletedRecords += res.DeletedRecords
	r.metrics.RetentionDeletedBytes += res.DeletedBytes
}

// refreshLag는 head를 다시 읽어 lag 지표를 갱신한다. head를 못 읽으면 직전 값을 둔다
// — lag은 정보값이고, 읽기 자체가 실패하면 다음 Next가 오류를 낸다.
func (r *Runner) refreshLag() {
	head, err := r.src.HeadNextOffset()
	now := r.cfg.Now()
	r.mu.Lock()
	defer r.mu.Unlock()
	if err == nil {
		r.metrics.HeadNextOffset = head
	}
	r.metrics.LagRecords = 0
	if r.metrics.HeadNextOffset > r.committed {
		r.metrics.LagRecords = r.metrics.HeadNextOffset - r.committed
	}
	r.metrics.LagSeconds = 0
	if r.committedEventTimeUS > 0 {
		if delta := now.UnixMicro() - r.committedEventTimeUS; delta > 0 {
			r.metrics.LagSeconds = float64(delta) / 1e6
		}
	}
	r.updateEPSLocked(now)
	r.checkReadStallLocked(now)
}

// readStallAfter는 head가 앞서 있는데 이만큼 한 건도 못 읽으면 멈춤으로 보는 시간이다.
// 배치 대기(MaxBatchWait)·재시도 백오프보다 충분히 길게 잡아 정상 대기를 멈춤으로 오인하지 않는다.
const readStallAfter = time.Minute

// checkReadStallLocked는 읽을 것이 있는데 읽지 못하는 상태를 경고·지표로 드러낸다. r.mu를 잡고 부른다.
//
// reader가 오류 없이 "읽을 것이 없다"만 되풀이하면 런너는 멈추지도 로그를 남기지도 않는다
// (I1 D1 측정: 저장이 2만 건에서 15분 동안 조용히 멈췄다). 원인과 무관하게 증상을 잡는다.
func (r *Runner) checkReadStallLocked(now time.Time) {
	next := r.src.NextReadOffset()
	stalled := r.metrics.HeadNextOffset > next && now.Sub(r.lastReadAt) >= readStallAfter
	if stalled && !r.metrics.ReadStalled {
		r.log.Warn("head가 앞서 있는데 Journal에서 레코드를 읽지 못하고 있다",
			"next_read_offset", next, "head_next_offset", r.metrics.HeadNextOffset,
			"since_last_read", now.Sub(r.lastReadAt).Round(time.Second))
	} else if !stalled && r.metrics.ReadStalled {
		r.log.Info("Journal 읽기가 다시 진행한다", "next_read_offset", next)
	}
	r.metrics.ReadStalled = stalled
}

// shutdown은 Flush 한 번 → 커밋 → StoreWriter.Close → reader.Close다. 오류를 모두 모은다.
//
// Flush는 재시도하지 않는다. 종료를 오래 붙잡지 않기 위해서이고, 실패해도 커밋하지 않은
// 구간은 다음 시작 때 다시 받으므로 잃지 않는다(최소 1회).
func (r *Runner) shutdown() error {
	ctx, cancel := context.WithTimeout(context.Background(), r.cfg.ShutdownTimeout)
	defer cancel()

	var errs []error
	res, err := r.writer.Flush(ctx)
	r.addFlush()
	switch {
	case err != nil:
		errs = append(errs, fmt.Errorf("store: 종료 Flush 실패: %w", err))
	case res.Status == WriteRetry:
		errs = append(errs, errors.New("store: 종료 Flush가 RETRY를 돌려줬다. 커밋하지 않은 구간은 다음 시작 때 다시 받는다"))
	case res.Status != WriteOK && res.Status != WritePartial:
		errs = append(errs, fmt.Errorf("%w: 종료 Flush가 모르는 Status %d를 돌려줬다", ErrContractViolation, res.Status))
	default:
		r.addFlushWritten(res)
		if err := r.applyResult(res, "Flush"); err != nil {
			errs = append(errs, err)
		}
	}
	if err := r.maybeCommit(true); err != nil {
		errs = append(errs, err)
	}
	if err := r.writer.Close(); err != nil {
		errs = append(errs, fmt.Errorf("store: StoreWriter.Close 실패: %w", err))
	}
	if err := r.src.Close(); err != nil {
		errs = append(errs, fmt.Errorf("store: reader Close 실패: %w", err))
	}
	r.refreshLagAfterClose()
	return errors.Join(errs...)
}

// refreshLagAfterClose는 닫힌 뒤 마지막 커밋 위치로 lag을 맞춘다. head는 다시 읽지 않는다.
func (r *Runner) refreshLagAfterClose() {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.metrics.CommittedNextOffset = r.committed
	r.metrics.LagRecords = 0
	if r.metrics.HeadNextOffset > r.committed {
		r.metrics.LagRecords = r.metrics.HeadNextOffset - r.committed
	}
}

// --- 지표 갱신 ----------------------------------------------------------------

func (r *Runner) setState(state RunnerState, cause error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.metrics.State = state
	if cause != nil {
		r.metrics.LastError = cause.Error()
	}
}

func (r *Runner) addReadCounters(read, skipped, decodeErrors, expandMalformed uint64) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.metrics.RecordsRead += read
	r.metrics.RecordsSkipped += skipped
	r.metrics.DecodeErrors += decodeErrors
	r.metrics.ExpandMalformed += expandMalformed
}

func (r *Runner) recordBatchWritten(res WriteResult, records int) {
	written := uint64(max(res.Written, 0))
	r.epsWindowRecords += written
	r.mu.Lock()
	defer r.mu.Unlock()
	r.metrics.Batches++
	r.metrics.LastBatchRecords = records
	r.metrics.RecordsWritten += written
	r.updateEPSLocked(r.cfg.Now())
}

// updateEPSLocked는 1초 이상 지난 구간이 있으면 WriteEPS를 다시 계산한다. r.mu를 잡고 부른다.
func (r *Runner) updateEPSLocked(now time.Time) {
	elapsed := now.Sub(r.epsWindowStart)
	if elapsed < time.Second {
		return
	}
	r.metrics.WriteEPS = float64(r.epsWindowRecords) / elapsed.Seconds()
	r.epsWindowRecords = 0
	r.epsWindowStart = now
}

// addFlushWritten은 Flush가 지속시킨 레코드 수를 RecordsWritten에 더한다. 버퍼형 구현은
// Write에서 0을, Flush에서 실제 수를 돌려주므로 둘을 합쳐야 저장 건수가 맞는다.
func (r *Runner) addFlushWritten(res WriteResult) {
	written := uint64(max(res.Written, 0))
	r.epsWindowRecords += written
	r.mu.Lock()
	defer r.mu.Unlock()
	r.metrics.RecordsWritten += written
}

func (r *Runner) addRetry() {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.metrics.Retries++
}

func (r *Runner) addFlush() {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.metrics.Flushes++
}

// sleepCtx는 d만큼 기다린다. ctx가 먼저 끝나면 ctx 오류다.
func sleepCtx(ctx context.Context, d time.Duration) error {
	timer := time.NewTimer(d)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-timer.C:
		return nil
	}
}
