// Package parse는 줄 하나를 파서 정의대로 가르고 공통 모델로 정규화해서 JournalRecord
// 바이트로 쓴다.
//
// 데이터 경로 규칙 (AGENTS.md §5.6):
//   - 정규식을 쓰지 않는다. 구분자 바이트로 가르기, 첫 '=' 찾기, 고정 위치 읽기뿐이다
//     (schema/README.md §5).
//   - 이벤트마다 할당하지 않는다. 칸은 줄을 가리키는 (시작, 끝) 쌍이고, 모든 작업 버퍼는
//     Parser가 들고 재사용한다. BenchmarkParse가 이것을 -benchmem으로 보인다.
//   - 장비·모듈 이름으로 분기하지 않는다. 차이는 전부 catalog의 표 값이다 (ADR-0009).
//
// 의미의 기준은 schema/generator의 기준 구현(ReferenceParser, ReferenceMapper)과 골든
// 기대값(schema/golden)이다. 입력은 적대적이다 — 어떤 바이트가 와도 panic하지 않고 그 건만
// 거절 이유를 센다 (docs/coding-rules.md §3.1).
package parse

import (
	"bytes"

	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
)

// Source는 줄 하나를 받은 맥락이다. 장비·테넌트는 로그 내용이 아니라 리스너 설정과
// 송신 주소로 정한다 (spec/openapi/ingest.yaml "장비 식별과 테넌트").
type Source struct {
	Parser     *catalog.Parser
	RecvTimeUS int64
	TenantID   uint32
	SiteID     uint32
	DeviceID   uint64
	DeviceType uint32
	// Flags는 ingest가 파싱 전에 정한 비트다(예: FlagDeviceUnknown).
	Flags uint32
}

// Outcome은 한 줄의 처리 결과다. 지표에 쓴다.
type Outcome struct {
	// Skipped면 레코드를 쓰지 않았다(빈 줄 — 보존할 내용이 없다).
	Skipped bool
	// Failed면 파서가 거절했다. 레코드는 raw만 담고 FLAG_PARSE_FAILED가 선다
	// (파싱 실패는 버리지 않는다, spec/openapi/ingest.yaml "성공의 뜻").
	Failed bool
	Reason schemagen.RejectReason // Failed·Skipped일 때 이유
	Module *catalog.Module        // 성공했을 때만
	Flags  uint32
	// EventTimeUS는 레코드의 event_time_us다. Writer.AppendRaw에 함께 넘긴다.
	EventTimeUS int64
	// Sanitized는 값에서 지운 제어문자 수다.
	Sanitized int
}

// span은 칸 하나의 위치다. start < 0이면 값이 없다.
type span struct{ start, end int32 }

var absent = span{-1, -1}

// controlByte는 parse-rules.json의 control_char_policy가 지우는 C0 제어문자다.
// Tab(0x09)·LF(0x0A)·CR(0x0D)은 지우지 않는다.
var controlByte = func() (t [256]bool) {
	for b := 0; b < 0x20; b++ {
		t[b] = b != 0x09 && b != 0x0A && b != 0x0D
	}
	return t
}()

// Parser는 줄 하나를 레코드 하나로 바꾼다.
//
// **여러 고루틴에서 동시에 쓰면 안 된다.** 작업 버퍼를 재사용하기 때문이다. 파싱 일꾼마다
// 하나씩 둔다. Catalog는 읽기 전용이라 함께 써도 된다.
type Parser struct {
	cat         *catalog.Catalog
	maxRawBytes int

	src    []byte // 칸 위치가 가리키는 버퍼: 줄 자체 또는 clean
	clean  []byte // 제어문자를 지운 사본. 제어문자가 있는 줄에서만 쓴다
	toks   []span // 가른 토막(CSV 칸, LEEF 헤더)
	vals   []span // 모듈 칸 번호 → 값
	outs   []outField
	rawSet []bool // 칸 번호 → raw.<칸>을 이미 담았는가
	fields []byte // 인코딩한 Field들
	upper  []byte // 대소문자 무시 사전 조회용

	partial   bool
	sanitized int
	// eventTimeKnown은 매핑이 event_time을 채웠는가다. 0도 올바른 시각이라 값으로 가를 수 없다.
	eventTimeKnown bool
}

