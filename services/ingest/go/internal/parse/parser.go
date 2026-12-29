// Package parse는 줄 하나를 파서 정의대로 가르고 공통 모델로 정규화해서 JournalRecord
// 바이트로 쓴다.
//
// 줄을 가르는 일(봉투·본문 형식)은 scan 패키지가 하고, 여기서는 가른 칸으로 모듈을 고르고 모듈 칸에
// 넣은 뒤 정규화한다(작업 A10).
//
// 데이터 경로 규칙 (AGENTS.md §5.6):
//   - 정규식을 쓰지 않는다 (schema/README.md §5).
//   - 이벤트마다 할당하지 않는다. 칸은 줄(또는 스캐너 작업 버퍼)을 가리키는 (시작, 끝) 쌍이고, 모든 작업
//     버퍼는 Parser가 들고 재사용한다. BenchmarkParse가 이것을 -benchmem으로 보인다.
//   - 장비·모듈 이름으로 분기하지 않는다. 차이는 전부 catalog의 표 값이다 (ADR-0009).
//
// 의미의 기준은 schema/generator의 기준 구현(ReferenceParser, ReferenceMapper)과 골든
// 기대값(schema/golden)이다. 입력은 적대적이다 — 어떤 바이트가 와도 panic하지 않고 그 건만
// 거절 이유를 센다 (docs/coding-rules.md §3.1).
package parse

import (
	"bytes"
	"time"

	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
	"github.com/life-coding/clips/services/ingest/go/internal/parse/scan"
)

// Source는 줄 하나를 받은 맥락이다. 장비·테넌트는 로그 내용이 아니라 리스너 설정과
// 송신 주소로 정한다 (spec/openapi/ingest.yaml "장비 식별과 테넌트").
type Source struct {
	// Selector는 장비의 고르기 표다(유효 로그 유형 목록, ingest-config.md §4.12). nil이면 로그 유형이 없다 — 줄은 unknown_module로
	// 거절되어 원문만 남는다. 장비 식별 표가 만들어 둔 표를 가리킬 뿐 줄마다 만들지 않는다.
	Selector   *catalog.Selector
	RecvTimeUS int64
	TenantID   uint32
	SiteID     uint32
	DeviceID   uint64
	DeviceType uint32
	// Flags는 ingest가 파싱 전에 정한 비트다(예: FlagDeviceUnknown).
	Flags uint32
	// TZ는 장비 시간대다(docs/spec/ingest-config.md §4.3·IC-R8). 시간대가 없는 시각 형식을 이 시간대로 읽는다.
	// nil이면 UTC(파서 정의의 default_timezone). 장비 식별 표가 만들어 둔 값을 가리킬 뿐 줄마다 만들지 않는다.
	TZ *time.Location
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
	// Format은 줄 모양으로 고른 형식 칸이다(§4.12 R1). 형식 칸을 고르기 전에 끝났으면 nil(로그 유형 없음, 처음 보는 형식, 빈 줄).
	// unknown_module 후보 키의 로그 유형은 Format.OwnerLogTypeID다(R2).
	Format *catalog.Format
	// Selected는 모듈을 고른 뒤 실패했을 때 그 모듈이다(모듈별 실패 지표, ops-metrics.yaml ModuleCounter). 성공이면
	// Module과 같고, 모듈을 고르기 전에 실패했으면 nil이다.
	Selected *catalog.Module
	// Flags는 쓴 레코드들의 플래그 합이다(펼친 줄이면 레코드마다 다를 수 있다 — PARTIAL은 실패한 값 칸의 레코드에만).
	Flags uint32
	// EventTimeUS는 레코드의 event_time_us다(한 줄의 레코드는 모두 같다). Writer.AppendRaw에 함께 넘긴다.
	EventTimeUS int64
	// Records는 dst에 붙인 레코드 수다. 빈 줄이면 0, 펼치기가 없으면 1, 펼친 줄이면 N(≤ schemagen.ExpandMaxRows)이다.
	// 레코드마다의 끝 위치는 Parser.RecordEnds가 준다.
	Records int
	// Sanitized는 값에서 지운 제어문자 수다.
	Sanitized int
	// EventTimeOutOfRange면 장비가 보낸 발생 시각이 수신 시각에서 너무 벗어나 수신 시각으로 바꿨다(SetEventTimeBounds,
	// spec/journal/README.md §2.2). FLAG_PARSE_PARTIAL과 raw.<시각 칸>도 섰다.
	EventTimeOutOfRange bool
}

