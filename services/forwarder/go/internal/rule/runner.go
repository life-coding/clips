package rule

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"math/rand/v2"
	"sync"
	"sync/atomic"
	"time"

	journal "github.com/life-coding/clips/journal/go"
	"github.com/life-coding/clips/journal/go/format"
	"github.com/life-coding/clips/services/forwarder/go/internal/metrics"
	"github.com/life-coding/clips/services/forwarder/go/internal/msgfmt"
	"github.com/life-coding/clips/services/forwarder/go/internal/record"
	"github.com/life-coding/clips/services/forwarder/go/internal/snapshot"
	"github.com/life-coding/clips/services/forwarder/go/internal/transport"
)

// 배치·확정·재연결 상수.
const (
	// commitInterval은 위치 확정 주기다(forwarding.md §4.3 "다음 확정 시점(1초)").
	commitInterval = time.Second
	// linger는 배치를 채우며 기다리는 최대 시간이다. 레코드가 드물 때 지연을 묶는다(FW-N6 5초 목표보다 한참 작다).
	linger = 100 * time.Millisecond
	// maxBatchRecords·maxBatchBytes는 배치 하나의 상한이다. 쓰기 한 번(syscall 하나)에 담을 양이다.
	maxBatchRecords = 2048
	maxBatchBytes   = 512 << 10
	// backoffMin·backoffMax는 재연결 간격이다(§4.4: 1초 → 2 → 4 … 최대 30초 + 무작위 흔들기).
	backoffMin = time.Second
	backoffMax = 30 * time.Second
	// autoCatchupMinEPS는 따라잡기 상한 자동값의 바닥이다(FW-R9: 평소 전송률의 3배, 최소 1만 EPS — 추정값).
	autoCatchupMinEPS = 10000
	autoCatchupFactor = 3
	// catchingUpLagSeconds는 "따라잡는 중" 상태로 볼 적체다. FW-N6 지연 목표 5초를 넘으면 평상 전송이 아니다(추정값).
	catchingUpLagSeconds = 5
	maxGaps              = 20
)

// HoldSource는 Journal 보류(hold) 한도 사용률을 준다(streams.md §3.4, FW-D1, ops-metrics.yaml hold_ratio).
// 구현은 internal/hold.Source다. nil이면 hold_ratio는 null(모름)이다. 지표 수집 고루틴에서 불린다.
type HoldSource interface {
	HoldRatio(stream, consumer string) (ratio float64, ok bool)
}

// Options는 러너 공통 설정이다.
type Options struct {
	// JournalConfig는 스트림의 Journal 설정을 준다(data.journal.* → journal.LoadConfig).
	JournalConfig func(stream string) (journal.Config, error)
	Logger        *slog.Logger
	Hold          HoldSource
}

// Runner는 규칙 하나의 전송 고루틴이다. Start로 만들고 Stop으로 끝낸다.
//
// 동시성: Update·Stop·View는 다른 고루틴(설정 적용·지표 수집)에서 부른다. 데이터 경로 상태는 run 고루틴만 만진다.
type Runner struct {
	opt     Options
	log     *slog.Logger
	pending atomic.Pointer[Compiled]
	cancel  context.CancelFunc
	done    chan struct{}
	m       ruleMetrics
	id      int64
	stream  string

	// --- run 고루틴 전용 ---
	view       record.View
	pick       Picker
	msg        []byte
	batch      []byte
	bounds     []int
	recvTimes  []int64
	batchRecs  int
	batchEnd   uint64 // 배치를 다 읽은 뒤의 NextReadOffset
	batchEvent int64
	// committed는 확정한 next offset(offset 파일과 같다), candidate는 다음 확정 시점에 확정할 위치(§4.3).
	committed      uint64
	committedEvent int64
	written        uint64
	writtenEvent   int64
	candidate      uint64
	candidateEvent int64
	candidateSet   bool
	lastCommit     time.Time
	// 따라잡기 상한(FW-R9): 1초 창에서 읽은 레코드 수.
	windowStart time.Time
	windowCount int64
	ingestEPS   float64
	lastHead    uint64
	lastHeadAt  time.Time
	throttled   bool
}

