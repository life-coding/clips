// Package scan은 줄 하나를 파서 정의의 봉투(syslog)와 본문(CSV·LEEF·CEF·kv·JSON)으로 가른다.
//
// 모듈·칸 표를 모른다. 결과는 자리 칸(CSV 칸 번호) 목록과 이름 칸((이름, 값)) 목록뿐이고, 어느 칸을 어느
// 모듈 칸에 넣을지는 parse 패키지가 정한다. 형식 의미의 기준은 schema/golden/formats의 형식 골든이고
// ingest-java의 같은 패키지가 같은 기대값을 낸다(작업 A10, docs/plan/tasks/A10.md).
//
// 데이터 경로 규칙 (AGENTS.md §5.6):
//   - 정규식을 쓰지 않는다. 구분자 찾기와 앞으로만 가는 상태 기계뿐이다.
//   - 이벤트마다 할당하지 않는다. 값은 (시작, 끝) 위치이고, 이스케이프를 푼 값·JSON 경로 이름·제어문자를 지운
//     값만 Scanner가 들고 재사용하는 작업 버퍼에 쓴다.
//   - 입력은 적대적이다. 모든 루프는 줄 위치를 앞으로만 민다. 칸 수·칸 길이·이름 길이·깊이에 상한이 있다.
package scan

import (
	"bytes"

	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
)

// 봉투 칸의 정적 번호. schemagen.EnvelopeFields의 인덱스와 같다(TestEnvelopeNumbering).
const (
	EnvPri = iota
	EnvFacility
	EnvSeverity
	EnvVersion
	EnvTimestamp
	EnvHostname
	EnvAppName
	EnvProcID
	EnvMsgID
	// NumEnvelope는 봉투 칸 수다. 헤더 칸(leef·cef)의 정적 번호는 NumEnvelope부터다.
	NumEnvelope
)

// MaxNameBytes는 동적 이름(kv 키, CEF 확장 키, LEEF 속성, JSON 경로, SD 이름)의 상한이다.
// spec/openapi/log-onboarding.yaml SourceField.name의 maxLength와 같다.
const MaxNameBytes = 256

// 봉투 칸 길이 상한. RFC 5424 §6: HOSTNAME 255, APP-NAME 48, PROCID 128, MSGID 32. TIMESTAMP는 문법상
// 32바이트 안쪽이지만 소수 자릿수가 긴 장비를 받으려고 64로 둔다. SD-ID·PARAM-NAME 32(RFC 5424 §6.3).
const (
	maxTimestamp = 64
	maxHostname  = 255
	maxAppName   = 48
	maxProcID    = 128
	maxMsgID     = 32
	maxSDName    = 32
	// RFC 3164 §4.1.3은 TAG를 32자 이하로 적었다. 넘는 장비가 있어 48(5424 APP-NAME)로 둔다.
	maxTag = 48
)

// Span은 값 하나의 위치다. Start < 0이면 값이 없다. 위치는 [줄 | 작업 버퍼]를 이은 가상 버퍼 기준이다 —
// 이스케이프가 없는 값은 줄을 그대로 가리키고 복사하지 않는다.
type Span struct{ Start, End int32 }

// Absent는 값 없음이다.
var Absent = Span{-1, -1}

// Empty는 값이 없거나 길이가 0이다.
func (s Span) Empty() bool { return s.Start < 0 || s.End <= s.Start }

// Named는 이름 있는 칸 하나다.
type Named struct {
	// Static >= 0이면 정적 이름 번호(봉투 0..NumEnvelope-1, 헤더 NumEnvelope+i)이고 Key는 쓰지 않는다.
	// -1이면 줄에서 온 동적 이름이고 Key가 그 이름이다.
	Static int32
	Key    Span
	Val    Span
}

// Spec은 형식 정의를 스캐너가 바로 쓰는 모양으로 푼 것이다. 만든 뒤 읽기만 하므로 고루틴끼리 함께 써도 된다.
type Spec struct {
	Framing         schemagen.Framing
	FramingRequired bool
	Body            schemagen.BodyKind
	MinFields       int
	Limits          schemagen.Limits

	Delimiter byte // delimited
	Quote     byte // delimited: 0이면 따옴표를 해석하지 않는다

	HeaderCount   int // leef·cef 헤더 칸 수
	HeaderSep     byte
	PairSepHeader int // leef 2.0 속성 구분자 헤더 칸 번호. 없으면 -1

	PairSep   byte // leef·kv
	KVSep     byte // leef·kv
	Quote1    byte // kv 따옴표(0이면 없음)
	Quote2    byte
	Backslash bool // kv

	ArraysSkip bool // json
	MaxDepth   int  // json
}