// span은 칸 하나의 위치다(scan.Span). Start < 0이면 값이 없다.
type span = scan.Span

var absent = scan.Absent

// Parser는 줄 하나를 레코드 하나로 바꾼다.
//
// **여러 고루틴에서 동시에 쓰면 안 된다.** 작업 버퍼를 재사용하기 때문이다. 파싱 일꾼마다
// 하나씩 둔다. Catalog는 읽기 전용이라 함께 써도 된다.
type Parser struct {
	cat         *catalog.Catalog
	maxRawBytes int

	sc     *scan.Scanner
	vals   []span // 모듈 칸 번호 → 값
	seen   []bool // 모듈 칸 번호 → 이름 칸이 이미 채웠는가(duplicate_key)
	outs   []outField
	rawSet []bool // 칸 번호 → raw.<칸>을 이미 담았는가
	fields []byte // 인코딩한 Field들
	upper  []byte // 대소문자 무시 사전 조회용

	// 펼치기(expand.go) 작업 버퍼.
	base    []byte    // 바탕 필드를 필드마다 인코딩한 바이트
	segs    []baseSeg // base 안의 필드 위치
	rowOuts []outField
	ends    []int // 마지막 AppendRecord가 붙인 레코드마다의 끝 위치(dst 기준)

	partial   bool
	sanitized int
	// unknownTok은 마지막 줄이 unknown_module이었을 때 모듈을 고르려고 읽은 값의 위치다. 없으면 absent.
	unknownTok span
	// eventTimeKnown은 매핑이 event_time을 채웠는가다. 0도 올바른 시각이라 값으로 가를 수 없다.
	eventTimeKnown bool
	// maxPastUS·maxFutureUS는 발생 시각이 수신 시각에서 벗어날 수 있는 폭(µs)이다. 0이면 그쪽은 보지 않는다.
	// timeOutOfRange는 지금 줄의 발생 시각이 그 폭을 넘어 버렸는가다.
	maxPastUS, maxFutureUS int64
	timeOutOfRange         bool
	// tz는 지금 줄의 장비 시간대다(Source.TZ).
	tz *time.Location
	// selected는 지금 줄에서 고른 모듈이다(실패해도 남긴다).
	selected *catalog.Module
	// format은 지금 줄에서 고른 형식 칸이다(실패해도 남긴다).
	format *catalog.Format
}

// New는 Parser를 만든다. maxRawBytes는 JournalRecord.raw 상한이다 — 넘는 줄은 잘라서
// 담고 FLAG_RAW_TRUNCATED를 세운다 (spec/journal/segment-format.md §7).
func New(cat *catalog.Catalog, maxRawBytes int) *Parser {
	return &Parser{
		cat:         cat,
		maxRawBytes: maxRawBytes,
		sc:          scan.New(),
		vals:        make([]span, 0, 256),
		seen:        make([]bool, 0, 256),
		outs:        make([]outField, 0, 256),
		rawSet:      make([]bool, 0, 256),
		fields:      make([]byte, 0, 16<<10),
		upper:       make([]byte, 0, 64),
		base:        make([]byte, 0, 4<<10),
		segs:        make([]baseSeg, 0, 64),
		rowOuts:     make([]outField, 0, 2*(schemagen.ExpandMaxDims+schemagen.ExpandMaxValues)),
		ends:        make([]int, 0, schemagen.ExpandMaxRows),
	}
}