// Start는 규칙 러너를 띄운다. parent가 끝나거나 Stop을 부르면 멈춘다.
func Start(parent context.Context, c *Compiled, opt Options) *Runner {
	if opt.Logger == nil {
		opt.Logger = slog.Default()
	}
	ctx, cancel := context.WithCancel(parent)
	r := &Runner{
		opt: opt, cancel: cancel, done: make(chan struct{}), id: c.Rule.RuleID, stream: c.Rule.Stream,
		log: opt.Logger.With("rule_id", c.Rule.RuleID, "consumer", snapshot.ConsumerName(c.Rule.RuleID)),
	}
	r.m.init(c.Rule.RuleID, c.Dest.Protocol == "udp")
	r.pending.Store(c)
	go r.run(ctx)
	return r
}

// Update는 바뀐 규칙을 넘긴다. 러너가 **다음 배치 경계에서** 바꿔 끼운다(위치 유지, forwarding.md §4.9 "적용").
// 대상·TLS 자료가 바뀌었으면 연결을 다시 맺고 마지막 확정 위치부터 새 대상으로 이어 보낸다(FW-R14).
func (r *Runner) Update(c *Compiled) { r.pending.Store(c) }

// Stream은 러너가 읽는 스트림이다(만든 뒤 바뀌지 않는다 — 스트림이 바뀐 규칙은 새 러너로 바꾼다).
func (r *Runner) Stream() string { return r.stream }

// Stop은 러너를 멈추고 고루틴이 끝날 때까지 기다린다. 확정하지 않은 구간은 다음에 다시 보낸다(최소 1회).
func (r *Runner) Stop() {
	r.cancel()
	<-r.done
}

// View는 지표를 돌려준다. window는 비율 계산 창이다. 수집 고루틴 하나에서만 부른다.
func (r *Runner) View(window time.Duration) (metrics.RuleView, metrics.ConsumerLag) {
	return r.m.view(window, r.opt.Hold, r.stream)
}

// errReconnect는 대상·TLS 자료가 바뀌어 연결을 다시 맺어야 한다는 뜻이다(오류가 아니다).
var errReconnect = errors.New("대상이 바뀌었다")

func (r *Runner) run(ctx context.Context) {
	defer close(r.done)
	cur := r.pending.Swap(nil)
	var reader *journal.StreamReader
	defer func() {
		if reader != nil {
			if err := reader.Close(); err != nil {
				r.log.Warn("Journal reader를 닫지 못했다", "err", err)
			}
		}
	}()
	backoff := backoffMin
	for ctx.Err() == nil {
		if p := r.pending.Swap(nil); p != nil {
			cur = p
		}
		if reader == nil {
			var err error
			reader, err = r.openReader(cur.Rule.Stream)
			if err != nil {
				r.m.fail(transport.CategoryWriteFailed, "Journal을 열지 못했습니다", false)
				r.log.Error("Journal reader를 열지 못했다", "err", err)
				if !sleep(ctx, jitter(backoff)) {
					return
				}
				backoff = min(backoff*2, backoffMax)
				continue
			}
		}
		dialCtx, cancel := context.WithTimeout(ctx, transport.DialTimeout)
		conn, err := transport.Dial(dialCtx, &cur.Dest)
		cancel()
		if err != nil {
			if ctx.Err() != nil {
				return
			}
			r.disconnected(err, backoff)
			r.probeGap(cur.Rule.Stream)
			if !sleep(ctx, jitter(backoff)) {
				return
			}
			backoff = min(backoff*2, backoffMax)
			continue
		}
		r.m.connected()
		backoff = backoffMin
		err = r.pump(ctx, reader, conn, &cur)
		if cerr := conn.Close(); cerr != nil && err == nil {
			err = cerr
		}
		if ctx.Err() != nil {
			return
		}
		// 연결을 버렸다. 소켓에 썼지만 확정하지 않은 구간은 대상에 갔는지 모른다 → 마지막 확정 위치로 되돌려 다시 보낸다(§4.3 재연결).
		if serr := r.rewind(reader); serr != nil {
			if !errors.Is(serr, errReopen) {
				r.log.Error("확정 위치로 되돌리지 못했다. reader를 다시 연다", "err", serr)
			}
			if cerr := reader.Close(); cerr != nil {
				r.log.Warn("Journal reader를 닫지 못했다", "err", cerr)
			}
			reader = nil
		}
		if errors.Is(err, errReconnect) {
			continue
		}
		r.disconnected(err, backoff)
		if !sleep(ctx, jitter(backoff)) {
			return
		}
		backoff = min(backoff*2, backoffMax)
	}
}