// New는 Parser를 만든다. maxRawBytes는 JournalRecord.raw 상한이다 — 넘는 줄은 잘라서
// 담고 FLAG_RAW_TRUNCATED를 세운다 (spec/journal/segment-format.md §7).
func New(cat *catalog.Catalog, maxRawBytes int) *Parser {
	return &Parser{
		cat:         cat,
		maxRawBytes: maxRawBytes,
		toks:        make([]span, 0, 256),
		vals:        make([]span, 0, 256),
		outs:        make([]outField, 0, 256),
		rawSet:      make([]bool, 0, 256),
		fields:      make([]byte, 0, 16<<10),
		upper:       make([]byte, 0, 64),
	}
}

// AppendRecord는 line을 파싱해서 JournalRecord 하나를 dst 뒤에 붙인다.
//
// line은 프레이밍(줄바꿈, octet-count)을 벗긴 메시지 하나다. 호출 중에만 읽고 보관하지
// 않는다. 빈 줄이면 아무것도 붙이지 않고 Outcome.Skipped를 돌려준다. 그 밖의 거절은
// raw만 담은 레코드를 쓴다.
func (p *Parser) AppendRecord(dst, line []byte, src *Source) ([]byte, Outcome) {
	h := header{
		recvTimeUS:    src.RecvTimeUS,
		tenantID:      src.TenantID,
		siteID:        src.SiteID,
		deviceID:      src.DeviceID,
		deviceType:    src.DeviceType,
		schemaVersion: p.cat.SchemaVersion,
		flags:         src.Flags,
	}
	p.fields = p.fields[:0]
	p.partial = false
	p.sanitized = 0
	p.eventTimeKnown = false
	p.src = line

	mod, reason, ok := p.parseLine(line, src.Parser)
	out := Outcome{Sanitized: p.sanitized}
	if !ok {
		if reason == schemagen.RejectEmptyLine {
			out.Skipped, out.Reason = true, reason
			return dst, out
		}
		out.Failed, out.Reason = true, reason
		h.flags |= FlagParseFailed
	} else {
		out.Module = mod
		h.moduleID = mod.ID
		p.normalize(mod, &h)
		if p.partial {
			h.flags |= FlagParsePartial
		}
	}

	if !p.eventTimeKnown {
		// event_time을 알 수 없다(줄 전체 파싱 실패, 시각 칸이 비었거나 변환 실패). 수신 시각으로 채운다
		// — 0으로 두면 저장소의 1970 파티션에 쌓이고 보관 TTL에 바로 걸려 사라진다(lead 결정
		// 2026-12-02, S3). 구분은 기존 플래그로 한다: FLAG_PARSE_FAILED, 또는 PARTIAL + raw.<시각 칸>.
		h.eventTimeUS = h.recvTimeUS
	}
	raw := line
	if len(raw) > p.maxRawBytes {
		raw = raw[:p.maxRawBytes]
		h.flags |= FlagRawTruncated
	}
	out.Flags = h.flags
	out.EventTimeUS = h.eventTimeUS
	return appendRecord(dst, &h, raw, p.fields), out
}

// parseLine은 기준 구현 ReferenceParser.parse와 같은 순서로 검사한다.
func (p *Parser) parseLine(line []byte, pd *catalog.Parser) (*catalog.Module, schemagen.RejectReason, bool) {
	if len(line) > pd.Limits.MaxLineBytes {
		return nil, schemagen.RejectLineTooLong, false
	}
	if isBlank(line) {
		return nil, schemagen.RejectEmptyLine, false
	}
	body := 0
	if pd.Framing == schemagen.FramingSyslogRFC5424 {
		msg := syslogMsgStart(line)
		if msg < 0 {
			if pd.FramingRequired {
				return nil, schemagen.RejectFramingInvalid, false
			}
			msg = 0 // 헤더가 없어도 되는 정의다. 줄 전체를 본문으로 본다
		}
		body = msg
	}
	dirty := false
	for _, b := range line[body:] {
		if controlByte[b] {
			dirty = true
			break
		}
	}
	if pd.Body == schemagen.BodyDelimited {
		return p.parseDelimited(line, body, pd, dirty)
	}
	return p.parseLEEF(line, body, pd, dirty)
}

func isBlank(line []byte) bool {
	for _, b := range line {
		if b != ' ' && b != '\t' && b != '\r' && b != '\n' {
			return false
		}
	}
	return true
}

