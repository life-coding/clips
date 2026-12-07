// Package unmatched는 처음 보는 로그 종류 후보를 센다(docs/spec/ingest-config.md §4.10·IC-R9·IC-D5,
// ops-metrics.yaml CandidateTable).
//
// 후보 = 등록 장비가 보냈지만 그 장비의 로그 유형에서 맞는 모듈이 없던 줄(`unknown_module`), 또는 로그 유형이 없는 등록 장비의
// 줄(lead 결정 2026-12-07: 새 제조사 장비를 J5 흐름으로 등록할 수 있게 후보로 센다). 후보 키는 (테넌트, 장비, 로그 유형,
// 모듈 칸 값)이다. 로그 유형이 없으면 로그 유형은 빈 문자열이고 모듈 칸 값도 없다.
//
// 표에는 상한이 있다(기본 1,000, data.ingest.candidates.max). 넘으면 **가장 오래 안 보인 후보를 잊고** evicted로 센다 —
// 공격자가 모듈 칸 값을 바꿔 가며 보내도 메모리가 늘지 않는다(docs/coding-rules.md §3.1). 원본 줄은 여기 남지 않는다
// (격리 보관은 quarantine 패키지).
package unmatched

import (
	"crypto/sha256"
	"encoding/hex"
	"net/netip"
	"sort"
	"strconv"
	"sync"
	"time"
)

// MaxSenders는 후보 하나가 기억하는 송신지 수다(CandidateCounter.sender_count). 넘으면 그 뒤 새 송신지는 세지 않는다 —
// 출발지를 바꿔 가며 보내도 메모리가 늘지 않는다.
const MaxSenders = 1024

// TopSenders는 내놓는 송신지 수다(CandidateCounter.senders maxItems).
const TopSenders = 16

// sampleBytes는 형식 감지용으로 배치마다 붙잡는 원본 앞부분이다(새 후보에만 쓴다).
const sampleBytes = maxDetectBytes

// DefaultCapacity는 후보 수 상한의 기본값이다(IC-N3).
const DefaultCapacity = 1000

// MaxTokenBytes는 모듈 칸 값의 길이 상한이다. 넘으면 자른다(CandidateCounter.module_value maxLength 256).
const MaxTokenBytes = 256

// ID는 후보 ID다: SHA-256(UTF-8("<tenant_id>\n<device_id>\n<log_type_id>\n<module_value>"))의 앞 16바이트
// (CandidateCounter.candidate_id). 결정적이라 ingest가 여럿이어도, 재기동해도 같은 키면 같은 값이고, 격리 디렉터리 이름이 된다.
type ID [16]byte

// String은 소문자 16진수 32자다.
func (id ID) String() string { return hex.EncodeToString(id[:]) }

// ParseID는 소문자 16진수 32자를 읽는다. 모양이 다르면 ok=false(경로 조작 방지: 이름으로 쓰기 전에 검사한다).
func ParseID(s string) (ID, bool) {
	var id ID
	if len(s) != 32 {
		return id, false
	}
	for i := 0; i < len(s); i++ {
		c := s[i]
		if (c < '0' || c > '9') && (c < 'a' || c > 'f') {
			return id, false
		}
	}
	if _, err := hex.Decode(id[:], []byte(s)); err != nil {
		return id, false
	}
	return id, true
}

// Key는 후보 키다. map 키로는 쓰지 않는다 — 128바이트가 넘는 map 키는 Go가 따로 할당해 담는다. 표는 키에서 만든 ID(16바이트)로
// 찾는다(SHA-256이라 서로 다른 키가 같은 ID가 될 일은 없다고 본다).
type Key struct {
	TenantID uint32
	DeviceID uint64
	// LogTypeID는 장비 식별 표의 문자열을 그대로 가리킨다(복사·할당 없음).
	LogTypeID string
	tokLen    uint16
	hasTok    bool
	tok       [MaxTokenBytes]byte
}