func (r *Runner) disconnected(err error, backoff time.Duration) {
	var te *transport.Error
	msg := "대상에 보내지 못했습니다"
	if errors.As(err, &te) {
		msg = te.Msg
	}
	r.m.fail(transport.Category(err), msg, true)
	r.log.Warn("전송 대상 연결이 끊겼다. 다시 연결한다", "category", transport.Category(err), "retry_in", backoff.String())
}

// openReader는 소비자 forward-<id>의 reader를 연다. offset 파일이 없으면(새 규칙) 시작 위치 latest(FW-D6)를 바로 확정해
// 파일을 만든다 — 그래야 재시작해도 "저장한 순간 이후"부터 이어 가고, 보류 소비자로 잡힌다(streams.md §3.4).
//
// on_out_of_range = skip(streams.md §3.5, FW-D2): 확정 위치가 지워져 범위 밖이어도 열기는 성공하고 위치는 그대로다. 첫 Next가
// 잃은 구간 알림(*journal.GapError)을 돌려주고, pump가 그것을 기록한 뒤 건너뛴 위치를 확정한다(onGap).
func (r *Runner) openReader(stream string) (*journal.StreamReader, error) {
	cfg, err := r.opt.JournalConfig(stream)
	if err != nil {
		return nil, err
	}
	consumer := snapshot.ConsumerName(r.id)
	reader, err := journal.OpenReader(cfg, journal.ReaderConfig{
		Consumer: consumer, Start: journal.StartLatest, OnOutOfRange: journal.OutOfRangeSkip,
	})
	if err != nil {
		return nil, err
	}
	off, found, err := journal.ReadConsumerOffset(cfg, consumer)
	if err != nil {
		return nil, errors.Join(err, reader.Close())
	}
	r.committed, r.committedEvent = reader.NextReadOffset(), 0
	if found {
		r.committedEvent = off.LastEventTimeUS
	} else if err := reader.CommitOffset(r.committed, 0); err != nil {
		return nil, errors.Join(err, reader.Close())
	}
	r.written, r.writtenEvent = r.committed, r.committedEvent
	r.candidateSet = false
	r.lastCommit = time.Now()
	return reader, nil
}

// errReopen은 확정 위치가 지워져 SeekToOffset이 거절했다는 뜻이다. reader를 다시 열면(skip) 첫 Next가 잃은 구간을 알린다.
var errReopen = errors.New("확정 위치가 지워졌다. reader를 다시 연다")

// rewind는 reader를 마지막 확정 위치로 되돌린다. 그 위치가 지워졌으면 errReopen이다 — SeekToOffset은 skip이어도 범위 밖을
// 거절하므로(위치 불변), reader를 다시 열어 Journal이 잃은 구간 알림(세대·근사 시각 포함)을 주게 한다.
func (r *Runner) rewind(reader *journal.StreamReader) error {
	r.written, r.writtenEvent = r.committed, r.committedEvent
	r.candidateSet = false
	err := reader.SeekToOffset(r.committed)
	if errors.Is(err, journal.ErrOffsetOutOfRange) {
		return errReopen
	}
	return err
}

