package catalog

// 고르기 표(Selector, S33 — docs/spec/ingest-config.md §4.12·§4.13, IC-R23·R31·N16·N17): 장비의 **유효 로그 유형 목록** 하나를
// 미리 "형식 칸" 몇 개로 묶어 둔 표다. 줄마다 두 번만 본다 — ① 줄 머리 바이트 비교로 형식 칸을 고르고(R1) ② 그 형식으로 한 번
// 나눈 뒤 종류 칸 값으로 합친 종류 표를 한 번 찾는다(R2). S16 형식 묶음(ShapeGroup)과 콘텐츠 묶음 안의 module_id_source 고르기를
// 목록 전체로 넓힌 것이라, 목록이 기본 제공 묶음 하나뿐이면 결과가 예전 ShapeGroup.Select와 같다.
//
// 표는 스냅샷을 적용할 때 만든다(수신 경로 밖). 만든 뒤 바뀌지 않으므로 여러 고루틴이 함께 읽어도 된다. 줄마다의 고르기는
// 할당하지 않고, 비교 바이트 상한은 형식 칸 8 × 조건 4 × 1024다(§4.3.1과 같다).
//
// 장비 중립(ADR-0009): 형식·조건·종류 값은 전부 콘텐츠·사용자 정의의 값이다. 엔진은 장비 이름을 모른다.

import (
	"fmt"
	"slices"
	"strings"

	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
)

// 상한 (ingest-config.md IC-N17). server가 저장할 때 막고 ingest가 스냅샷 검증에서 다시 본다.
const (
	// MaxListLogTypes는 장비 하나의 유효 목록에 든 로그 유형 수 상한이다.
	MaxListLogTypes = 32
	// MaxFormats는 유효 목록 하나의 형식 칸 수 상한이다. 형식 묶음 상한(shapeGroupMax)과 같아 줄당 최악 비교 비용이 늘지 않는다.
	MaxFormats = shapeGroupMax
)

// 겹침 규칙의 이름(ingest-config.md §4.12 R5). SelectorError.Rule 값이다.
const (
	RuleTwoUnconditioned = "R5-a" // 조건 없는 형식 칸이 둘 이상
	RuleSameCondition    = "R5-b" // 조건이 똑같은 형식 칸 둘
	RuleSameKind         = "R5-c" // 한 형식 칸에서 같은 종류 칸 값을 두 유형이 가짐(기본 제공 종류 포함)
	RuleTwoReceivers     = "R5-d" // 한 형식 칸에 받는 쪽이 둘
	RuleOwnerMissing     = "R5-e" // format_of의 주인이 목록에 없음
	RuleLimit            = "R5-f" // 상한(IC-N17)
	RuleNoKindColumn     = "R4"   // 주인에 종류 칸이 없는데(받는 쪽) 같은 형식에 종류를 더함
)

// SelectorError는 유효 목록을 고르기 표로 만들 수 없는 이유다. 스냅샷 검증이 이것을 이유로 적고 앞 판을 유지한다(IC-N9).
type SelectorError struct {
	Rule   string // Rule* 상수
	Reason string
}

func (e *SelectorError) Error() string { return e.Rule + ": " + e.Reason }

func selErr(rule, format string, args ...any) *SelectorError {
	return &SelectorError{Rule: rule, Reason: fmt.Sprintf(format, args...)}
}

// Format은 형식 칸 하나다(§4.12 "형식 칸"). 만든 뒤 읽기만 한다.
type Format struct {
	// Owner는 형식(framing·body·limits·module_id_source)을 가진 정의다. 줄은 Owner.Spec으로 한 번 나눈다.
	Owner *Parser
	// OwnerLogTypeID는 형식 주인의 로그 유형 ID다 — 처음 보는 종류 후보 키의 셋째 값(§4.12 R2, ops-metrics CandidateCounter).
	// 기본 제공 정의는 파서 id, 사용자 유형은 log_type_id다.
	OwnerLogTypeID string
	// Receiver는 종류 표에 없는 줄을 모두 받는 모듈이다(module_id_source const). 없으면 nil.
	Receiver *Module

	when  []shapeCheck
	kinds map[string]*Module // 종류 칸 값 → 모듈. 주인과 같은 형식 유형들의 모듈을 합쳤다
	// ownKinds면 kinds가 주인 파서의 표 그대로다(복사하지 않음). 종류를 더할 때 처음 한 번 복사한다.
	ownKinds bool
}

// ModuleByToken은 종류 칸 값으로 모듈을 찾는다. 없으면 받는 쪽, 그것도 없으면 nil(unknown_module).
// []byte → string 변환은 map 조회에서 할당하지 않는다.
func (f *Format) ModuleByToken(token []byte) *Module {
	if m := f.kinds[string(token)]; m != nil {
		return m
	}
	return f.Receiver
}

// Kinds는 종류 표의 항목 수다(진단·시험용).
func (f *Format) Kinds() int { return len(f.kinds) }

