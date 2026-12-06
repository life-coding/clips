// Package tally는 장비 단위 수신 집계다: 미등록 출발지 표(IC-R5)와 장비별 수신(IC-R10).
// 모양은 ops-metrics.yaml UnregisteredTable·DeviceCounter다.
//
// 데이터 경로(파싱 일꾼)는 일꾼 몫의 Local에 줄마다 더하고, 배치가 끝날 때 Flush로 한 번 합친다 — 공유 잠금을 줄마다
// 잡지 않는다(AGENTS.md §5.6). Local은 배치 사이에 지도를 비우기만 하므로 자리 잡은 뒤에는 할당이 없다.
package tally

import (
	"net/netip"
	"sort"
	"sync"
	"time"
)

// DefaultUnregisteredLimit는 미등록 출발지 표 상한이다(IC-N3, 기존 maxUnregisteredTracked).
const DefaultUnregisteredLimit = 65536

// MaxHostnameBytes는 남기는 호스트 이름의 상한이다(UnregisteredSourceCounter.hostname maxLength 255).
const MaxHostnameBytes = 255

// Source는 미등록 출발지 하나다(ops-metrics.yaml UnregisteredSourceCounter).
type Source struct {
	Addr       netip.Addr
	Hostname   string // 없으면 빈 문자열. 송신자가 정한 값이라 적대적 입력이다
	ListenerID string
	Count      uint64
	FirstSeen  time.Time
	LastSeen   time.Time
}

type srcEntry struct {
	addr        netip.Addr
	hostLen     uint8
	host        [MaxHostnameBytes]byte
	listener    string
	count       uint64
	first, last int64
	prev, next  int
}

// Unregistered는 미등록 출발지 표다. 상한을 넘으면 가장 오래 안 보인 출발지를 잊고 센다 — 위조한 출발지 주소로 표를
// 불려 메모리를 쓰게 하는 공격을 막는다(UnregisteredTable). 스레드 안전.
type Unregistered struct {
	mu         sync.Mutex
	limit      int
	idx        map[netip.Addr]int
	entries    []srcEntry
	free       []int
	head, tail int
	evicted    uint64
	since      time.Time
}

// NewUnregistered는 상한이 limit인 표를 만든다. limit <= 0이면 기본값.
func NewUnregistered(limit int) *Unregistered {
	if limit <= 0 {
		limit = DefaultUnregisteredLimit
	}
	return &Unregistered{limit: limit, idx: map[netip.Addr]int{}, head: -1, tail: -1, since: time.Now().UTC()}
}

// Local은 파싱 일꾼 하나의 배치 단위 누적이다(미등록 출발지 + 장비별 수신). 한 고루틴만 쓴다.
type Local struct {
	src   map[netip.Addr]*localSrc
	pool  []*localSrc
	used  int
	dev   map[uint64]*localDev
	dpl   []*localDev
	dused int
}

type localSrc struct {
	hostLen  uint8
	host     [MaxHostnameBytes]byte
	listener string
	count    uint64
	first    int64
	last     int64
}

type localDev struct {
	count uint64
	last  int64
}

// NewLocal은 일꾼용 누적을 만든다.
func NewLocal() *Local {
	return &Local{src: map[netip.Addr]*localSrc{}, dev: map[uint64]*localDev{}}
}

// NoteUnregistered는 미등록 줄 하나를 센다. hostname은 봉투의 HOSTNAME(없으면 nil)이고 호출 중에만 읽는다.
func (l *Local) NoteUnregistered(addr netip.Addr, hostname []byte, listener string, recvUS int64) {
	e, ok := l.src[addr]
	if !ok {
		if l.used < len(l.pool) {
			e = l.pool[l.used]
		} else {
			e = &localSrc{}
			l.pool = append(l.pool, e)
		}
		l.used++
		e.count, e.first, e.last, e.hostLen = 0, recvUS, recvUS, 0
		l.src[addr] = e
	}
	e.count++
	e.listener = listener
	if recvUS > e.last {
		e.last = recvUS
	}
	if hostname != nil {
		e.hostLen = uint8(copy(e.host[:], hostname))
	}
}

// NoteDevice는 등록 장비로 식별한 줄 하나를 센다.
func (l *Local) NoteDevice(id uint64, recvUS int64) {
	e, ok := l.dev[id]
	if !ok {
		if l.dused < len(l.dpl) {
			e = l.dpl[l.dused]
		} else {
			e = &localDev{}
			l.dpl = append(l.dpl, e)
		}
		l.dused++
		e.count, e.last = 0, recvUS
		l.dev[id] = e
	}
	e.count++
	if recvUS > e.last {
		e.last = recvUS
	}
}

// Flush는 누적을 두 표에 더하고 비운다. 배치가 끝날 때 부른다.
func (l *Local) Flush(u *Unregistered, d *Devices) {
	if len(l.src) > 0 {
		u.mu.Lock()
		for addr, le := range l.src {
			i, ok := u.idx[addr]
			if !ok {
				i = u.insert(addr)
				u.entries[i].first = le.first
			}
			e := &u.entries[i]
			e.count += le.count
			e.listener = le.listener
			if le.last > e.last {
				e.last = le.last
			}
			if le.hostLen > 0 {
				e.hostLen = le.hostLen
				copy(e.host[:], le.host[:le.hostLen])
			}
			u.touch(i)
		}
		u.mu.Unlock()
		clear(l.src)
		l.used = 0
	}
	if len(l.dev) > 0 {
		d.mu.Lock()
		for id, le := range l.dev {
			e := d.m[id]
			if e == nil {
				if len(d.m) >= d.limit {
					d.dropped += le.count
					continue
				}
				e = &devEntry{}
				d.m[id] = e
			}
			e.count += le.count
			if le.last > e.last {
				e.last = le.last
			}
		}
		d.mu.Unlock()
		clear(l.dev)
		l.dused = 0
	}
}

