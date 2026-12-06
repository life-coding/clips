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
	"strconv"
	"sync"
	"time"
)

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
}

type entry struct {
	key         Key
	id          ID
	listener    string
	count       uint64
	first, last int64 // 마이크로초
	prev, next  int   // LRU 고리(-1 없음)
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
}

// NewLocal은 일꾼용 누적을 만든다.
func (t *Table) NewLocal() *Local {
	return &Local{counts: make(map[ID]*localEntry)}
}

// Observe는 후보 줄 하나를 센다. 후보 ID를 돌려준다(격리 보관 디렉터리). 이미 본 후보는 할당 없이 센다.
// listener는 리스너 ID 문자열을 그대로 가리킨다(복사하지 않는다).
func (l *Local) Observe(k *Key, listener string, recvUS int64) ID {
	id := k.ID()
	if e, ok := l.counts[id]; ok {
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
	*e = localEntry{key: *k, listener: listener, count: 1, first: recvUS, last: recvUS}
	l.counts[id] = e
	return id
}

// Flush는 누적을 표에 더하고 비운다. 배치가 끝날 때 부른다.
func (t *Table) Flush(l *Local) {
	if len(l.counts) == 0 {
		return
	}
	t.mu.Lock()
	for id, le := range l.counts {
		i, ok := t.idx[id]
		if !ok {
			i = t.insert(&le.key, id)
			t.entries[i].first = le.first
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
		out = append(out, c)
	}
	return out
}
