// Package unmatched는 미등록 로그(unknown_module로 거절된 줄)를 후보별로 센다.
//
// 사용자 결정(ADR-0011 미결정 8, 2026-12-03): 미등록 로그는 **원본을 저장하지 않는다.** ingest는 후보별 카운터만
// 메모리에 둔다(docs/plan/tasks/D3.md 산출물 5). 후보 키는 (장비 종류, 파서, 모듈 칸 값)이다. 표에는 상한이 있고
// 넘치면 "기타"로 센다 — 공격자가 모듈 칸 값을 바꿔 가며 보내도 메모리가 늘지 않는다(docs/coding-rules.md §3.1).
//
// 원본 줄은 여기 남지 않는다. 키의 모듈 칸 값만 MaxTokenBytes까지 남는다(로그 종류 이름이라 개인정보가 아니다 —
// 더 긴 값은 키로 쓰지 않고 기타로 센다).
package unmatched

import (
	"sort"
	"sync"
)

// DefaultCapacity는 후보 수 상한의 기본값이다. server 쪽 후보 상한(docs/ui/log-onboarding.md §2.1: 1000개)과 같다.
const DefaultCapacity = 1000

// MaxTokenBytes는 후보 키로 쓰는 모듈 칸 값의 길이 상한이다. 모듈 토막(logId)은 식별자라 짧다(mapcompile.MaxIDBytes).
const MaxTokenBytes = 64

// key는 후보 키다. 배열 키라서 map 조회에 할당이 없다.
type key struct {
	deviceType uint32
	parserID   string // catalog.Parser.ID를 그대로 가리킨다(복사·할당 없음)
	tokLen     uint8
	tok        [MaxTokenBytes]byte
}

// Candidate는 후보 하나의 집계다.
type Candidate struct {
	DeviceType uint32
	ParserID   string
	Token      string // 모듈 칸 값. 칸이 없으면 빈 문자열
	Count      uint64
}

// Table은 프로세스 전체의 후보 표다. 여러 파싱 일꾼이 Local을 Flush해 더한다.
//
// 스레드 안전: Flush·Snapshot은 잠금 하나로 줄 세운다. 배치마다 한 번이라 다툼이 적다.
type Table struct {
	mu     sync.Mutex
	limit  int
	counts map[key]uint64
	other  uint64
}

// New는 후보 상한이 capacity인 표를 만든다. capacity <= 0이면 DefaultCapacity.
func New(capacity int) *Table {
	if capacity <= 0 {
		capacity = DefaultCapacity
	}
	return &Table{limit: capacity, counts: make(map[key]uint64, capacity)}
}

// Local은 파싱 일꾼 하나의 배치 단위 누적이다. 이벤트마다 공유 잠금을 잡지 않으려고 둔다(AGENTS.md §5.6 배치 처리).
// 한 고루틴만 쓴다.
type Local struct {
	limit  int
	counts map[key]uint64
	other  uint64
}

// NewLocal은 표의 상한을 따르는 일꾼용 누적을 만든다.
func (t *Table) NewLocal() *Local {
	return &Local{limit: t.limit, counts: make(map[key]uint64)}
}

// Observe는 미등록 줄 하나를 센다. token은 호출 중에만 읽는다(보관하지 않는다).
// 이미 본 후보는 할당 없이 센다. 새 후보는 상한 안에서만 표에 넣고, 넘치면 기타로 센다.
func (l *Local) Observe(deviceType uint32, parserID string, token []byte) {
	if len(token) > MaxTokenBytes {
		l.other++
		return
	}
	k := key{deviceType: deviceType, parserID: parserID, tokLen: uint8(len(token))}
	copy(k.tok[:], token)
	if _, seen := l.counts[k]; !seen && len(l.counts) >= l.limit {
		l.other++
		return
	}
	l.counts[k]++
}

// Flush는 누적을 표에 더하고 비운다. 배치가 끝날 때 부른다.
func (t *Table) Flush(l *Local) {
	if len(l.counts) == 0 && l.other == 0 {
		return
	}
	t.mu.Lock()
	for k, n := range l.counts {
		if _, seen := t.counts[k]; !seen && len(t.counts) >= t.limit {
			t.other += n
			continue
		}
		t.counts[k] += n
	}
	t.other += l.other
	t.mu.Unlock()
	clear(l.counts)
	l.other = 0
}

// Snapshot은 후보를 많이 센 것부터 돌려주고, 기타(상한을 넘어 표에 넣지 못한 건수)를 함께 돌려준다.
//
// 지표·화면으로 내보내는 길은 아직 없다 — /internal/metrics에 넣으려면 spec(ops-metrics.yaml) 변경이 먼저다
// (docs/plan/tasks/D3.md 결과 절 남은 문제). 지금은 이 함수가 유일한 읽는 길이다.
func (t *Table) Snapshot() (candidates []Candidate, other uint64) {
	t.mu.Lock()
	defer t.mu.Unlock()
	candidates = make([]Candidate, 0, len(t.counts))
	for k, n := range t.counts {
		candidates = append(candidates, Candidate{DeviceType: k.deviceType, ParserID: k.parserID,
			Token: string(k.tok[:k.tokLen]), Count: n})
	}
	sort.Slice(candidates, func(i, j int) bool {
		a, b := candidates[i], candidates[j]
		if a.Count != b.Count {
			return a.Count > b.Count
		}
		if a.DeviceType != b.DeviceType {
			return a.DeviceType < b.DeviceType
		}
		if a.ParserID != b.ParserID {
			return a.ParserID < b.ParserID
		}
		return a.Token < b.Token
	})
	return candidates, t.other
}