// SpecOf는 생성된 파서 정의에서 Spec을 만든다.
func SpecOf(p *schemagen.Parser) Spec {
	s := Spec{
		Framing: p.Framing, FramingRequired: p.FramingRequired, Body: p.Body, MinFields: p.MinFields, Limits: p.Limits,
		Delimiter: p.Delimiter, Quote: p.Quote,
		HeaderCount: len(p.Header), HeaderSep: p.HeaderSep, PairSepHeader: p.PairSepHeader,
		PairSep: p.PairSep, KVSep: p.KVSep, Backslash: p.BackslashEscape,
		ArraysSkip: p.Arrays == schemagen.ArraysSkip, MaxDepth: p.MaxDepth,
	}
	if len(p.QuoteChars) > 0 {
		s.Quote1 = p.QuoteChars[0]
	}
	// 따옴표가 하나뿐이면 둘째 자리에도 같은 바이트를 둔다. 0으로 두면 NUL로 시작하는 값을 따옴표 값으로 읽는다.
	s.Quote2 = s.Quote1
	if len(p.QuoteChars) > 1 {
		s.Quote2 = p.QuoteChars[1]
	}
	return s
}

// controlByte는 parse-rules.json의 control_char_policy가 지우는 C0 제어문자다. Tab·LF·CR은 남긴다.
var controlByte = func() (t [256]bool) {
	for b := 0; b < 0x20; b++ {
		t[b] = b != 0x09 && b != 0x0A && b != 0x0D
	}
	return t
}()

// Scanner는 줄 하나를 가른다.
//
// **여러 고루틴에서 동시에 쓰면 안 된다.** 결과와 작업 버퍼를 재사용한다. 결과(Pos·Named·Bytes)는 다음 Scan
// 호출 전까지만 유효하다.
type Scanner struct {
	// Pos는 delimited의 칸(칸 번호 = 인덱스)이다. 다른 본문에서는 비어 있다.
	Pos []Span
	// Named는 봉투 칸, 헤더 칸, 본문 키의 (이름, 값)이다. 줄에 나온 순서다.
	Named []Named
	// Sanitized는 값에서 지운 제어문자 수다.
	Sanitized int
	// Malformed는 거절할 정도는 아니지만 형식에 맞지 않는 토막이 있었다는 뜻이다(LEEF·kv의 '=' 없는 쌍,
	// 빈 키, CEF 확장의 키 모양이 아닌 시작). 그 토막은 raw에만 남는다.
	Malformed bool
	// BodyStart는 본문이 시작하는 줄 안 위치다(봉투를 벗긴 뒤).
	BodyStart int

	line    []byte
	lineLen int32
	work    []byte
	fields  int // 칸 상한(max_fields)에 세는 수
	dirty   bool
	stack   []jsonFrame
	path    []byte
}

// New는 Scanner를 만든다. 작업 버퍼는 처음 몇 건에서 자란 뒤 재사용된다.
func New() *Scanner {
	return &Scanner{
		Pos:   make([]Span, 0, 256),
		Named: make([]Named, 0, 256),
		work:  make([]byte, 0, 4<<10),
		stack: make([]jsonFrame, 0, 32),
		path:  make([]byte, 0, MaxNameBytes),
	}
}

// Bytes는 값의 바이트다. 값이 없으면 nil. 돌려준 슬라이스는 다음 Scan 전까지만 유효하다.
func (s *Scanner) Bytes(v Span) []byte {
	if v.Start < 0 {
		return nil
	}
	if v.Start >= s.lineLen {
		return s.work[v.Start-s.lineLen : v.End-s.lineLen]
	}
	return s.line[v.Start:v.End]
}

// Key는 동적 이름 칸의 이름 바이트다.
func (s *Scanner) Key(n *Named) []byte { return s.Bytes(n.Key) }

// Scan은 line을 spec대로 가른다. 거절이면 (이유, false)다. line은 다음 Scan 전까지 바뀌면 안 된다(값이 줄을
// 가리킨다).
//
// 검사 순서는 줄 길이 → 빈 줄 → 봉투 → 본문(칸 상한·칸 길이·문법) → 칸 수 하한이다. ingest-java와 같다.
func (s *Scanner) Scan(line []byte, sp *Spec) (schemagen.RejectReason, bool) {
	s.Pos = s.Pos[:0]
	s.Named = s.Named[:0]
	s.Sanitized = 0
	s.Malformed = false
	s.BodyStart = 0
	s.line = line
	s.lineLen = int32(len(line))
	s.work = s.work[:0]
	s.fields = 0
	if len(line) > sp.Limits.MaxLineBytes {
		return schemagen.RejectLineTooLong, false
	}
	if isBlank(line) {
		return schemagen.RejectEmptyLine, false
	}
	s.dirty = false
	for _, b := range line {
		if controlByte[b] {
			s.dirty = true
			break
		}
	}
	if reason, ok := s.envelope(line, sp); !ok {
		return reason, false
	}
	var reason schemagen.RejectReason
	ok := false
	switch sp.Body {
	case schemagen.BodyDelimited:
		reason, ok = s.delimited(line, sp)
	case schemagen.BodyLEEF:
		reason, ok = s.leef(line, sp)
	case schemagen.BodyCEF:
		reason, ok = s.cef(line, sp)
	case schemagen.BodyKV:
		reason, ok = s.kv(line, sp)
	case schemagen.BodyJSON:
		reason, ok = s.json(line, sp)
	default:
		return schemagen.RejectFramingInvalid, false
	}
	if !ok {
		return reason, false
	}
	if s.dirty {
		s.sanitize()
	}
	return 0, true
}