// MakeKey는 키를 만든다. token이 nil이면 모듈 칸 값이 없다. 길면 MaxTokenBytes에서 자른다. 할당하지 않는다.
func MakeKey(tenant uint32, device uint64, logType string, token []byte) Key {
	k := Key{TenantID: tenant, DeviceID: device, LogTypeID: logType, hasTok: token != nil}
	n := copy(k.tok[:], token)
	k.tokLen = uint16(n)
	return k
}

// Token은 모듈 칸 값이다. 없으면 nil.
func (k *Key) Token() []byte {
	if !k.hasTok {
		return nil
	}
	return k.tok[:k.tokLen]
}

// ID는 후보 ID다. 할당하지 않는다(스택 버퍼).
func (k *Key) ID() ID {
	var buf [64 + 64 + MaxTokenBytes]byte
	b := strconv.AppendUint(buf[:0], uint64(k.TenantID), 10)
	b = append(b, '\n')
	b = strconv.AppendUint(b, k.DeviceID, 10)
	b = append(b, '\n')
	b = append(b, k.LogTypeID...)
	b = append(b, '\n')
	b = append(b, k.tok[:k.tokLen]...)
	sum := sha256.Sum256(b)
	var id ID
	copy(id[:], sum[:16])
	return id
}

// Candidate는 후보 하나의 집계다(ops-metrics.yaml CandidateCounter).
type Candidate struct {
	ID          ID
	TenantID    uint32
	DeviceID    uint64
	LogTypeID   string
	ModuleValue *string // 없으면 nil. 원본에서 온 값이라 적대적 입력이다
	ListenerID  string
	Count       uint64
	FirstSeen   time.Time
	LastSeen    time.Time
	// Detection은 표에 처음 들어올 때 첫 줄로 정한 형식·서명이다(H13). 원본을 못 받았으면 Format이 빈 문자열이다.
	Detection Detection
	// Senders는 많이 보낸 순 TopSenders개, SenderCount는 기억한 송신지 수(상한 MaxSenders)다.
	Senders     []Sender
	SenderCount int
}

// Sender는 송신지 하나와 건수다.
type Sender struct {
	Addr  netip.Addr
	Count uint64
}

type entry struct {
	key         Key
	id          ID
	listener    string
	count       uint64
	first, last int64 // 마이크로초
	prev, next  int   // LRU 고리(-1 없음)
	detection   Detection
	senders     map[netip.Addr]uint64
}

// Table은 프로세스 전체의 후보 표다. 여러 파싱 일꾼이 Local을 Flush해 더한다.
//
// 스레드 안전: Flush·Snapshot은 잠금 하나로 줄 세운다. 배치마다 한 번이라 다툼이 적다.
type Table struct {
	mu      sync.Mutex
	limit   int
	idx     map[ID]int
	entries []entry
	free    []int
	head    int // 가장 최근
	tail    int // 가장 오래 안 보인 것
	evicted uint64
	since   time.Time
}

// New는 후보 상한이 capacity인 표를 만든다. capacity <= 0이면 DefaultCapacity.
func New(capacity int) *Table {
	if capacity <= 0 {
		capacity = DefaultCapacity
	}
	return &Table{limit: capacity, idx: make(map[ID]int, capacity), head: -1, tail: -1, since: time.Now().UTC()}
}

// Limit은 상한이다.
func (t *Table) Limit() int { return t.limit }

// Local은 파싱 일꾼 하나의 배치 단위 누적이다. 이벤트마다 공유 잠금을 잡지 않으려고 둔다(AGENTS.md §5.6 배치 처리).
// 한 고루틴만 쓴다. 배치 하나 안의 서로 다른 후보 수는 배치 줄 수를 넘지 않는다.
type Local struct {
	counts map[ID]*localEntry
	pool   []*localEntry
	used   int
}

