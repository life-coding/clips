package pipeline

import (
	"net/netip"

	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
	"github.com/life-coding/clips/services/ingest/go/internal/metrics"
	"github.com/life-coding/clips/services/ingest/go/internal/parse"
	"github.com/life-coding/clips/services/ingest/go/internal/tally"
	"github.com/life-coding/clips/services/ingest/go/internal/unmatched"
)

// line은 배치 안의 메시지 하나다. 바이트는 Batch.buf에 있다.
//
// 장비는 수신기가 정하지 않는다 — 파싱 일꾼이 배치를 시작할 때 읽은 설정 판의 장비 표로 정한다(docs/spec/ingest-config.md
// §4.6: 배치 하나는 한 판). 수신기는 출발지 주소만 남긴다. HTTP(토큰)와 재처리(격리할 때 식별한 장비)는 장비 번호를
// 미리 정해 넘긴다(Batch.byDevice).
type line struct {
	start, end int32
	recvTimeUS int64
	addr       netip.Addr
	deviceID   uint64
}

// record는 인코딩한 레코드 하나의 위치다. line은 그 레코드를 만든 줄의 번호다.
type record struct {
	start, end  int32
	eventTimeUS int64
	line        int32
}

// Batch는 수신기 하나가 모은 메시지 묶음이다. 버퍼는 재사용한다.
//
// 한 배치는 한 번에 한 고루틴만 만진다: 수신기가 채우고, Submit 뒤로는 파싱 일꾼, 그다음
// append 고루틴 순서로 넘어간다(채널이 넘겨주기 순서를 보장한다).
type Batch struct {
	Listener *metrics.Listener

	// byDevice면 줄의 장비를 deviceID로 정한다(HTTP 토큰, 재처리). 아니면 출발지 주소·봉투 호스트 이름으로 정한다.
	byDevice bool
	// reprocess면 격리분 재처리 배치다: 다시 읽어도 맞는 모듈이 없는 줄은 Journal에 쓰지 않고 unmatched에 번호를 남긴다.
	reprocess bool
	unmatched []int

	buf   []byte
	lines []line
	out   []byte
	recs  []record

	wait     bool
	done     chan struct{}
	appended int
	err      error
	// gated는 레코드 게이트(recordGate)에서 잡은 수다. append 고루틴이 끝낸 뒤 돌려준다.
	gated int
	// firstOffset은 이 배치의 첫 레코드가 받은 Journal offset이다. append 고루틴 하나가 배치를
	// 끊지 않고 쓰므로 배치의 offset은 연속이다. Commit이 실패했을 때 지속된 앞부분을 셀 때 쓴다.
	firstOffset uint64
}

func (b *Batch) reset() {
	b.buf, b.lines, b.out, b.recs = b.buf[:0], b.lines[:0], b.out[:0], b.recs[:0]
	b.wait, b.done, b.appended, b.err, b.firstOffset, b.Listener, b.gated = false, nil, 0, nil, 0, nil, 0
	b.byDevice, b.reprocess, b.unmatched = false, false, b.unmatched[:0]
}

// Add는 메시지 하나를 복사해 넣는다. msg는 호출 뒤 재사용해도 된다. addr은 출발지다(모르면 빈 값).
func (b *Batch) Add(msg []byte, addr netip.Addr, recvTimeUS int64) {
	start := len(b.buf)
	b.buf = append(b.buf, msg...)
	b.lines = append(b.lines, line{start: int32(start), end: int32(len(b.buf)), recvTimeUS: recvTimeUS, addr: addr})
}

// AddFor는 장비를 미리 정한 메시지 하나를 넣는다(HTTP 토큰으로 식별, 격리분 재처리). 한 배치에서 Add와 섞지 않는다.
func (b *Batch) AddFor(msg []byte, addr netip.Addr, deviceID uint64, recvTimeUS int64) {
	b.byDevice = true
	start := len(b.buf)
	b.buf = append(b.buf, msg...)
	b.lines = append(b.lines, line{start: int32(start), end: int32(len(b.buf)), recvTimeUS: recvTimeUS, addr: addr, deviceID: deviceID})
}

// SetReprocess는 이 배치를 격리분 재처리 배치로 표시한다(AddFor와 함께 쓴다). 맞는 모듈이 없는 줄은 Journal에 쓰지 않고
// Unmatched에 남는다. 후보·격리·장비별 수신에 다시 세지 않는다.
func (b *Batch) SetReprocess() { b.reprocess, b.byDevice = true, true }

// Unmatched는 재처리 배치에서 다시 읽어도 맞는 모듈이 없던 줄의 번호다(Add 순서, 0부터). SubmitWait 뒤에 읽는다.
func (b *Batch) Unmatched() []int { return b.unmatched }

// Reserve는 UDP가 소켓에서 바로 읽어 넣을 수 있게 n바이트 빈자리를 돌려준다. Commit으로 확정한다.
// 복사 한 번을 아낀다.
func (b *Batch) Reserve(n int) []byte {
	if cap(b.buf)-len(b.buf) < n {
		grown := make([]byte, len(b.buf), 2*cap(b.buf)+n)
		copy(grown, b.buf)
		b.buf = grown
	}
	return b.buf[len(b.buf) : len(b.buf)+n]
}