// onGap은 Journal의 잃은 구간 알림을 기록한다(FW-D2, streams.md §3.5). reader는 이미 gap.ToOffset에 있다.
//
// 확정은 여기서 바로 하지 않는다: written을 ToOffset으로 옮겨 두면 다음 확정 시점(tick)이 확정한다 — 기록(지표)이 확정보다
// 먼저라는 §3.5 순서를 지키고, 그 사이 죽으면 다시 열 때 같은 구간을 다시 받아 (세대, from_offset)으로 합친다(최소 1회 보고).
// 잃은 구간 바로 앞까지 쓴 배치의 "확정은 다음 주기"(TCP §4.3) 규칙도 그대로 지킨다.
func (r *Runner) onGap(gap journal.Gap) {
	if gap.ToOffset <= gap.FromOffset {
		return
	}
	r.m.addGap(gap)
	r.log.Error("전송하지 못한 구간이 Journal에서 지워졌다. 남은 가장 오래된 위치에서 이어 간다",
		"from_offset", gap.FromOffset, "to_offset", gap.ToOffset, "records", gap.RecordCount)
	if gap.ToOffset > r.written {
		// 마지막 레코드 시각은 모른다(0). 잃은 구간 뒤 첫 레코드를 보내면 그 시각으로 바뀐다.
		r.written, r.writtenEvent = gap.ToOffset, 0
	}
}

// probeGap은 대상이 끊긴 동안 확정 위치가 지워졌는지 본다. 끊김이 보류 한도를 넘기면 대상이 돌아올 때까지 reader가 잃은 구간을
// 알아채지 못한다 — 그동안에도 "잃은 구간 발생"(FW-R10·FW-D11 기본 알람)이 보이도록 지금 아는 만큼 기록한다. 대상이 돌아와
// reader가 같은 구간을 알리면 (세대, from_offset)이 같아 하나로 합쳐진다(to_offset은 큰 쪽).
func (r *Runner) probeGap(stream string) {
	cfg, err := r.opt.JournalConfig(stream)
	if err != nil {
		return // 열기 실패는 run이 이미 보고한다
	}
	earliest, err := journal.EarliestOffset(cfg)
	if err != nil || earliest <= r.committed {
		return
	}
	gap := journal.Gap{
		Stream: stream, Consumer: snapshot.ConsumerName(r.id), FromOffset: r.committed, ToOffset: earliest,
		RecordCount: earliest - r.committed, FromTimeUS: r.committedEvent, DetectedTimeUS: time.Now().UnixMicro(),
	}
	if g, gerr := journal.ReadGeneration(cfg); gerr == nil {
		gap.Generation, gap.GenerationKnown = g, true
	}
	r.m.addGap(gap)
}

// pump는 연결 하나가 살아 있는 동안 배치를 읽고 쓴다. 오류·ctx 끝·대상 변경에서 돌아온다.
func (r *Runner) pump(ctx context.Context, reader *journal.StreamReader, conn *transport.Conn, cur **Compiled) error {
	datagram := conn.Datagram()
	for {
		if p := r.pending.Swap(nil); p != nil {
			changed := !(*cur).sameConnection(p)
			*cur = p // 범위·형식은 다음 배치부터(§4.9 "배치 경계 교체")
			if changed {
				return errReconnect
			}
		}
		if err := r.throttle(ctx, *cur); err != nil {
			return err
		}
		readErr := r.fill(ctx, reader, *cur)
		if len(r.bounds) > 0 {
			failed, err := conn.Write(r.batch, r.bounds)
			if err != nil && !datagram {
				return err
			}
			r.accountSent(failed)
			if err != nil {
				// UDP: 최선 노력이다. 실패한 데이터그램은 세고 넘어간다(FW-D3). ICMP 도달 불가는 믿을 수 없다(§4.3).
				r.m.fail(transport.Category(err), "UDP 데이터그램을 보내지 못했습니다", false)
			}
		}
		if r.batchRecs > 0 {
			r.written, r.writtenEvent = r.batchEnd, r.batchEvent
		}
		if gap, ok := journal.AsGap(readErr); ok {
			// 배치(잃은 구간 앞까지 읽은 것)를 먼저 보냈다. 이제 구간을 기록하고 이어 읽는다 — 연결은 그대로다.
			r.onGap(gap)
			readErr = nil
		}
		if readErr != nil {
			return readErr
		}
		r.tick(reader, datagram)
	}
}

