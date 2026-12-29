// Package pipeline은 수신기가 모은 배치를 파싱하고 Journal에 append한다.
//
//	수신기들 ─▶ parseQ ─▶ 파싱 일꾼 N개 ─▶ appendQ ─▶ append 고루틴 1개 ─▶ journal.Writer
//
// 왜 이 모양인가 (docs/architecture.md §4.1 병렬화):
//   - 파싱은 병렬, Journal writer는 하나다. 스트림 하나에 writer 하나이고(streams.md §1)
//     append는 어차피 직렬화된다.
//   - 단위는 이벤트가 아니라 배치다(AGENTS.md §5.6). 큐 하나를 지날 때 채널 연산이 배치당 한 번이다.
//   - 큐는 길이가 정해져 있다. Journal이 막히면(ErrNoSpace) append 고루틴이 멈추고, 큐가 차고,
//     Submit이 막혀 수신기가 소켓을 읽지 않는다 — 그것이 역압이다. 메모리에 무한히 쌓지 않는다.
//   - append 앞은 배치 수뿐 아니라 **레코드 수**로도 묶는다(recordGate). 카운터 로그는 줄 하나가 레코드 최대 64개로
//     펼쳐지므로(spec/journal/expand.md §5) 배치 수만 세면 같은 큐 길이에 64배의 레코드가 쌓인다.
//
// 배치 사이의 순서는 보장하지 않는다(파싱 일꾼이 여럿이다). 레코드 순서가 필요한 소비자는
// event_time으로 정렬한다.
package pipeline

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"sync"
	"time"

	journal "github.com/life-coding/clips/journal/go"
	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
	"github.com/life-coding/clips/services/ingest/go/internal/devtable"
	"github.com/life-coding/clips/services/ingest/go/internal/live"
	"github.com/life-coding/clips/services/ingest/go/internal/metrics"
	"github.com/life-coding/clips/services/ingest/go/internal/parse"
	"github.com/life-coding/clips/services/ingest/go/internal/parse/scan"
	"github.com/life-coding/clips/services/ingest/go/internal/quarantine"
	"github.com/life-coding/clips/services/ingest/go/internal/tally"
	"github.com/life-coding/clips/services/ingest/go/internal/unmatched"
)

// ErrClosed는 닫힌 파이프라인에 배치를 넣으려 한 것이다(종료 중).
var ErrClosed = errors.New("pipeline: 닫혔다")

// noSpaceRetry는 ErrNoSpace 뒤 다시 append해 보기까지의 간격이다. 보관 삭제가 1초마다
// 돈다(journal DefaultRetentionInterval)는 것에 맞췄다. 이 동안 큐가 차서 수신이 멈춘다.
const noSpaceRetry = 500 * time.Millisecond

// Options는 파이프라인 설정이다.
type Options struct {
	// Catalog은 처음 표다. Active가 nil이면 이것과 빈 장비 표(모든 출발지 미등록)로 참조를 만든다.
	Catalog *catalog.Catalog
	// Active는 실행 중 바꿔 끼우는 설정 판(로그 유형 표 + 장비 식별 표)의 참조다(docs/spec/ingest-config.md §4.6).
	// 파싱 일꾼은 배치를 시작할 때 한 번 읽는다. nil이면 Catalog로 만든다.
	Active *live.Active
	// Unmatched는 처음 보는 로그 종류 후보 카운터다(IC-R9). nil이면 기본 상한으로 만든다.
	Unmatched *unmatched.Table
	// Unregistered·Devices는 미등록 출발지 표와 장비별 수신이다(IC-R5·R10). nil이면 기본 상한으로 만든다.
	Unregistered *tally.Unregistered
	Devices      *tally.Devices
	// Quarantine은 처음 보는 로그 종류의 원본 격리 보관이다(§4.10). nil이면 격리하지 않고 그 줄을 버린 것으로 센다.
	Quarantine   *quarantine.Store
	Writer       journal.Writer
	Metrics      *metrics.Registry
	Workers      int
	QueueBatches int
	// MaxQueuedRecords는 파싱을 마치고 append를 기다리는 레코드 수의 상한이다(펼친 레코드를 센다, expand.md §5).
	// 넘으면 파싱 일꾼이 기다리고 → 파싱 큐가 차고 → 수신이 멈춘다. 0이면 QueueBatches × 512(기본 배치 줄 수)다.
	MaxQueuedRecords int
	MaxRawBytes      int
	// EventTimeMaxPast·EventTimeMaxFuture는 믿을 수 있는 발생 시각의 폭이다(parse.Parser.SetEventTimeBounds). 넘으면
	// 수신 시각으로 바꿔 저장하고 센다. 0이면 그쪽은 보지 않는다.
	EventTimeMaxPast, EventTimeMaxFuture time.Duration
	Logger                               *slog.Logger
}