type localEntry struct {
	key         Key
	listener    string
	count       uint64
	first, last int64
	sample      []byte   // 이 배치에서 처음 본 원본 앞부분(재사용 버퍼). 표가 형식을 아직 모를 때만 쓴다
	senders     []Sender // 이 배치의 송신지별 건수(재사용 버퍼, localSenders개까지)
}

// localSenders는 배치 하나에서 후보 하나가 세는 송신지 수다. 후보는 장비 하나의 것이라 보통 하나다. 넘는 송신지는 이 배치에서
// 세지 않는다.
const localSenders = 32

func (e *localEntry) addSender(addr netip.Addr) {
	if !addr.IsValid() {
		return
	}
	for i := range e.senders {
		if e.senders[i].Addr == addr {
			e.senders[i].Count++
			return
		}
	}
	if len(e.senders) < localSenders {
		e.senders = append(e.senders, Sender{Addr: addr, Count: 1})
	}
}

// NewLocal은 일꾼용 누적을 만든다.
func (t *Table) NewLocal() *Local {
	return &Local{counts: make(map[ID]*localEntry)}
}

// Observe는 후보 줄 하나를 센다. 후보 ID를 돌려준다(격리 보관 디렉터리). 이미 본 후보는 할당 없이 센다.
// listener는 리스너 ID 문자열을 그대로 가리킨다(복사하지 않는다). addr은 송신지(모르면 빈 값), raw는 원본이다 — 배치에서
// 그 후보를 처음 볼 때만 앞부분을 재사용 버퍼에 복사한다(형식 감지용).
func (l *Local) Observe(k *Key, listener string, recvUS int64, addr netip.Addr, raw []byte) ID {
	id := k.ID()
	if e, ok := l.counts[id]; ok {
		e.addSender(addr)
		e.count++
		e.listener = listener
		if recvUS < e.first {
			e.first = recvUS
		}
		if recvUS > e.last {
			e.last = recvUS
		}
		return id
	}
	var e *localEntry
	if l.used < len(l.pool) {
		e = l.pool[l.used]
	} else {
		e = &localEntry{}
		l.pool = append(l.pool, e)
	}
	l.used++
	sample, senders := e.sample[:0], e.senders[:0]
	*e = localEntry{key: *k, listener: listener, count: 1, first: recvUS, last: recvUS,
		sample: append(sample, raw[:min(len(raw), sampleBytes)]...), senders: senders}
	e.addSender(addr)
	l.counts[id] = e
	return id
}

// Flush는 누적을 표에 더하고 비운다. 배치가 끝날 때 부른다.
func (t *Table) Flush(l *Local) {
	if len(l.counts) == 0 {
		return
	}
	// 새 후보의 형식은 잠금 밖에서 정한다(감지가 JSON 해석을 할 수 있다). 표에 이미 있는지는 잠금 안에서 다시 본다.
	t.mu.Lock()
	var fresh []*localEntry
	for id, le := range l.counts {
		if _, ok := t.idx[id]; !ok && len(le.sample) > 0 {
			fresh = append(fresh, le)
		}
	}
	t.mu.Unlock()
	var detected map[*localEntry]Detection
	if len(fresh) > 0 {
		// 새 후보가 있는 배치에서만 할당한다. 늘 보던 후보만 있는 배치는 할당 없이 지나간다.
		detected = make(map[*localEntry]Detection, len(fresh))
		for _, le := range fresh {
			detected[le] = Detect(le.sample)
		}
	}
	t.mu.Lock()
	for id, le := range l.counts {
		i, ok := t.idx[id]
		if !ok {
			i = t.insert(&le.key, id)
			t.entries[i].first = le.first
		}
		if d, ok := detected[le]; ok && t.entries[i].detection.Format == "" {
			t.entries[i].detection = d
		}
		e := &t.entries[i]
		e.count += le.count
		e.listener = le.listener
		if le.first < e.first {
			e.first = le.first
		}
		if le.last > e.last {
			e.last = le.last
		}
		for _, snd := range le.senders {
			if _, known := e.senders[snd.Addr]; known || len(e.senders) < MaxSenders {
				if e.senders == nil {
					e.senders = map[netip.Addr]uint64{}
				}
				e.senders[snd.Addr] += snd.Count
			}
		}
		t.touch(i)
	}
	t.mu.Unlock()
	clear(l.counts)
	l.used = 0
}