// fill은 배치 하나를 채운다. linger가 지나거나 상한에 닿으면 돌아온다. 읽기 오류(범위 초과 등)를 돌려준다.
func (r *Runner) fill(ctx context.Context, reader *journal.StreamReader, c *Compiled) error {
	r.batch, r.bounds, r.recvTimes, r.batchRecs = r.batch[:0], r.bounds[:0], r.recvTimes[:0], 0
	bctx, cancel := context.WithTimeout(ctx, linger)
	defer cancel()
	limit := r.windowLimit(c)
	for r.batchRecs < maxBatchRecords && len(r.batch) < maxBatchBytes {
		if limit > 0 && r.windowCount >= limit {
			r.throttled = true
			break
		}
		ok, err := reader.Next(bctx)
		if err != nil {
			if _, isGap := journal.AsGap(err); isGap {
				return err // 모은 배치를 먼저 보내고 pump가 기록한다
			}
			if ctx.Err() == nil && errors.Is(err, context.DeadlineExceeded) {
				break // 더 읽을 것이 없다. 모은 만큼 보낸다
			}
			if errors.Is(err, context.Canceled) || errors.Is(err, context.DeadlineExceeded) {
				return ctx.Err()
			}
			return fmt.Errorf("journal 읽기: %w", err)
		}
		if !ok {
			break
		}
		r.batchRecs++
		r.windowCount++
		r.batchEnd, r.batchEvent = reader.NextReadOffset(), reader.EventTimeUS()
		r.add(c, reader.RecordBytes(), reader.Offset())
	}
	return nil
}

// add는 레코드 하나를 거르고 형식을 입혀 배치에 붙인다. 할당하지 않는다(버퍼 재사용).
func (r *Runner) add(c *Compiled, rec []byte, offset uint64) {
	v := &r.view
	if err := v.Parse(rec); err != nil {
		// CRC를 지난 레코드라 생산자 버그일 때만 생긴다. 보낼 수 없으므로 범위 밖으로 센다.
		r.m.filtered.Add(1)
		return
	}
	out, outOffset, send, filtered := r.pick.Pick(c, v, rec, offset)
	if filtered {
		r.m.filtered.Add(1)
	}
	if send {
		r.emit(c, out, outOffset)
	}
}

// emit은 레코드 하나에 형식을 입혀 배치에 붙인다.
func (r *Runner) emit(c *Compiled, v *record.View, offset uint64) {
	r.msg = c.Encoder.Append(r.msg[:0], v, offset)
	var res msgfmt.FrameResult
	r.batch, res = c.Framer.Append(r.batch, r.msg)
	r.bounds = append(r.bounds, len(r.batch))
	r.recvTimes = append(r.recvTimes, v.RecvTimeUS)
	if res.Truncated {
		r.m.truncated.Add(1)
	}
	if res.Sanitized {
		r.m.sanitized.Add(1)
	}
}

func (r *Runner) accountSent(failed int) {
	sent := len(r.bounds) - failed
	r.m.sentRecords.Add(uint64(max(sent, 0))) //nolint:gosec // 음수가 아니다
	r.m.sentBytes.Add(uint64(len(r.batch)))   //nolint:gosec // 길이는 음수가 아니다
	nowUS := time.Now().UnixMicro()
	for _, recv := range r.recvTimes {
		if recv > 0 {
			r.m.latency.Observe(float64(nowUS-recv) / 1000)
		}
	}
}