// Pipeline은 배치 처리기다. 메서드는 여러 고루틴에서 동시에 불러도 안전하다.
type Pipeline struct {
	opt     Options
	parseQ  chan *Batch
	appendQ chan *Batch
	free    chan *Batch
	stop    chan struct{} // Close가 닫는다. ErrNoSpace 재시도를 끊는다

	mu     sync.RWMutex // closed와 parseQ 닫기를 Submit과 맞춘다
	closed bool

	workers  sync.WaitGroup
	appender sync.WaitGroup

	gate recordGate
}

// New는 파이프라인을 만들고 일꾼을 띄운다. 끝낼 때 Close를 부른다.
func New(opt Options) *Pipeline {
	if opt.Logger == nil {
		opt.Logger = slog.Default()
	}
	if opt.Active == nil {
		opt.Active = live.NewActive(&live.State{Revision: uint64(opt.Catalog.SchemaVersion), Catalog: opt.Catalog, Devices: devtable.Empty()})
	}
	if opt.Unmatched == nil {
		opt.Unmatched = unmatched.New(unmatched.DefaultCapacity)
	}
	if opt.Unregistered == nil {
		opt.Unregistered = tally.NewUnregistered(0)
	}
	if opt.Devices == nil {
		opt.Devices = tally.NewDevices(devtable.MaxDevices)
	}
	if opt.MaxQueuedRecords <= 0 {
		opt.MaxQueuedRecords = opt.QueueBatches * defaultBatchLines
	}
	p := &Pipeline{
		opt:     opt,
		parseQ:  make(chan *Batch, opt.QueueBatches),
		appendQ: make(chan *Batch, opt.QueueBatches),
		free:    make(chan *Batch, 2*opt.QueueBatches+opt.Workers),
		stop:    make(chan struct{}),
	}
	p.gate.init(opt.MaxQueuedRecords)
	m := opt.Metrics
	m.Parse.Queue = func() (int, int) { return len(p.parseQ), cap(p.parseQ) }
	m.Append.Queue = func() (int, int) { return len(p.appendQ), cap(p.appendQ) }
	for i := 0; i < opt.Workers; i++ {
		p.workers.Add(1)
		go p.parseLoop()
	}
	p.appender.Add(1)
	go p.appendLoop()
	return p
}

// Active는 파싱 일꾼이 읽는 설정 판의 참조다. 설정 스냅샷 적용(confsync)이 이것을 바꾼다.
func (p *Pipeline) Active() *live.Active { return p.opt.Active }

// Unmatched는 처음 보는 로그 종류 후보 카운터다.
func (p *Pipeline) Unmatched() *unmatched.Table { return p.opt.Unmatched }

// Unregistered는 미등록 출발지 표다.
func (p *Pipeline) Unregistered() *tally.Unregistered { return p.opt.Unregistered }

// Devices는 장비별 수신이다.
func (p *Pipeline) Devices() *tally.Devices { return p.opt.Devices }

// NewBatch는 빈 배치를 꺼낸다(재사용). l은 배치를 만든 리스너의 카운터다.
func (p *Pipeline) NewBatch(l *metrics.Listener) *Batch {
	var b *Batch
	select {
	case b = <-p.free:
	default:
		b = &Batch{}
	}
	b.reset()
	b.Listener = l
	return b
}