func (u *Unregistered) insert(addr netip.Addr) int {
	if len(u.idx) >= u.limit && u.tail >= 0 {
		old := u.tail
		u.unlink(old)
		delete(u.idx, u.entries[old].addr)
		u.free = append(u.free, old)
		u.evicted++
	}
	var i int
	if n := len(u.free); n > 0 {
		i, u.free = u.free[n-1], u.free[:n-1]
	} else {
		u.entries = append(u.entries, srcEntry{})
		i = len(u.entries) - 1
	}
	u.entries[i] = srcEntry{addr: addr, prev: -1, next: -1}
	u.idx[addr] = i
	u.linkFront(i)
	return i
}

func (u *Unregistered) touch(i int) {
	if u.head == i {
		return
	}
	u.unlink(i)
	u.linkFront(i)
}

func (u *Unregistered) linkFront(i int) {
	e := &u.entries[i]
	e.prev, e.next = -1, u.head
	if u.head >= 0 {
		u.entries[u.head].prev = i
	}
	u.head = i
	if u.tail < 0 {
		u.tail = i
	}
}

func (u *Unregistered) unlink(i int) {
	e := &u.entries[i]
	if e.prev >= 0 {
		u.entries[e.prev].next = e.next
	} else if u.head == i {
		u.head = e.next
	}
	if e.next >= 0 {
		u.entries[e.next].prev = e.prev
	} else if u.tail == i {
		u.tail = e.prev
	}
	e.prev, e.next = -1, -1
}

// Forget은 출발지를 표에서 뺀다. 그 출발지가 등록 장비가 되면(새 스냅샷) 부른다 — 미등록 목록에서 빠진다(§2.3-3).
func (u *Unregistered) Forget(keep func(netip.Addr) bool) {
	u.mu.Lock()
	defer u.mu.Unlock()
	for addr, i := range u.idx {
		if keep(addr) {
			continue
		}
		u.unlink(i)
		delete(u.idx, addr)
		u.free = append(u.free, i)
	}
}

// Stats는 (지금 수, 상한, 잊은 수, 세기 시작한 시각)이다.
func (u *Unregistered) Stats() (tracked, limit int, evicted uint64, since time.Time) {
	u.mu.Lock()
	defer u.mu.Unlock()
	return len(u.idx), u.limit, u.evicted, u.since
}

// Snapshot은 출발지 목록이다(최근에 본 것부터).
func (u *Unregistered) Snapshot() []Source {
	u.mu.Lock()
	defer u.mu.Unlock()
	out := make([]Source, 0, len(u.idx))
	for i := u.head; i >= 0; i = u.entries[i].next {
		e := &u.entries[i]
		out = append(out, Source{Addr: e.addr, Hostname: string(e.host[:e.hostLen]), ListenerID: e.listener, Count: e.count,
			FirstSeen: time.UnixMicro(e.first).UTC(), LastSeen: time.UnixMicro(e.last).UTC()})
	}
	return out
}

// DeviceCount는 장비 하나의 수신이다(ops-metrics.yaml DeviceCounter).
type DeviceCount struct {
	DeviceID uint64
	Count    uint64
	EPS      float64
	LastSeen time.Time
}

type devEntry struct {
	count, prev uint64
	last        int64
	eps         float64
}

// Devices는 장비별 수신 누적이다. 스레드 안전.
type Devices struct {
	mu      sync.Mutex
	limit   int
	m       map[uint64]*devEntry
	dropped uint64
}

// NewDevices는 장비 수 상한이 limit인 누적을 만든다. 상한은 장비 수 상한(10,000)과 같다 — 삭제된 장비는 Retain이 지운다.
func NewDevices(limit int) *Devices { return &Devices{limit: limit, m: map[uint64]*devEntry{}} }

// Retain은 keep이 false인 장비를 지운다(삭제된 장비, 새 스냅샷 적용 뒤).
func (d *Devices) Retain(keep func(uint64) bool) {
	d.mu.Lock()
	defer d.mu.Unlock()
	for id := range d.m {
		if !keep(id) {
			delete(d.m, id)
		}
	}
}

// Tick은 창 window초의 EPS를 다시 계산한다(지표 주기마다).
func (d *Devices) Tick(window float64) {
	d.mu.Lock()
	defer d.mu.Unlock()
	for _, e := range d.m {
		if window > 0 && e.count >= e.prev {
			e.eps = float64(e.count-e.prev) / window
		}
		e.prev = e.count
	}
}

// Snapshot은 장비별 수신이다(번호 오름차순).
func (d *Devices) Snapshot() []DeviceCount {
	d.mu.Lock()
	out := make([]DeviceCount, 0, len(d.m))
	for id, e := range d.m {
		out = append(out, DeviceCount{DeviceID: id, Count: e.count, EPS: e.eps, LastSeen: time.UnixMicro(e.last).UTC()})
	}
	d.mu.Unlock()
	sort.Slice(out, func(i, j int) bool { return out[i].DeviceID < out[j].DeviceID })
	return out
}