// SetEventTimeBounds는 믿을 수 있는 발생 시각의 폭을 정한다: 수신 시각보다 maxPast 넘게 이전이거나 maxFuture 넘게 이후인
// 발생 시각은 장비 시계가 틀린 것으로 보고 수신 시각으로 바꾼다(spec/journal/README.md §2.2). 0이면 그쪽은 보지 않는다 —
// New의 기본값은 둘 다 0이다(골든 시험의 옛 시각 표본을 그대로 읽게).
//
// 왜 바꾸나: 저장소는 발생 시각으로 날짜 파티션과 보관 기간(TTL)을 정한다. 1970년·먼 미래로 찍힌 로그는 받자마자 지워지거나
// 엉뚱한 파티션을 늘리고 검색 기간에 걸리지 않는다.
func (p *Parser) SetEventTimeBounds(maxPast, maxFuture time.Duration) {
	p.maxPastUS, p.maxFutureUS = maxPast.Microseconds(), maxFuture.Microseconds()
}

// eventTimeOutOfRange는 발생 시각 us가 수신 시각 recv에서 SetEventTimeBounds의 폭을 넘는가다. 뺄셈을 하지 않고 경계와
// 견준다(적대적 입력의 극단 값으로 넘치지 않게 — 경계 계산은 수신 시각과 설정 값이라 넘치지 않는다).
func (p *Parser) eventTimeOutOfRange(us, recv int64) bool {
	return (p.maxPastUS > 0 && us < recv-p.maxPastUS) || (p.maxFutureUS > 0 && us > recv+p.maxFutureUS)
}

// RecordEnds는 마지막 AppendRecord가 dst에 붙인 레코드마다의 끝 위치다(돌려준 dst 기준, Outcome.Records개). 첫 레코드는
// AppendRecord를 부를 때의 len(dst)에서 시작하고, 다음 레코드는 앞 레코드 끝에서 시작한다. 다음 AppendRecord 전까지만 유효하다.
func (p *Parser) RecordEnds() []int { return p.ends }

// SetCatalog는 이후 줄을 처리할 표를 바꾼다. 실행 중 매핑 교체(작업 D3)에서 파싱 일꾼이 **배치 경계에서만** 부른다.
// 작업 버퍼는 표와 무관하므로 그대로 쓴다. src.Selector는 같은 표로 만든 것이어야 한다(pipeline은 장비 표와 로그 유형 표를 한 판으로 바꾼다).
func (p *Parser) SetCatalog(cat *catalog.Catalog) { p.cat = cat }

// UnknownModuleToken은 마지막 AppendRecord가 unknown_module로 거절됐을 때 모듈을 고르려고 읽은 값이다(모듈 칸, 헤더 칸,
// 본문 키의 값). 미등록 후보를 세는 데 쓴다(ADR-0011 미결정 8). 칸이 없었거나 다른 결과였으면 nil이다.
// 돌려준 바이트는 다음 AppendRecord 전까지만 유효하다.
func (p *Parser) UnknownModuleToken() []byte {
	if p.unknownTok.Start < 0 {
		return nil
	}
	return p.at(p.unknownTok)
}

// AppendRecord는 line을 파싱해서 JournalRecord를 dst 뒤에 붙인다. 보통 하나이고, 모듈에 펼치기 표가 있으면 N개다
// (spec/journal/expand.md §3 — 레코드들은 dst에 expand_index 순서로 이어 붙는다. 호출자는 이것을 끊지 않고 같은 순서로
// append해서 offset을 연속으로 만든다, §4.1). 개수는 Outcome.Records, 경계는 RecordEnds다.
//
// line은 프레이밍(줄바꿈, octet-count)을 벗긴 메시지 하나다. 호출 중에만 읽고 보관하지
// 않는다. 빈 줄이면 아무것도 붙이지 않고 Outcome.Skipped를 돌려준다. 그 밖의 거절은
// raw만 담은 레코드를 쓴다(펼치지 않는다).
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
	p.timeOutOfRange = false
	p.unknownTok = absent
	p.tz = src.TZ
	p.selected = nil
	p.format = nil
	p.ends = p.ends[:0]

	mod, reason, ok := p.parseLine(line, src.Selector)
	out := Outcome{Sanitized: p.sanitized, Selected: p.selected, Format: p.format}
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
	var rawFlags uint32
	if len(raw) > p.maxRawBytes {
		raw = raw[:p.maxRawBytes]
		rawFlags = FlagRawTruncated
	}
	out.EventTimeUS, out.EventTimeOutOfRange = h.eventTimeUS, p.timeOutOfRange
	if out.Module != nil && out.Module.Expand != nil {
		dst, out.Records, out.Flags = p.appendExpanded(dst, &h, raw, rawFlags, out.Module.Expand)
		return dst, out
	}
	h.flags |= rawFlags
	out.Flags = h.flags
	out.Records = 1
	dst = appendRecord(dst, &h, raw, p.fields)
	p.ends = append(p.ends, len(dst))
	return dst, out
}