func isBlank(line []byte) bool {
	for _, b := range line {
		if b != ' ' && b != '\t' && b != '\r' && b != '\n' {
			return false
		}
	}
	return true
}

// addStatic은 정적 이름 칸을 더한다. 봉투·헤더 칸은 수가 정해져 있어 칸 상한에 세지 않는다.
func (s *Scanner) addStatic(id int, v Span) {
	s.Named = append(s.Named, Named{Static: int32(id), Key: Absent, Val: v})
}

// addDynamic은 줄에서 온 이름의 칸을 더한다. 칸 상한을 넘으면 false.
func (s *Scanner) addDynamic(key, v Span, sp *Spec) bool {
	s.fields++
	if s.fields > sp.Limits.MaxFields {
		return false
	}
	s.Named = append(s.Named, Named{Static: -1, Key: key, Val: v})
	return true
}

// workPos는 작업 버퍼에 다음에 쓸 바이트의 가상 위치다.
func (s *Scanner) workPos() int32 { return s.lineLen + int32(len(s.work)) }

// spanOf는 줄 위치 [a, b)의 Span이다.
func spanOf(a, b int) Span { return Span{int32(a), int32(b)} }

// sanitize는 제어문자가 든 값·동적 이름을 지운 사본으로 바꾼다(control_char_policy). 줄에 제어문자가 하나라도
// 있을 때만 부른다 — 대부분의 줄은 이 비용을 내지 않는다.
func (s *Scanner) sanitize() {
	for i := range s.Pos {
		s.Pos[i] = s.cleaned(s.Pos[i])
	}
	for i := range s.Named {
		n := &s.Named[i]
		n.Val = s.cleaned(n.Val)
		if n.Static < 0 {
			n.Key = s.cleaned(n.Key)
		}
	}
}

func (s *Scanner) cleaned(v Span) Span {
	if v.Empty() {
		return v
	}
	b := s.Bytes(v)
	has := false
	for _, c := range b {
		if controlByte[c] {
			has = true
			break
		}
	}
	if !has {
		return v
	}
	start := s.workPos()
	// b가 작업 버퍼를 가리킬 수 있다. 덧붙이는 동안 버퍼가 옮겨질 수 있으므로 위치로 읽는다.
	from, to := v.Start, v.End
	for i := from; i < to; i++ {
		c := s.byteAt(i)
		if controlByte[c] {
			s.Sanitized++
			continue
		}
		s.work = append(s.work, c)
	}
	return Span{start, s.workPos()}
}

func (s *Scanner) byteAt(i int32) byte {
	if i >= s.lineLen {
		return s.work[i-s.lineLen]
	}
	return s.line[i]
}

// hasPrefix는 line[at:]이 prefix로 시작하는가다.
func hasPrefix(line []byte, at int, prefix []byte) bool {
	return at >= 0 && at <= len(line) && bytes.HasPrefix(line[at:], prefix)
}

var (
	leefMagic = []byte("LEEF:")
	cefMagic  = []byte("CEF:")
)

// magicOf는 본문 형식의 표지다. 표지가 있는 형식은 RFC 3164 TAG 자리에서 표지를 알아봐야 한다(§1, A10.md).
func magicOf(body schemagen.BodyKind) []byte {
	switch body {
	case schemagen.BodyLEEF:
		return leefMagic
	case schemagen.BodyCEF:
		return cefMagic
	}
	return nil
}

func isDigit(b byte) bool { return b >= '0' && b <= '9' }

// appendUint는 작업 버퍼에 10진수를 쓴다(strconv 없이 — 할당하지 않는다).
func (s *Scanner) appendUint(v int) Span {
	start := s.workPos()
	var digits [20]byte
	i := len(digits)
	for {
		i--
		digits[i] = byte('0' + v%10)
		v /= 10
		if v == 0 {
			break
		}
	}
	s.work = append(s.work, digits[i:]...)
	return Span{start, s.workPos()}
}