// Release는 다 쓴 배치를 돌려준다. SubmitWait 뒤 결과를 읽은 호출자만 부른다.
func (p *Pipeline) Release(b *Batch) {
	// 아주 큰 HTTP 요청 하나가 버퍼를 키워 놓으면 그 메모리를 계속 붙잡는다. 상한을 넘으면 버린다.
	if cap(b.buf) > maxPooledBufBytes || cap(b.out) > 2*maxPooledBufBytes {
		return
	}
	select {
	case p.free <- b:
	default:
	}
}

const maxPooledBufBytes = 4 << 20

// Submit은 배치를 파싱 큐에 넣는다. 큐가 차 있으면 자리가 날 때까지 막힌다(역압).
// 돌아온 뒤 배치는 파이프라인 것이다 — 호출자는 더 건드리지 않는다.
// ctx가 끝나거나 파이프라인이 닫혔으면 오류이고, 그때 배치는 호출자에게 남는다.
func (p *Pipeline) Submit(ctx context.Context, b *Batch) error {
	if len(b.lines) == 0 {
		p.Release(b)
		return nil
	}
	b.wait, b.done = false, nil
	return p.enqueue(ctx, b)
}

// SubmitWait는 배치를 넣고 append와 Commit이 끝날 때까지 기다린다(HTTP: 200은 "Journal에 기록·동기화됨"이다).
// 돌아온 뒤 b.Result()로 몇 건이 들어갔는지 보고, 호출자가 Release한다.
func (p *Pipeline) SubmitWait(ctx context.Context, b *Batch) error {
	b.wait, b.done = true, make(chan struct{})
	if len(b.lines) == 0 {
		return nil
	}
	if err := p.enqueue(ctx, b); err != nil {
		return err
	}
	// append 고루틴은 Close 전까지 큐를 다 비우므로 done은 반드시 닫힌다. ctx가 먼저 끝나도
	// 배치는 아직 파이프라인 안에 있으므로 여기서 돌려받지 않고 끝까지 기다린다.
	<-b.done
	return nil
}

func (p *Pipeline) enqueue(ctx context.Context, b *Batch) error {
	p.mu.RLock()
	defer p.mu.RUnlock()
	if p.closed {
		return ErrClosed
	}
	if !b.reprocess && len(b.lines) > 0 {
		// 수신 단계 지연(ops-metrics.yaml StageMetrics recv p99_ms, IC-R11): 배치 첫 줄을 받은 뒤 파싱 큐에 넣기까지.
		// 배치를 채우는 시간과 넘기는 시간이다 — 역압으로 큐 앞에서 기다린 시간은 아래 Backpressure가 따로 보인다.
		p.opt.Metrics.Recv.Observe(time.Since(time.UnixMicro(b.lines[0].recvTimeUS)))
	}
	select {
	case p.parseQ <- b:
		return nil
	default:
	}
	p.opt.Metrics.Recv.Backpressure.Store(true)
	defer p.opt.Metrics.Recv.Backpressure.Store(false)
	select {
	case p.parseQ <- b:
		return nil
	case <-ctx.Done():
		return ctx.Err()
	case <-p.stop:
		return ErrClosed
	}
}

// Close는 새 배치를 막고, 이미 들어온 배치를 끝까지 처리한 뒤 돌아온다.
// Journal writer는 닫지 않는다(호출자 몫이다). 수신기를 먼저 멈춘 뒤 부른다.
func (p *Pipeline) Close() {
	// ErrNoSpace로 멈춘 append가 있으면 기다려도 끝나지 않는다. 먼저 재시도를 끊는다.
	close(p.stop)
	p.mu.Lock()
	p.closed = true
	close(p.parseQ)
	p.mu.Unlock()
	p.workers.Wait()
	close(p.appendQ)
	p.appender.Wait()
}