// parseLine은 형식 칸을 고르고(§4.12 R1) 줄을 한 번 가른 뒤(scan) 종류 표로 모듈을 고르고(R2) 모듈 칸에 값을 넣는다.
// 검사 순서는 기준 구현 ReferenceParser.parse와 같다: 줄 상한 → 빈 줄 → 봉투 → 본문 → 칸 수 → 모듈.
//
// sel이 nil이면 unknown_module이다 — 로그 유형이 없는 장비다. 줄은 raw만 담아 남긴다(파싱 실패는 버리지 않는다).
// 어느 형식 칸에도 맞지 않으면 shape_unmatched(처음 보는 형식)다.
func (p *Parser) parseLine(line []byte, sel *catalog.Selector) (*catalog.Module, schemagen.RejectReason, bool) {
	if sel == nil {
		if len(line) == 0 {
			return nil, schemagen.RejectEmptyLine, false
		}
		return nil, schemagen.RejectUnknownModule, false
	}
	// 형식 칸이 하나뿐이면 비교 없이 그 칸이다. 여럿이면 줄 머리 바이트 비교만 한다(할당 없음, 상한 8 × 4 × 1024바이트).
	f := sel.Select(line)
	if f == nil {
		if len(line) == 0 {
			return nil, schemagen.RejectEmptyLine, false
		}
		return nil, schemagen.RejectShapeUnmatched, false
	}
	p.format = f
	pd := f.Owner
	sc := p.sc
	if reason, ok := sc.Scan(line, &pd.Spec); !ok {
		return nil, reason, false
	}
	p.sanitized = sc.Sanitized
	mod, reason, ok := p.selectModule(f)
	if !ok {
		return nil, reason, false
	}
	p.selected = mod
	p.resetVals(len(mod.Columns))
	if pd.Body == schemagen.BodyDelimited {
		p.assignPositional(mod)
	}
	if reason, ok := p.assignNamed(mod, pd); !ok {
		return nil, reason, false
	}
	if sc.Malformed || p.sanitized > 0 {
		p.partial = true
	}
	return mod, 0, true
}