// matches는 줄 머리가 조건을 모두 만족하는가다. 할당하지 않는다.
func (f *Format) matches(line []byte) bool {
	for i := range f.when {
		if !f.when[i].match(line) {
			return false
		}
	}
	return true
}

// Selector는 유효 목록 하나의 고르기 표다. 같은 목록의 장비는 표 하나를 함께 쓴다(§4.13 "함께 쓰기").
type Selector struct {
	// cond는 조건 있는 형식 칸이다 — 유효 목록 순서(한 기본 제공 묶음 안은 그 묶음의 order 순).
	cond []*Format
	// fallback은 조건 없는 형식 칸(0~1개)이다.
	fallback *Format
	// only는 형식 칸이 하나뿐일 때 그 칸이다 — 이때는 줄 모양을 보지 않는다(R1 "하나뿐이면 건너뛴다").
	only *Format
	// logTypeIDs는 이 표를 만든 유효 목록이다(진단용).
	logTypeIDs []string
	ownerIDs   []string
}

// Select는 줄의 형식 칸을 고른다(R1). 조건이 모두 맞는 첫 칸, 없으면 조건 없는 칸, 그것도 없으면 nil — 처음 보는 형식
// (거절 shape_unmatched). 할당하지 않는다.
func (s *Selector) Select(line []byte) *Format {
	if s.only != nil {
		return s.only
	}
	for _, f := range s.cond {
		if f.matches(line) {
			return f
		}
	}
	return s.fallback
}

// Formats는 형식 칸 수다.
func (s *Selector) Formats() int {
	n := len(s.cond)
	if s.fallback != nil {
		n++
	}
	return n
}

// LogTypeIDs는 이 표를 만든 유효 목록이다. 돌려준 슬라이스를 바꾸지 않는다.
func (s *Selector) LogTypeIDs() []string { return s.logTypeIDs }

// OwnerIDs는 형식 칸 주인의 로그 유형 ID다(고르는 순서 — 조건 있는 칸, 끝에 조건 없는 칸). 진단용. 바꾸지 않는다.
func (s *Selector) OwnerIDs() []string { return s.ownerIDs }

// ListEntry는 유효 목록의 항목 하나다: 로그 유형 ID와 그 판의 파서.
type ListEntry struct {
	LogTypeID string
	Parser    *Parser
}

// NewSelector는 유효 목록으로 고르기 표를 만든다. 빈 목록이면 (nil, nil) — 로그 유형이 없는 장비다(봉투와 원문만).
//
// 형식 칸 만들기(§4.12): 자기 형식을 가진 정의마다 칸 하나 — 기본 제공 정의가 형식 묶음이면 멤버 각각이 칸이다. format_of로 주인의
// 형식을 쓰는 정의는 주인 칸의 종류 표에 모듈을 더하거나(종류 칸 값 = 모듈 logId) 받는 쪽이 된다(module_id_source const).
// 같은 파서를 가리키는 ID가 둘 나오면 앞의 것만 쓴다(유효 목록 규칙 "같은 ID가 두 번 나오면 앞의 것만"과 같은 뜻).
//
// 겹침(R5 a~f, R4)이면 *SelectorError다. 데이터 경로가 아니다.
func NewSelector(list []ListEntry) (*Selector, error) {
	if len(list) == 0 {
		return nil, nil
	}
	if len(list) > MaxListLogTypes {
		return nil, selErr(RuleLimit, "유효 목록 %d개가 상한 %d를 넘는다", len(list), MaxListLogTypes)
	}
	ids := make([]string, 0, len(list))
	ltOf := map[*Parser]string{}
	for _, e := range list {
		if e.Parser == nil {
			return nil, fmt.Errorf("로그 유형 %q의 파서가 없다", e.LogTypeID)
		}
		ids = append(ids, e.LogTypeID)
		if _, dup := ltOf[e.Parser]; !dup {
			ltOf[e.Parser] = e.LogTypeID
		}
	}
	b := &selectorBuilder{ltOf: ltOf, byOwner: map[*Parser]*Format{}}
	done := map[*Parser]bool{}
	// 1단계: 형식 주인. 2단계: format_of(주인이 목록 뒤에 와도 된다).
	for _, e := range list {
		if e.Parser.FormatOwner == nil && !done[e.Parser] {
			done[e.Parser] = true
			if err := b.addOwner(e.Parser); err != nil {
				return nil, err
			}
		}
	}
	for _, e := range list {
		p := e.Parser
		if p.FormatOwner == nil || done[p] {
			continue
		}
		done[p] = true
		f := b.byOwner[p.FormatOwner]
		if f == nil {
			return nil, selErr(RuleOwnerMissing, "로그 유형 %s의 format_of 주인 %s가 이 유효 목록에 없다", e.LogTypeID, p.FormatOwner.ID)
		}
		if err := b.addKinds(f, p, e.LogTypeID); err != nil {
			return nil, err
		}
	}
	return b.finish(ids)
}