// Commit은 Reserve로 받은 자리의 앞 n바이트를 메시지로 확정한다.
func (b *Batch) Commit(n int, addr netip.Addr, recvTimeUS int64) {
	start := len(b.buf)
	b.buf = b.buf[:start+n]
	b.lines = append(b.lines, line{start: int32(start), end: int32(start + n), recvTimeUS: recvTimeUS, addr: addr})
}

// Len은 메시지 수다.
func (b *Batch) Len() int { return len(b.lines) }

// Bytes는 메시지 바이트 합이다.
func (b *Batch) Bytes() int { return len(b.buf) }

// Result는 SubmitWait 뒤의 결과다. firstUnappendedLine은 지속되지 않은 첫 메시지의 번호
// (Add 순서, 0부터)이고, 전부 지속되었으면 -1이다. err은 멈춘 이유다.
// wait 배치의 "지속"은 Commit까지 끝난 것이다(appended를 Commit 결과로 줄여 둔다).
func (b *Batch) Result() (firstUnappendedLine int, err error) {
	if b.err == nil || b.appended >= len(b.recs) {
		return -1, b.err
	}
	return int(b.recs[b.appended].line), b.err
}

// AppendedEnd는 이 배치가 Journal에 쓴 마지막 레코드 다음 offset이다. 한 건도 쓰지 않았으면 ok=false.
// SubmitWait 뒤에 읽는다(append 고루틴 하나가 배치를 끊지 않고 쓰므로 offset은 연속이다).
func (b *Batch) AppendedEnd() (next uint64, ok bool) {
	if b.appended == 0 {
		return 0, false
	}
	return b.firstOffset + uint64(b.appended), true
}

// counters는 파싱 일꾼 하나의 배치 단위 누적이다. 공유 원자 카운터를 줄마다 건드리지 않고
// 배치마다 한 번씩 더한다(여러 일꾼이 같은 캐시 줄을 다투지 않게).
type counters struct {
	byModule      []uint64 // 모듈 Index별 성공
	modFailed     []uint64 // 모듈을 고른 뒤 실패
	modPartial    []uint64
	unmatched     *unmatched.Local
	tally         *tally.Local
	byDevice      map[uint32]uint64
	failed        uint64
	partial       uint64
	timeRange     uint64 // 발생 시각이 범위를 벗어나 수신 시각으로 바꾼 줄
	rejects       [16]uint64
	moduleTouched bool
}

func newCounters(modules int) *counters {
	c := &counters{byDevice: map[uint32]uint64{}, tally: tally.NewLocal()}
	c.resize(modules)
	return c
}

// resize는 표가 바뀐 뒤 모듈 수에 맞춘다. 이미 센 값은 resize 전에 flush로 내보냈다(배치 경계에서만 부른다).
func (c *counters) resize(modules int) {
	grow := func(s []uint64) []uint64 {
		if cap(s) >= modules {
			s = s[:modules]
			clear(s)
			return s
		}
		return make([]uint64, modules)
	}
	c.byModule, c.modFailed, c.modPartial = grow(c.byModule), grow(c.modFailed), grow(c.modPartial)
}

func (c *counters) observe(oc *parse.Outcome, deviceType uint32) {
	if oc.Skipped || oc.Failed {
		if int(oc.Reason) < len(c.rejects) {
			c.rejects[oc.Reason]++
		}
	}
	if oc.Skipped {
		return
	}
	if oc.Failed {
		c.failed++
		if oc.Selected != nil {
			c.modFailed[oc.Selected.Index]++
			c.moduleTouched = true
		}
	} else {
		c.byModule[oc.Module.Index]++
		c.moduleTouched = true
	}
	if oc.EventTimeOutOfRange {
		c.timeRange++
	}
	if oc.Flags&parse.FlagParsePartial != 0 {
		c.partial++
		if oc.Module != nil {
			c.modPartial[oc.Module.Index]++
		}
	}
	c.byDevice[deviceType]++
}

// flush는 배치 누적을 공유 지표에 더한다. cat은 이 배치를 처리한 표다 — 모듈 Index를 그 표의 module_id로 옮긴다
// (실행 중 등록한 모듈도 by_module에 나온다, ops-metrics.yaml IngestMetrics.by_module).
func (c *counters) flush(m *metrics.Registry, cat *catalog.Catalog) {
	if c.moduleTouched {
		for i := range c.byModule {
			n, f, p := c.byModule[i], c.modFailed[i], c.modPartial[i]
			if n|f|p != 0 {
				m.AddModule(cat.Modules[i].ID, n, f, p)
			}
			c.byModule[i], c.modFailed[i], c.modPartial[i] = 0, 0, 0
		}
		c.moduleTouched = false
	}
	for code, n := range c.byDevice {
		m.CountDeviceType(code, n)
		delete(c.byDevice, code)
	}
	add := func(dst interface{ Add(uint64) uint64 }, n *uint64) {
		if *n > 0 {
			dst.Add(*n)
			*n = 0
		}
	}
	add(&m.ParseFailed, &c.failed)
	add(&m.ParsePartial, &c.partial)
	add(&m.EventTimeOutOfRange, &c.timeRange)
	for i := range c.rejects {
		add(&m.Rejects[i], &c.rejects[i])
	}
}

// RejectName은 거절 이유 번호의 이름이다(로그용). 이름은 parse-rules.json의 reject_reasons.
func RejectName(r schemagen.RejectReason) string {
	if int(r) < len(schemagen.RejectReasonNames) {
		return schemagen.RejectReasonNames[r]
	}
	return "unknown"
}