// selectModule은 형식 주인의 module_id_source 자리(종류 칸)에서 값을 읽어 형식 칸의 종류 표로 모듈을 고른다. 표에 없으면
// 받는 쪽, 그것도 없으면 unknown_module이다(§4.12 R2).
func (p *Parser) selectModule(f *catalog.Format) (*catalog.Module, schemagen.RejectReason, bool) {
	sc := p.sc
	pd := f.Owner
	var mod *catalog.Module
	switch pd.ModuleSource {
	case schemagen.ModuleSourceColumn:
		if pd.ModuleColumn < 0 || pd.ModuleColumn >= len(sc.Pos) {
			return nil, schemagen.RejectTooFewFields, false
		}
		p.unknownTok = sc.Pos[pd.ModuleColumn]
		mod = f.ModuleByToken(sc.Bytes(sc.Pos[pd.ModuleColumn]))
	case schemagen.ModuleSourceHeader:
		found := false
		for i := range sc.Named {
			if n := &sc.Named[i]; int(n.Static) == pd.ModuleStatic {
				p.unknownTok = n.Val
				mod, found = f.ModuleByToken(sc.Bytes(n.Val)), true
				break
			}
		}
		if !found {
			return nil, schemagen.RejectTooFewFields, false
		}
	case schemagen.ModuleSourceKey:
		// 모듈 키가 둘이면 앞의 것이다 — 모듈을 고른 뒤에야 duplicate_key 정책을 적용할 칸 표가 생긴다.
		found := false
		for i := range sc.Named {
			if n := &sc.Named[i]; n.Static < 0 && bytes.Equal(sc.Key(n), pd.ModuleKey) {
				p.unknownTok = n.Val
				mod, found = f.ModuleByToken(sc.Bytes(n.Val)), true
				break
			}
		}
		if !found {
			// 종류 키가 없는 줄도 받는 쪽이 있으면 받는다(받는 쪽 = "그 칸에서 표에 없는 줄을 모두", §4.12).
			mod = f.Receiver
		}
	case schemagen.ModuleSourceConst:
		mod = f.Receiver
	}
	if mod == nil {
		return nil, schemagen.RejectUnknownModule, false
	}
	p.unknownTok = absent
	return mod, 0, true
}

// at은 칸 위치의 바이트다.
func (p *Parser) at(s span) []byte { return p.sc.Bytes(s) }

func (p *Parser) resetVals(n int) {
	p.vals = p.vals[:0]
	p.seen = p.seen[:0]
	for i := 0; i < n; i++ {
		p.vals = append(p.vals, absent)
		p.seen = append(p.seen, false)
	}
}

// assignPositional은 delimited 칸을 칸 번호대로 넣는다.
//
// field_count_rules: 칸이 모자라면 있는 만큼 매핑하고, 넘치면 초과분은 raw에만 남는다.
// 끝 구분자 때문에 생긴 빈 칸은 값이 없으니 세지 않는다 (parsers/parse-rules.json).
func (p *Parser) assignPositional(mod *catalog.Module) {
	toks := p.sc.Pos
	declared := len(mod.Columns)
	extraWithValue := false
	for i := declared; i < len(toks); i++ {
		if !toks[i].Empty() {
			extraWithValue = true
			break
		}
	}
	p.partial = len(toks) < declared || extraWithValue
	usable := min(len(toks), declared)
	for i := 0; i < usable; i++ {
		if t := toks[i]; !t.Empty() {
			p.vals[i] = t
		}
	}
}

// assignNamed는 이름 칸(봉투·헤더·본문 키)을 모듈 칸에 넣는다. 정적 이름은 기동 때 푼 표로, 동적 이름은 칸 이름
// 표로 찾는다. 칸이 없는 본문 키는 raw에만 남고 FLAG_PARSE_PARTIAL이다(parse-rules.json). 칸이 없는 봉투·헤더
// 칸은 그 모듈이 쓰지 않는 값이라 표시하지 않는다. 빈 값은 값 없음이다(empty_value: absent).
//
// 같은 칸에 두 번째 값이 오면 duplicate_key 정책을 따른다. 모듈 칸에 대응하는 이름만 보므로 줄 길이에 비례하는
// 검사가 없다(docs/plan/tasks/A10.md §3).
func (p *Parser) assignNamed(mod *catalog.Module, pd *catalog.Parser) (schemagen.RejectReason, bool) {
	sc := p.sc
	for i := range sc.Named {
		n := &sc.Named[i]
		col := -1
		if n.Static >= 0 {
			col = mod.StaticCols[n.Static]
		} else if c, ok := mod.ColumnByName(sc.Key(n)); ok {
			col = c
		} else {
			p.partial = true
		}
		if col < 0 {
			continue
		}
		if p.seen[col] {
			switch pd.DuplicateKey {
			case schemagen.DuplicateFirst:
				continue
			case schemagen.DuplicateReject:
				return schemagen.RejectDuplicateKey, false
			}
		}
		p.seen[col] = true
		if n.Val.Empty() {
			p.vals[col] = absent
		} else {
			p.vals[col] = n.Val
		}
	}
	return 0, true
}