// tick은 확정 주기마다 위치를 확정하고 적체를 잰다.
//
// TCP·TLS(§4.3): 배치를 소켓에 다 쓴 뒤 연결이 건강한 채로 다음 확정 시점을 지나면 그 배치 끝을 확정한다 — 그래서 확정은
// "지난 주기에 쓴 위치(candidate)"다. 끊기기 직전 커널 송신 버퍼에 있던 것은 갔는지 모르므로 다시 보낸다(최소 1회).
// UDP: 보낸 뒤 바로 확정한다(최선 노력). 배치마다 확정 파일을 쓰지 않고 주기마다 쓴다 — 확정은 임시 파일 + 이름 바꾸기라
// 초당 수십 번이면 디스크 쓰기가 늘고, 재시작 때 다시 보내는 양은 1초분뿐이다.
func (r *Runner) tick(reader *journal.StreamReader, datagram bool) {
	now := time.Now()
	if now.Sub(r.lastCommit) < commitInterval {
		return
	}
	r.lastCommit = now
	target, event, ok := r.written, r.writtenEvent, datagram
	if !datagram {
		target, event, ok = r.candidate, r.candidateEvent, r.candidateSet
		r.candidate, r.candidateEvent, r.candidateSet = r.written, r.writtenEvent, true
	}
	if ok && target > r.committed {
		if err := reader.CommitOffset(target, event); err != nil {
			// 확정을 못 해도 전송은 계속한다. 다음 주기에 다시 확정한다(재시작 때 다시 보내는 양이 늘 뿐이다).
			r.log.Warn("전송 위치를 확정하지 못했다", "err", err)
		} else {
			r.committed, r.committedEvent = target, event
		}
	}
	lagRecords, lagSeconds, err := reader.Lag()
	if err == nil {
		head := reader.NextReadOffset() + lagRecords
		r.measureIngest(head, now)
		r.m.setLag(r.committed, head, lagRecords, lagSeconds)
		state := metrics.StateSending
		if r.throttled || lagSeconds > catchingUpLagSeconds {
			state = metrics.StateCatchingUp
		}
		r.m.setState(state)
	}
	r.throttled = false
}

// measureIngest는 Journal head 증가율(= 수신률)을 잰다. 따라잡기 상한 자동값의 "평소 전송률"로 쓴다(FW-R9 — 추정: 평소에는 받는
// 만큼 보내므로 수신률을 평소 전송률로 본다).
func (r *Runner) measureIngest(head uint64, now time.Time) {
	if !r.lastHeadAt.IsZero() && head >= r.lastHead {
		dt := now.Sub(r.lastHeadAt).Seconds()
		if dt > 0 {
			rate := float64(head-r.lastHead) / dt
			// 지수 이동 평균(반감 약 10초). 순간 폭주로 상한이 튀지 않게 한다.
			r.ingestEPS = 0.93*r.ingestEPS + 0.07*rate
		}
	}
	r.lastHead, r.lastHeadAt = head, now
}

// windowLimit은 이번 1초 창의 읽기 상한이다(FW-R9). 0이면 제한하지 않는다.
func (r *Runner) windowLimit(c *Compiled) int64 {
	now := time.Now()
	if now.Sub(r.windowStart) >= time.Second {
		r.windowStart, r.windowCount = now, 0
	}
	if c.Rule.CatchupMaxEPS > 0 {
		return c.Rule.CatchupMaxEPS
	}
	return max(int64(autoCatchupMinEPS), int64(r.ingestEPS*autoCatchupFactor))
}

// throttle은 창의 상한에 닿았으면 창이 끝날 때까지 쉰다.
func (r *Runner) throttle(ctx context.Context, c *Compiled) error {
	limit := r.windowLimit(c)
	if limit <= 0 || r.windowCount < limit {
		return nil
	}
	wait := time.Second - time.Since(r.windowStart)
	if wait > 0 && !sleep(ctx, wait) {
		return ctx.Err()
	}
	return nil
}