func (p *Pipeline) parseLoop() {
	defer p.workers.Done()
	st := p.opt.Active.Load()
	parser := parse.New(st.Catalog, p.opt.MaxRawBytes)
	parser.SetEventTimeBounds(p.opt.EventTimeMaxPast, p.opt.EventTimeMaxFuture)
	acc := newCounters(len(st.Catalog.Modules))
	acc.unmatched = p.opt.Unmatched.NewLocal()
	for b := range p.parseQ {
		start := time.Now()
		// 설정 판은 배치를 시작할 때 한 번만 읽는다. 배치 하나는 한 판(로그 유형 표 + 장비 표)으로만 처리된다 — 중간에 교체가
		// 와도 다음 배치부터 새 판이다(IC-R13, TestSwapAtBatchBoundary).
		if cur := p.opt.Active.Load(); cur != st {
			if cur.Catalog != st.Catalog {
				parser.SetCatalog(cur.Catalog)
				acc.resize(len(cur.Catalog.Modules))
			}
			st = cur
		}
		p.parseBatch(parser, st, b, acc)
		acc.flush(p.opt.Metrics, st.Catalog)
		p.opt.Unmatched.Flush(acc.unmatched)
		acc.tally.Flush(p.opt.Unregistered, p.opt.Devices)
		m := &p.opt.Metrics.Parse
		// parse 단계의 events는 **줄** 수다. 레코드 수(펼친 레코드 포함)는 journal_append 단계의 events다
		// (ops-metrics.yaml StageMetrics — 펼치기가 줄 수와 레코드 수를 가른다, expand.md §5).
		m.Events.Add(uint64(len(b.lines)))
		m.Bytes.Add(uint64(len(b.buf)))
		m.Batches.Add(1)
		m.Observe(time.Since(start))
		b.gated = len(b.recs)
		if !p.gate.tryAcquire(b.gated) {
			m.Backpressure.Store(true)
			p.gate.acquire(b.gated)
			m.Backpressure.Store(false)
		}
		p.appendQ <- b
	}
}