// syslogMsgStart는 RFC 5424 헤더를 벗긴 MSG의 시작 위치다. 헤더 모양이 아니면 -1.
//
//	<PRI>VERSION SP TIMESTAMP SP HOSTNAME SP APP-NAME SP PROCID SP MSGID SP SD SP MSG
//
// SD는 '-' 또는 '[...]' 묶음이다. 공백 기준 전진만 한다(정규식 없음).
func syslogMsgStart(line []byte) int {
	if len(line) == 0 || line[0] != '<' {
		return -1
	}
	gt := bytes.IndexByte(line, '>')
	if gt < 0 {
		return -1
	}
	cursor := gt + 1
	// VERSION, TIMESTAMP, HOSTNAME, APP-NAME, PROCID, MSGID
	for i := 0; i < 6; i++ {
		sp := bytes.IndexByte(line[cursor:], ' ')
		if sp < 0 {
			return -1
		}
		cursor += sp + 1
	}
	if cursor >= len(line) {
		return -1
	}
	if line[cursor] == '-' {
		sp := bytes.IndexByte(line[cursor:], ' ')
		if sp < 0 {
			return -1
		}
		return cursor + sp + 1
	}
	if line[cursor] != '[' {
		return -1
	}
	for cursor < len(line) && line[cursor] == '[' {
		for cursor < len(line) && line[cursor] != ']' {
			// RFC 5424 §6.3.3: 값 안의 ']'는 '\]'로 쓴다.
			if line[cursor] == '\\' && cursor+1 < len(line) {
				cursor++
			}
			cursor++
		}
		if cursor >= len(line) {
			return -1
		}
		cursor++ // ']'
	}
	if cursor >= len(line) || line[cursor] != ' ' {
		return -1
	}
	return cursor + 1
}

// cleanSpan은 line[s]의 제어문자를 지운 사본을 p.clean 뒤에 붙이고 그 위치를 돌려준다.
func (p *Parser) cleanSpan(line []byte, s span) span {
	start := int32(len(p.clean))
	for _, b := range line[s.start:s.end] {
		if controlByte[b] {
			p.sanitized++
			continue
		}
		p.clean = append(p.clean, b)
	}
	return span{start, int32(len(p.clean))}
}

// at은 칸 위치의 바이트다. 칸 위치는 파싱이 끝난 뒤의 p.src 기준이다.
func (p *Parser) at(s span) []byte { return p.src[s.start:s.end] }

func (p *Parser) resetVals(n int) {
	p.vals = p.vals[:0]
	for i := 0; i < n; i++ {
		p.vals = append(p.vals, absent)
	}
}

func (p *Parser) parseDelimited(line []byte, body int, pd *catalog.Parser, dirty bool) (*catalog.Module, schemagen.RejectReason, bool) {
	p.toks = p.toks[:0]
	start := body
	for {
		i := bytes.IndexByte(line[start:], pd.Delimiter)
		end := len(line)
		if i >= 0 {
			end = start + i
		}
		if end-start > pd.Limits.MaxFieldBytes {
			return nil, schemagen.RejectFieldTooLong, false
		}
		if len(p.toks) >= pd.Limits.MaxFields {
			return nil, schemagen.RejectTooManyFields, false
		}
		p.toks = append(p.toks, span{int32(start), int32(end)})
		if i < 0 {
			break
		}
		start = end + 1
	}
	if dirty {
		p.clean = p.clean[:0]
		for i, t := range p.toks {
			p.toks[i] = p.cleanSpan(line, t)
		}
		p.src = p.clean
	}
	if len(p.toks) < pd.MinFields || pd.ModuleIDColumn < 0 || pd.ModuleIDColumn >= len(p.toks) {
		return nil, schemagen.RejectTooFewFields, false
	}
	mod := pd.ModuleByToken(p.at(p.toks[pd.ModuleIDColumn]))
	if mod == nil {
		return nil, schemagen.RejectUnknownModule, false
	}

	// field_count_rules: 칸이 모자라면 있는 만큼 매핑하고, 넘치면 초과분은 raw에만 남는다.
	// 끝 구분자 때문에 생긴 빈 칸은 값이 없으니 세지 않는다 (parsers/parse-rules.json).
	declared := len(mod.Columns)
	extraWithValue := false
	for i := declared; i < len(p.toks); i++ {
		if p.toks[i].end > p.toks[i].start {
			extraWithValue = true
			break
		}
	}
	p.partial = len(p.toks) < declared || extraWithValue || p.sanitized > 0
	p.resetVals(declared)
	usable := min(len(p.toks), declared)
	for i := 0; i < usable; i++ {
		if t := p.toks[i]; t.end > t.start {
			p.vals[i] = t
		}
	}
	return mod, 0, true
}