func sleep(ctx context.Context, d time.Duration) bool {
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-ctx.Done():
		return false
	case <-t.C:
		return true
	}
}

// jitter는 재연결 간격을 ±20% 흔든다. 여러 규칙이 한꺼번에 몰리지 않게(§4.4). 통계용이라 일반 난수로 충분하다.
func jitter(d time.Duration) time.Duration {
	f := 0.8 + 0.4*rand.Float64() //nolint:gosec // 보안 용도가 아니다(재연결 흔들기)
	return time.Duration(float64(d) * f)
}

// ---------- 지표 ----------

type ruleMetrics struct {
	sentRecords, sentBytes, sendErrors atomic.Uint64
	truncated, sanitized, filtered     atomic.Uint64
	gapsTotal                          atomic.Uint64
	latency                            metrics.Latency

	mu           sync.Mutex
	id           int64
	udp          bool
	state        string
	lastError    *string
	lastErrorAt  *string
	disconnected *time.Time
	gaps         []gapEntry
	committed    uint64
	head         uint64
	lagRecords   uint64
	lagSeconds   float64
	lagKnown     bool
	prevRecords  uint64
	prevBytes    uint64
}

func (m *ruleMetrics) init(id int64, udp bool) {
	m.id, m.udp, m.state = id, udp, metrics.StateReconnecting
}

func (m *ruleMetrics) connected() {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.disconnected = nil
	m.state = metrics.StateSending
}

// fail은 실패를 센다. disconnect가 true면 대상 끊김이다(UDP는 끊김을 알 수 없어 disconnected_since를 두지 않는다 — §4.3).
func (m *ruleMetrics) fail(category, msg string, disconnect bool) {
	m.sendErrors.Add(1)
	now := time.Now().UTC()
	m.mu.Lock()
	defer m.mu.Unlock()
	line := category + ": " + msg
	at := now.Format(time.RFC3339Nano)
	m.lastError, m.lastErrorAt = &line, &at
	if disconnect {
		m.state = metrics.StateReconnecting
		if m.disconnected == nil && !m.udp {
			m.disconnected = &now
		}
	}
}

func (m *ruleMetrics) setState(s string) {
	m.mu.Lock()
	m.state = s
	m.mu.Unlock()
}

func (m *ruleMetrics) setLag(committed, head, lagRecords uint64, lagSeconds float64) {
	m.mu.Lock()
	m.committed, m.head, m.lagRecords, m.lagSeconds, m.lagKnown = committed, head, lagRecords, lagSeconds, true
	m.mu.Unlock()
}

// gapEntry는 보고한 잃은 구간 하나와 합치기 키(세대)다.
type gapEntry struct {
	view       metrics.Gap
	generation format.Generation // 모르면 0 — 그때는 from_offset만으로 합친다
}