// parseBatch는 배치의 줄마다 장비를 정하고(§4.2) 그 장비의 로그 유형으로 파싱한다(§4.3).
//
// 줄 하나의 갈래:
//   - 미등록 장비: 봉투만 읽고 원문을 저장한다(device_id 0, FLAG_DEVICE_UNKNOWN, IC-R5·D3). 미등록 출발지 표에 센다.
//   - 등록 장비 + 맞는 모듈: 정규화해 저장한다.
//   - 등록 장비 + 맞는 모듈 없음(unknown_module): 후보로 세고 원본을 **Journal 대신** 격리한다(§4.10, ingest.yaml "성공의 뜻").
//   - 로그 유형이 없는 등록 장비: 원문을 저장하고, 후보로도 세고 격리한다(lead 결정 2026-12-07 — J5 흐름으로 등록할 수 있게).
//   - 재처리 배치: 맞는 모듈이 없으면 Journal에 쓰지 않고 번호만 남긴다(격리에 남는다).
func (p *Pipeline) parseBatch(parser *parse.Parser, st *live.State, b *Batch, acc *counters) {
	b.out = b.out[:0]
	b.recs = b.recs[:0]
	b.unmatched = b.unmatched[:0]
	devs := st.Devices
	listener := ""
	if b.Listener != nil {
		listener = b.Listener.ID
	}
	var qb *quarantine.Batch
	qWanted, qDropped := false, 0
	var src parse.Source
	for i := range b.lines {
		ln := &b.lines[i]
		raw := b.buf[ln.start:ln.end]
		var dev *devtable.Device
		if b.byDevice {
			dev = devs.ByID(ln.deviceID)
		} else {
			dev = devs.Identify(ln.addr, raw)
		}
		if dev == nil {
			src = parse.Source{Flags: parse.FlagDeviceUnknown}
		} else {
			src = parse.Source{Selector: dev.Selector, TenantID: dev.TenantID, SiteID: dev.SiteID, DeviceID: dev.ID,
				DeviceType: dev.DeviceType, TZ: dev.TZ}
		}
		src.RecvTimeUS = ln.recvTimeUS
		start := len(b.out)
		var oc parse.Outcome
		b.out, oc = parser.AppendRecord(b.out, raw, &src)
		acc.observe(&oc, src.DeviceType)
		if dev == nil {
			if !b.reprocess {
				var host []byte
				if s, e := scan.SyslogHostname(raw); s >= 0 {
					host = raw[s:e]
				}
				acc.tally.NoteUnregistered(ln.addr, host, listener, ln.recvTimeUS)
			}
		} else if !b.reprocess {
			acc.tally.NoteDevice(dev.ID, ln.recvTimeUS, oc.Failed, oc.Flags&parse.FlagParsePartial != 0)
		}
		if oc.Skipped {
			continue
		}
		candidate := dev != nil && oc.Failed && oc.Reason == schemagen.RejectUnknownModule
		if b.reprocess && (dev == nil || candidate) {
			// 다시 읽어도 맞지 않는다(또는 장비가 사라졌다). Journal에 쓰지 않고 격리에 남긴다.
			b.out = b.out[:start]
			b.unmatched = append(b.unmatched, i)
			continue
		}
		if candidate {
			// 후보 키 = (테넌트, 장비, 형식 칸 주인의 로그 유형 ID, 종류 칸 값)(§4.12 R2). 기본 제공 묶음 하나뿐인 장비는 주인이 예전에
			// 고른 파서와 같아 후보 ID가 바뀌지 않는다. 로그 유형이 없는 장비는 둘 다 빈 값이다.
			var tok []byte
			lt := ""
			if oc.Format != nil {
				lt, tok = oc.Format.OwnerLogTypeID, parser.UnknownModuleToken()
			}
			key := unmatched.MakeKey(dev.TenantID, dev.ID, lt, tok)
			id := acc.unmatched.Observe(&key, listener, ln.recvTimeUS, ln.addr, raw)
			if !qWanted {
				qWanted = true
				if p.opt.Quarantine != nil {
					qb = p.opt.Quarantine.Get()
				}
			}
			if qb == nil || !qb.Add(id, ln.recvTimeUS, dev.ID, listener, ln.addr, raw) {
				qDropped++
			}
			if dev.Selector != nil {
				b.out = b.out[:start] // Journal 대신 격리
				continue
			}
		}
		// 한 줄의 레코드 N개(펼치기)는 이어서 넣는다. append 고루틴 하나가 b.recs를 순서대로, 다른 줄을 끼우지 않고 쓰므로
		// 묶음의 offset은 o, o+1, …, o+N-1로 연속이다(expand.md §4.1).
		from := start
		for _, end := range parser.RecordEnds() {
			b.recs = append(b.recs, record{start: int32(from), end: int32(end), eventTimeUS: oc.EventTimeUS, line: int32(i)})
			from = end
		}
	}
	if q := p.opt.Quarantine; q != nil {
		if qb != nil {
			q.Submit(qb)
		}
		if qDropped > 0 {
			q.Drop(qDropped)
		}
	}
}