// insert는 새 후보 자리를 만든다. 꽉 찼으면 가장 오래 안 보인 후보를 지운다. t.mu를 잡고 부른다.
func (t *Table) insert(k *Key, id ID) int {
	if len(t.idx) >= t.limit && t.tail >= 0 {
		old := t.tail
		t.unlink(old)
		delete(t.idx, t.entries[old].id)
		t.free = append(t.free, old)
		t.evicted++
	}
	var i int
	if n := len(t.free); n > 0 {
		i, t.free = t.free[n-1], t.free[:n-1]
	} else {
		t.entries = append(t.entries, entry{})
		i = len(t.entries) - 1
	}
	t.entries[i] = entry{key: *k, id: id, prev: -1, next: -1}
	t.idx[id] = i
	t.linkFront(i)
	return i
}

func (t *Table) touch(i int) {
	if t.head == i {
		return
	}
	t.unlink(i)
	t.linkFront(i)
}

func (t *Table) linkFront(i int) {
	e := &t.entries[i]
	e.prev, e.next = -1, t.head
	if t.head >= 0 {
		t.entries[t.head].prev = i
	}
	t.head = i
	if t.tail < 0 {
		t.tail = i
	}
}

func (t *Table) unlink(i int) {
	e := &t.entries[i]
	if e.prev >= 0 {
		t.entries[e.prev].next = e.next
	} else if t.head == i {
		t.head = e.next
	}
	if e.next >= 0 {
		t.entries[e.next].prev = e.prev
	} else if t.tail == i {
		t.tail = e.prev
	}
	e.prev, e.next = -1, -1
}

// Stats는 (지금 후보 수, 상한, 잊은 수, 세기 시작한 시각)이다.
func (t *Table) Stats() (tracked, limit int, evicted uint64, since time.Time) {
	t.mu.Lock()
	defer t.mu.Unlock()
	return len(t.idx), t.limit, t.evicted, t.since
}

// Snapshot은 후보를 돌려준다(순서는 최근에 본 것부터).
func (t *Table) Snapshot() []Candidate {
	t.mu.Lock()
	defer t.mu.Unlock()
	out := make([]Candidate, 0, len(t.idx))
	for i := t.head; i >= 0; i = t.entries[i].next {
		e := &t.entries[i]
		c := Candidate{ID: e.id, TenantID: e.key.TenantID, DeviceID: e.key.DeviceID, LogTypeID: e.key.LogTypeID,
			ListenerID: e.listener, Count: e.count,
			FirstSeen: time.UnixMicro(e.first).UTC(), LastSeen: time.UnixMicro(e.last).UTC()}
		if tok := e.key.Token(); tok != nil {
			s := string(tok)
			c.ModuleValue = &s
		}
		c.Detection, c.SenderCount = e.detection, len(e.senders)
		c.Senders = make([]Sender, 0, min(len(e.senders), TopSenders))
		for a, n := range e.senders {
			c.Senders = append(c.Senders, Sender{Addr: a, Count: n})
		}
		sort.Slice(c.Senders, func(i, j int) bool {
			if c.Senders[i].Count != c.Senders[j].Count {
				return c.Senders[i].Count > c.Senders[j].Count
			}
			return c.Senders[i].Addr.Less(c.Senders[j].Addr)
		})
		if len(c.Senders) > TopSenders {
			c.Senders = c.Senders[:TopSenders]
		}
		out = append(out, c)
	}
	return out
}