// addGap은 잃은 구간을 더한다. 같은 (세대, from_offset)이면 큰 to_offset으로 합친다(streams.md §3.5, ops-metrics.yaml
// JournalGap — 최소 1회 보고라 같은 구간이 다시 온다). 세대를 모르는 쪽(0)은 from_offset만 같아도 같은 구간으로 본다.
//
// 세대는 합치기 키이면서 응답 칸이다 — JournalGap.generation은 16바이트 세대를 소문자 16진수 32자로 쓴다(S29, segment-format.md §8.1).
func (m *ruleMetrics) addGap(gap journal.Gap) {
	gen := format.Generation{}
	if gap.GenerationKnown {
		gen = gap.Generation
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	for i := range m.gaps {
		e := &m.gaps[i]
		if e.view.FromOffset != gap.FromOffset || (!e.generation.IsZero() && !gen.IsZero() && e.generation != gen) {
			continue
		}
		if gap.ToOffset > e.view.ToOffset {
			e.view.ToOffset, e.view.Records = gap.ToOffset, gap.ToOffset-gap.FromOffset
			e.view.ToTime = usTime(gap.ToTimeUS)
		}
		if e.generation.IsZero() && !gen.IsZero() {
			e.generation = gen
			e.view.Generation = generationText(gen)
		}
		if e.view.FromTime == nil {
			e.view.FromTime = usTime(gap.FromTimeUS)
		}
		if e.view.ToTime == nil {
			e.view.ToTime = usTime(gap.ToTimeUS)
		}
		return
	}
	m.gapsTotal.Add(1)
	detected := time.Now()
	if gap.DetectedTimeUS > 0 {
		detected = time.UnixMicro(gap.DetectedTimeUS)
	}
	e := gapEntry{generation: gen, view: metrics.Gap{
		Generation: generationText(gen), FromOffset: gap.FromOffset, ToOffset: gap.ToOffset, Records: gap.ToOffset - gap.FromOffset,
		FromTime: usTime(gap.FromTimeUS), ToTime: usTime(gap.ToTimeUS),
		DetectedAt: detected.UTC().Format(time.RFC3339Nano),
	}}
	m.gaps = append([]gapEntry{e}, m.gaps...) // 최근 순
	if len(m.gaps) > maxGaps {
		m.gaps = m.gaps[:maxGaps]
	}
}

// generationText는 세대를 응답 칸(소문자 16진수 32자)으로 바꾼다. 모르는 세대(0)는 nil(null)이다.
func generationText(gen format.Generation) *string {
	if gen.IsZero() {
		return nil
	}
	text := gen.String()
	return &text
}

// usTime은 마이크로초 시각을 RFC 3339로 바꾼다. 0 이하(모름)는 nil(null)이다.
func usTime(us int64) *string {
	if us <= 0 {
		return nil
	}
	s := time.UnixMicro(us).UTC().Format(time.RFC3339Nano)
	return &s
}

func (m *ruleMetrics) view(window time.Duration, hold HoldSource, stream string) (metrics.RuleView, metrics.ConsumerLag) {
	u := func(v uint64) *uint64 { return &v }
	records, bytes := m.sentRecords.Load(), m.sentBytes.Load()
	v := metrics.RuleView{
		RuleID: m.id, SentRecordsTotal: u(records), SentBytesTotal: u(bytes),
		SendErrorsTotal: u(m.sendErrors.Load()), TruncatedRecordsTotal: u(m.truncated.Load()),
		SanitizedRecordsTotal: u(m.sanitized.Load()), FilteredRecordsTotal: u(m.filtered.Load()),
		GapsTotal: u(m.gapsTotal.Load()), E2ELatencyP95Ms: m.latency.P95Window(),
	}
	consumer := snapshot.ConsumerName(m.id)
	lag := metrics.ConsumerLag{Stream: stream, Consumer: consumer}
	if hold != nil {
		if ratio, ok := hold.HoldRatio(stream, consumer); ok {
			v.HoldRatio = &ratio
		}
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	if secs := window.Seconds(); secs > 0 {
		eps := float64(records-m.prevRecords) / secs
		bps := float64(bytes-m.prevBytes) / secs
		v.EPS, v.BytesPerSec = &eps, &bps
	}
	m.prevRecords, m.prevBytes = records, bytes
	v.State, v.LastError, v.LastErrorAt = m.state, m.lastError, m.lastErrorAt
	if m.disconnected != nil {
		s := m.disconnected.Format(time.RFC3339Nano)
		v.DisconnectedSince = &s
	}
	v.Gaps = make([]metrics.Gap, 0, len(m.gaps))
	for i := range m.gaps {
		v.Gaps = append(v.Gaps, m.gaps[i].view)
	}
	if m.lagKnown {
		lr, ls := m.lagRecords, m.lagSeconds
		v.LagRecords, v.LagSeconds = &lr, &ls
		c, h := m.committed, m.head
		lag.CommittedNextOffset, lag.HeadNextOffset, lag.LagRecords, lag.LagSeconds = &c, &h, &lr, &ls
	}
	return v, lag
}