type selectorBuilder struct {
	ltOf    map[*Parser]string
	byOwner map[*Parser]*Format
	order   []*Format // 만든 순서(유효 목록 순)
}

// addOwner는 자기 형식을 가진 정의 p의 칸을 더한다. p가 형식 묶음에 들면 묶음 멤버 모두를 묶음 order 순으로 더한다.
func (b *selectorBuilder) addOwner(p *Parser) error {
	members := []*Parser{p}
	if g := p.Shape; g != nil {
		members = members[:0]
		for i := range g.members {
			members = append(members, g.members[i].parser)
		}
		if g.Default != nil {
			members = append(members, g.Default)
		}
	}
	for _, m := range members {
		if b.byOwner[m] != nil {
			continue // 같은 묶음의 다른 멤버가 목록에 먼저 나와 이미 더했다
		}
		lt, ok := b.ltOf[m]
		if !ok {
			lt = m.ID // 목록에 직접 없는 묶음 멤버 — 기본 제공은 파서 id가 로그 유형 ID다
		}
		f := &Format{Owner: m, OwnerLogTypeID: lt, when: m.when}
		if m.ModuleSource == schemagen.ModuleSourceConst {
			f.Receiver = m.ConstModule
			f.kinds = map[string]*Module{}
		} else {
			f.kinds, f.ownKinds = m.byToken, true
		}
		b.byOwner[m] = f
		b.order = append(b.order, f)
	}
	return nil
}

// addKinds는 format_of 정의 p의 모듈을 주인 칸 f에 더한다.
func (b *selectorBuilder) addKinds(f *Format, p *Parser, lt string) error {
	if p.ModuleSource == schemagen.ModuleSourceConst {
		if f.Receiver != nil {
			return selErr(RuleTwoReceivers, "형식 칸 %s에 받는 쪽이 둘이다(%s, %s)", f.OwnerLogTypeID, f.Receiver.Key, lt)
		}
		f.Receiver = p.ConstModule
		return nil
	}
	if f.Owner.ModuleSource == schemagen.ModuleSourceConst {
		return selErr(RuleNoKindColumn, "형식 칸 %s의 주인에 종류 칸이 없어(받는 쪽) 로그 유형 %s의 종류를 더할 수 없다", f.OwnerLogTypeID, lt)
	}
	if f.ownKinds {
		own := make(map[string]*Module, len(f.kinds)+len(p.byToken))
		for k, m := range f.kinds {
			own[k] = m
		}
		f.kinds, f.ownKinds = own, false
	}
	for tok, m := range p.byToken {
		if prev, dup := f.kinds[tok]; dup {
			return selErr(RuleSameKind, "형식 칸 %s에서 종류 칸 값 %q를 %s와 %s가 함께 가진다", f.OwnerLogTypeID, clipText(tok), prev.Key, m.Key)
		}
		f.kinds[tok] = m
	}
	return nil
}

func (b *selectorBuilder) finish(ids []string) (*Selector, error) {
	if len(b.order) > MaxFormats {
		return nil, selErr(RuleLimit, "형식 칸 %d개가 상한 %d를 넘는다", len(b.order), MaxFormats)
	}
	s := &Selector{logTypeIDs: ids}
	seen := map[string]string{}
	for _, f := range b.order {
		if len(f.when) == 0 {
			if s.fallback != nil {
				return nil, selErr(RuleTwoUnconditioned, "조건 없는 형식 칸이 둘이다(%s, %s) — 하나에 줄 모양 조건을 정한다",
					s.fallback.OwnerLogTypeID, f.OwnerLogTypeID)
			}
			s.fallback = f
			continue
		}
		key := conditionKey(f.when)
		if prev, dup := seen[key]; dup {
			return nil, selErr(RuleSameCondition, "형식 칸 %s와 %s의 줄 모양 조건이 똑같다", prev, f.OwnerLogTypeID)
		}
		seen[key] = f.OwnerLogTypeID
		s.cond = append(s.cond, f)
	}
	for _, f := range s.cond {
		s.ownerIDs = append(s.ownerIDs, f.OwnerLogTypeID)
	}
	if s.fallback != nil {
		s.ownerIDs = append(s.ownerIDs, s.fallback.OwnerLogTypeID)
	}
	if len(b.order) == 1 {
		s.only = b.order[0]
	}
	return s, nil
}

// conditionKey는 조건 목록의 순서 없는 비교 키다(R5-b "조건이 똑같은"). 조건은 AND라 순서가 뜻을 바꾸지 않는다.
func conditionKey(when []shapeCheck) string {
	parts := make([]string, len(when))
	for i, c := range when {
		parts[i] = fmt.Sprintf("%d:%s", c.within, c.bytes)
	}
	slices.Sort(parts)
	return strings.Join(parts, "\x00")
}

// clipText는 이유 문구에 넣는 값을 자른다(종류 칸 값은 사용자 입력이다).
func clipText(s string) string {
	if len(s) > 64 {
		return s[:64] + "…"
	}
	return s
}