func (p *Pipeline) appendLoop() {
	defer p.appender.Done()
	m := &p.opt.Metrics.Append
	for b := range p.appendQ {
		start := time.Now()
		n, bytes, err := p.appendBatch(b)
		p.gate.release(b.gated)
		b.gated = 0
		m.Events.Add(uint64(n))
		m.Bytes.Add(uint64(bytes))
		m.Batches.Add(1)
		m.Observe(time.Since(start))
		b.appended, b.err = n, err
		if b.wait {
			// HTTP 200은 "Journal에 기록·동기화됨"이다(lead 결정 2026-12-02, S3). append만으로는 레코드가
			// 아직 메모리 블록에 있어, Journal이 가득 차면 닫을 때 사라질 수 있다(D1 결과 절 남은 문제 1).
			// 그래서 응답 전에 Commit한다. 요청마다 fdatasync가 한 번 더 들지만 의미가 우선이다
			// (묶어서 기다리는 API는 C5 후보).
			if n > 0 {
				if cerr := p.opt.Writer.Commit(); cerr != nil {
					// Commit 실패: 지속된 것은 head까지다(앞 요청의 Commit이 이 배치의 앞부분을 이미
					// 내보냈을 수 있다). 그 앞까지만 accepted로 세고 나머지는 unprocessed_from_line·503이다.
					m.Errors.Add(1)
					b.appended, b.err = p.durablePrefix(b, n), cerr
				}
			}
			close(b.done)
			continue
		}
		if err != nil {
			// 재시도할 수 없는 배치(종료 중 ErrNoSpace, ErrClosed). 조용히 버리지 않는다.
			lost := len(b.recs) - n
			m.Dropped.Add(uint64(lost))
			p.opt.Logger.Error("Journal append 실패로 레코드를 버렸다",
				"listener", b.Listener.ID, "records", lost, "err", err)
		}
		p.Release(b)
	}
}

// appendBatch는 배치의 레코드를 순서대로 append한다. 앞에서부터 몇 건이 들어갔는지 돌려준다.
//
// ErrNoSpace: HTTP(wait) 배치는 바로 돌려준다 — 클라이언트에게 unprocessed_from_line·503으로
// 알리고 클라이언트가 다시 보낸다. 소켓(UDP·TCP) 배치는 돌려줄 곳이 없으므로 간격을 두고 다시
// 해 본다. 그 동안 이 고루틴이 멈추고 큐가 차서 수신이 멈춘다(역압). 재시도는 이 배치 하나만
// 붙잡으므로 메모리가 늘지 않는다 — "ErrNoSpace를 재시도로 감싸 무한히 쌓는" 함정과 다르다.
func (p *Pipeline) appendBatch(b *Batch) (int, int, error) {
	m := &p.opt.Metrics.Append
	bytes := 0
	for i := 0; i < len(b.recs); {
		r := b.recs[i]
		rec := b.out[r.start:r.end]
		off, err := p.opt.Writer.AppendRaw(rec, r.eventTimeUS)
		if err == nil {
			if i == 0 {
				b.firstOffset = off
			}
			bytes += len(rec)
			i++
			continue
		}
		m.Errors.Add(1)
		switch {
		case errors.Is(err, journal.ErrNoSpace) && !b.wait:
			m.Backpressure.Store(true)
			select {
			case <-time.After(noSpaceRetry):
				continue
			case <-p.stop:
				m.Backpressure.Store(false)
				return i, bytes, fmt.Errorf("종료 중이라 공간을 기다리지 않는다: %w", err)
			}
		case errors.Is(err, journal.ErrRecordTooLarge):
			// raw를 max_raw_bytes로 자르므로 오면 설정이 record 상한과 어긋난 것이다.
			// 이 레코드 하나만 버리고 센다(다시 해도 같다).
			m.Dropped.Add(1)
			p.opt.Logger.Error("레코드가 max_record_bytes를 넘어 버렸다", "listener", b.Listener.ID, "bytes", len(rec))
			b.recs = append(b.recs[:i], b.recs[i+1:]...)
			continue
		default:
			m.Backpressure.Store(false)
			return i, bytes, err
		}
	}
	m.Backpressure.Store(false)
	return len(b.recs), bytes, nil
}

// durablePrefix는 배치 앞에서부터 append한 n건 중 지속된(head 앞) 건수다. writer가 지속 위치를
// 알려주지 않으면 0으로 본다 — 모르면 지속되었다고 말하지 않는다.
func (p *Pipeline) durablePrefix(b *Batch, n int) int {
	hw, ok := p.opt.Writer.(interface{ Metrics() journal.WriterMetrics })
	if !ok {
		return 0
	}
	head := hw.Metrics().HeadNextOffset
	if head <= b.firstOffset {
		return 0
	}
	return int(min(uint64(n), head-b.firstOffset))
}