func (p *Parser) parseLEEF(line []byte, body int, pd *catalog.Parser, dirty bool) (*catalog.Module, schemagen.RejectReason, bool) {
	p.toks = p.toks[:0]
	p.clean = p.clean[:0]
	// 헤더: 구분자로 끝나는 토막을 헤더 칸 수만큼 읽는다. 마지막 구분자 뒤가 본문이다.
	cursor := body
	for len(p.toks) < len(pd.LEEFHeader) {
		i := bytes.IndexByte(line[cursor:], pd.LEEFHeaderSep)
		if i < 0 {
			cursor = len(line)
			break
		}
		t := span{int32(cursor), int32(cursor + i)}
		if dirty {
			t = p.cleanSpan(line, t)
		}
		p.toks = append(p.toks, t)
		cursor += i + 1
	}
	if dirty {
		p.src = p.clean
	}
	if len(p.toks) < pd.MinFields {
		return nil, schemagen.RejectTooFewFields, false
	}
	if !bytes.HasPrefix(p.at(p.toks[0]), leefMagic) {
		return nil, schemagen.RejectFramingInvalid, false
	}
	if pd.LEEFModuleHeader >= len(p.toks) {
		return nil, schemagen.RejectTooFewFields, false
	}
	mod := pd.ModuleByToken(p.at(p.toks[pd.LEEFModuleHeader]))
	if mod == nil {
		return nil, schemagen.RejectUnknownModule, false
	}

	// 헤더가 속성 구분자를 지정하면(한 바이트) 그 값이 이긴다. 'x09' 같은 표기는 기준
	// 구현이 해석하지 않으므로 여기서도 기본값을 쓴다(골든과 같은 결과를 내기 위해).
	pairSep := pd.LEEFPairSep
	if d := pd.LEEFPairDelimHeader; d >= 0 && len(p.toks) == len(pd.LEEFHeader) {
		if declared := p.at(p.toks[d]); len(declared) == 1 {
			pairSep = declared[0]
		}
	}

	p.resetVals(len(mod.Columns))
	for i := 0; i < len(p.toks) && i < len(pd.LEEFHeader); i++ {
		t := p.toks[i]
		if t.end <= t.start {
			continue
		}
		if col, ok := mod.ColumnIndex(pd.LEEFHeader[i]); ok {
			p.vals[col] = t
		}
	}

	pairs := 0
	start := cursor
	for {
		i := bytes.IndexByte(line[start:], pairSep)
		end := len(line)
		if i >= 0 {
			end = start + i
		}
		if end-start > pd.Limits.MaxFieldBytes {
			return nil, schemagen.RejectFieldTooLong, false
		}
		pairs++
		if pairs > pd.Limits.MaxFields {
			return nil, schemagen.RejectTooManyFields, false
		}
		if end > start {
			p.leefPair(line, span{int32(start), int32(end)}, mod, dirty)
		}
		if i < 0 {
			break
		}
		start = end + 1
	}
	if dirty {
		p.src = p.clean // cleanSpan이 늘렸을 수 있다
	}
	if p.sanitized > 0 {
		p.partial = true
	}
	return mod, 0, true
}

var leefMagic = []byte("LEEF:")

// leefPair는 key=value 하나를 읽는다. 첫 '='에서 한 번만 가른다 — 값에 '='가 더 있어도
// 쪼개지 않는다 (schema/README.md §5).
func (p *Parser) leefPair(line []byte, t span, mod *catalog.Module, dirty bool) {
	pair := line[t.start:t.end]
	if dirty {
		t = p.cleanSpan(line, t)
		pair = p.clean[t.start:t.end]
	}
	eq := bytes.IndexByte(pair, '=')
	if eq <= 0 {
		p.partial = true // key=value 모양이 아니다. raw에 남아 있으므로 표시만 한다
		return
	}
	col, ok := mod.ColumnByName(pair[:eq])
	if !ok {
		p.partial = true // 사전에 없는 키는 raw에만 남는다 (parse-rules.json)
		return
	}
	if eq+1 < len(pair) {
		p.vals[col] = span{t.start + int32(eq) + 1, t.end}
	}
}
