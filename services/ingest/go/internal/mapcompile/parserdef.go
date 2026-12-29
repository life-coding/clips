// 파서 정의(schema/parsers/*.json)를 읽어 생성 코드의 schemagen.Parser 모양으로 만든다. Java ParserDef.read와 같은
// 검사를 한다(작업 A10: 봉투 + 본문 두 층).

package mapcompile

import (
	"encoding/json"
	"strconv"
	"strings"

	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
)

// 파서 정의 상한. Java ParserDef와 같은 값이다.
const (
	cefHeaderColumns = 7  // CEF 헤더 칸 수(ArcSight CEF 문서)
	defaultMaxDepth  = 8  // JSON 중첩 상한의 기본값
	maxMaxDepth      = 32 // JSON 중첩 상한의 상한
	// maxParserFields는 사용자 파서의 max_fields 상한이다. 스캐너 작업 버퍼가 칸 수에 비례하므로 묶는다.
	// 콘텐츠 팩 파서는 512를 쓴다.
	maxParserFields = 4096
	// maxParserLineBytes는 사용자 파서의 max_line_bytes 상한이다. 수신기의 메시지 상한과 함께 줄 하나의 메모리를 묶는다.
	maxParserLineBytes = 1 << 20
)

type parserJSON struct {
	ID string `json:"id"`
	// FormatOf는 같은 형식의 주인 로그 유형 ID다(S33, ingest-config.yaml LogTypeBundle "고르기 키"). 사용자 묶음에만 있다.
	FormatOf *string `json:"format_of"`
	Select   *struct {
		DeviceTypes   json.RawMessage `json:"device_types"`
		FormatVersion string          `json:"format_version"`
		// Shape는 형식 묶음이다(S16, ingest-config.md §4.3.1). 없으면 묶음에 들지 않는다.
		Shape *struct {
			Group string `json:"group"`
			Order *int   `json:"order"`
			When  []struct {
				StartsWith *string `json:"starts_with"`
				Contains   *string `json:"contains"`
				Within     *int    `json:"within"`
			} `json:"when"`
		} `json:"shape"`
	} `json:"select"`
	Framing *struct {
		Kind     string `json:"kind"`
		Required bool   `json:"required"`
	} `json:"framing"`
	Body   map[string]json.RawMessage `json:"body"`
	Limits *struct {
		MaxLineBytes  int `json:"max_line_bytes"`
		MaxFields     int `json:"max_fields"`
		MaxFieldBytes int `json:"max_field_bytes"`
	} `json:"limits"`
	DefaultTimezone *string `json:"default_timezone"`
}

// parserReader는 파서 정의 하나를 읽는 동안의 상태다. 이유는 ps에 모은다.
type parserReader struct {
	where string
	body  map[string]json.RawMessage
	ps    *problems
	user  bool
}

func (r *parserReader) fail(format string, args ...any) { r.ps.add(r.where, format, args...) }

// text는 본문의 문자열 칸이다. 없으면 def. 문자열이 아니면 이유를 남긴다.
func (r *parserReader) text(key, def string) string {
	raw, ok := r.body[key]
	if !ok {
		return def
	}
	s, err := textOf(raw)
	if err != nil {
		r.fail("body.%s: %v", key, err)
		return def
	}
	return s
}

func (r *parserReader) required(key string) string {
	s := r.text(key, "")
	if s == "" {
		r.fail("body.%s가 없다", key)
	}
	return s
}

// singleByte는 구분자다. byte 단위로 가르므로 1바이트여야 한다.
func (r *parserReader) singleByte(key, s string) byte {
	if len(s) != 1 {
		r.fail("body.%s: 구분자는 1바이트여야 한다. byte 단위로 가르기 때문이다. 값=%s", key, quote(s))
		return 0
	}
	return s[0]
}

// readParser는 파서 정의 JSON 하나를 읽는다. user면 사용자 등록 상한(id 모양, max_fields 등)도 본다.
// owner는 format_of의 주인 정의다(Build가 풀어 넘긴다). format_of가 있는데 owner가 nil이면 이유를 남긴다.
// 실패하면 nil과 함께 이유를 ps에 남긴다.
func readParser(raw []byte, where string, limit int, user bool, owner *schemagen.Parser, ps *problems) *schemagen.Parser {
	var pj parserJSON
	if err := decodeDoc(raw, &pj, limit); err != nil {
		ps.add(where, "%v", err)
		return nil
	}
	if pj.FormatOf != nil {
		return readFormatOf(&pj, where, user, owner, ps)
	}
	if pj.ID == "" || pj.Select == nil || pj.Framing == nil || pj.Body == nil || pj.Limits == nil {
		ps.add(where, "id·select·framing·body·limits가 모두 있어야 한다")
		return nil
	}
	where = where + " / " + pj.ID
	before := len(ps.list)
	r := &parserReader{where: where, body: pj.Body, ps: ps, user: user}
	if user && !validID(pj.ID) {
		r.fail("파서 id는 1~%d바이트 [A-Za-z0-9_-]다: %s", MaxIDBytes, quote(pj.ID))
	}
	p := &schemagen.Parser{ID: pj.ID, ModuleColumn: -1, PairSepHeader: -1, DefaultTimezone: "UTC"}
	if pj.DefaultTimezone != nil {
		p.DefaultTimezone = *pj.DefaultTimezone
	}
	r.readSelect(p, &pj)
	r.readFraming(p, &pj)
	p.Limits = schemagen.Limits{MaxLineBytes: pj.Limits.MaxLineBytes, MaxFields: pj.Limits.MaxFields, MaxFieldBytes: pj.Limits.MaxFieldBytes}
	if p.Limits.MaxLineBytes <= 0 || p.Limits.MaxFields <= 0 || p.Limits.MaxFieldBytes <= 0 {
		r.fail("limits의 세 값은 모두 양수여야 한다")
	}
	if user && (p.Limits.MaxFields > maxParserFields || p.Limits.MaxLineBytes > maxParserLineBytes ||
		p.Limits.MaxFieldBytes > p.Limits.MaxLineBytes) {
		r.fail("limits 상한: max_fields ≤ %d, max_line_bytes ≤ %d, max_field_bytes ≤ max_line_bytes", maxParserFields, maxParserLineBytes)
	}
	r.readBody(p)
	if len(ps.list) > before || ps.truncated {
		return nil
	}
	return p
}

func (r *parserReader) readSelect(p *schemagen.Parser, pj *parserJSON) {
	types, err := textList(pj.Select.DeviceTypes)
	if err != nil {
		r.fail("select.device_types: %v", err)
	}
	p.DeviceTypes = types
	p.FormatVersion = pj.Select.FormatVersion
	if p.FormatVersion == "" {
		r.fail("select.format_version이 없다")
	} else if r.user && !validToken(p.FormatVersion) {
		r.fail("select.format_version은 1~%d바이트, 제어문자 없음이다", MaxIDBytes)
	}
	r.readShape(p, pj)
}

// readShape는 select.shape를 옮긴다. 정의 하나 안의 규칙(이름 모양·상한·비교 글자)은 catalog.BuildFrom이, 묶음끼리의
// 규칙(크기·장비 종류·order·기본)은 묶음을 이을 때 본다 — 콘텐츠 팩과 사용자 묶음이 한 규칙을 지난다(생성기 ParserDef와 같다).
func (r *parserReader) readShape(p *schemagen.Parser, pj *parserJSON) {
	sh := pj.Select.Shape
	if sh == nil {
		return
	}
	switch {
	case r.user && sh.Group == "" && sh.Order == nil:
		// 사용자 형식 주인의 줄 모양 조건(S33, ingest-config.yaml LogTypeBundle "고르기 키"): 순서는 장비 목록이 정하므로 group·order가
		// 없다. 조건 없는 주인이면 shape를 빼낸다.
		if len(sh.When) == 0 {
			r.fail("select.shape.when은 1개 이상이다(조건이 없으면 shape를 빼낸다)")
		}
	case sh.Group == "" || sh.Order == nil:
		r.fail("select.shape에는 group과 order가 있어야 한다")
		return
	default:
		p.ShapeGroup, p.ShapeOrder = sh.Group, *sh.Order
		if sh.When != nil && len(sh.When) == 0 {
			r.fail("select.shape.when은 1개 이상이다(기본 정의면 when을 빼낸다)")
		}
	}
	for i, w := range sh.When {
		switch {
		case w.StartsWith != nil && w.Contains == nil && w.Within == nil:
			p.ShapeWhen = append(p.ShapeWhen, schemagen.ShapeCheck{Bytes: *w.StartsWith})
		case w.Contains != nil && w.StartsWith == nil && w.Within != nil && *w.Within > 0:
			p.ShapeWhen = append(p.ShapeWhen, schemagen.ShapeCheck{Bytes: *w.Contains, Within: *w.Within})
		default:
			r.fail("select.shape.when[%d]: starts_with 하나 또는 contains + within(1 이상)이다", i)
		}
	}
}

func (r *parserReader) readFraming(p *schemagen.Parser, pj *parserJSON) {
	switch strings.ToLower(pj.Framing.Kind) {
	case "none":
		p.Framing = schemagen.FramingNone
	case "syslog_rfc5424":
		p.Framing = schemagen.FramingSyslogRFC5424
	case "syslog_rfc3164":
		p.Framing = schemagen.FramingSyslogRFC3164
	case "syslog":
		p.Framing = schemagen.FramingSyslog
	default:
		r.fail("framing.kind: 모르는 값 %s", quote(pj.Framing.Kind))
	}
	p.FramingRequired = pj.Framing.Required
}

func (r *parserReader) readBody(p *schemagen.Parser) {
	switch strings.ToLower(r.required("kind")) {
	case "delimited":
		p.Body = schemagen.BodyDelimited
	case "leef":
		p.Body = schemagen.BodyLEEF
	case "cef":
		p.Body = schemagen.BodyCEF
	case "kv":
		p.Body = schemagen.BodyKV
	case "json":
		p.Body = schemagen.BodyJSON
	default:
		r.fail("body.kind: 모르는 값")
		return
	}
	minFields, err := strconv.Atoi(r.required("min_fields"))
	if err != nil || minFields < 0 || minFields > p.Limits.MaxFields {
		r.fail("min_fields는 0 이상 max_fields 이하의 정수여야 한다")
	}
	p.MinFields = minFields
	switch strings.ToLower(r.text("duplicate_key", "last")) {
	case "last":
		p.DuplicateKey = schemagen.DuplicateLast
	case "first":
		p.DuplicateKey = schemagen.DuplicateFirst
	case "reject":
		p.DuplicateKey = schemagen.DuplicateReject
	default:
		r.fail("duplicate_key: 모르는 값")
	}
	switch p.Body {
	case schemagen.BodyDelimited:
		r.readDelimited(p)
	case schemagen.BodyLEEF:
		r.readHeader(p)
		p.PairSep = r.singleByte("pair_delimiter", r.required("pair_delimiter"))
		p.KVSep = r.singleByte("kv_separator", r.required("kv_separator"))
		r.distinct("pair_delimiter", p.PairSep, "kv_separator", p.KVSep)
	case schemagen.BodyCEF:
		r.readHeader(p)
		if len(p.Header) != cefHeaderColumns || p.HeaderSep != '|' || p.PairSepHeader >= 0 {
			r.fail("CEF 헤더는 '|'로 가른 %d칸이고 pair_delimiter_source가 없다", cefHeaderColumns)
		}
	case schemagen.BodyKV:
		r.readKV(p)
	case schemagen.BodyJSON:
		r.readJSON(p)
	}
	r.readModuleSource(p, r.required("module_id_source"))
}

func (r *parserReader) readDelimited(p *schemagen.Parser) {
	p.Delimiter = r.singleByte("delimiter", r.required("delimiter"))
	if q := r.text("quote", "none"); q != "none" {
		p.Quote = r.singleByte("quote", q)
		if p.Quote != '"' {
			r.fail("delimited의 quote는 none 또는 '\"'(RFC 4180)다")
		}
		r.distinct("delimiter", p.Delimiter, "quote", p.Quote)
	}
}

func (r *parserReader) readKV(p *schemagen.Parser) {
	p.PairSep = r.singleByte("pair_delimiter", r.text("pair_delimiter", " "))
	p.KVSep = r.singleByte("kv_separator", r.text("kv_separator", "="))
	r.distinct("pair_delimiter", p.PairSep, "kv_separator", p.KVSep)
	quotes := r.text("quote", "\"'")
	if quotes == "none" {
		quotes = ""
	}
	if len(quotes) > 2 {
		r.fail("kv의 quote는 '\"'·'''의 조합 또는 none이다")
	}
	for i := 0; i < len(quotes); i++ {
		if quotes[i] != '"' && quotes[i] != '\'' {
			r.fail("kv의 quote는 '\"'·'''의 조합 또는 none이다")
		}
	}
	p.QuoteChars = quotes
	switch r.text("escape", "backslash") {
	case "backslash":
		p.BackslashEscape = true
	case "none":
	default:
		r.fail("kv의 escape는 backslash 또는 none이다")
	}
}

func (r *parserReader) readJSON(p *schemagen.Parser) {
	switch strings.ToLower(r.text("arrays", "index")) {
	case "index":
		p.Arrays = schemagen.ArraysIndex
	case "skip":
		p.Arrays = schemagen.ArraysSkip
	default:
		r.fail("arrays: 모르는 값")
	}
	p.MaxDepth = defaultMaxDepth
	if s := r.text("max_depth", ""); s != "" {
		n, err := strconv.Atoi(s)
		if err != nil {
			r.fail("max_depth가 정수가 아니다")
		}
		p.MaxDepth = n
	}
	if p.MaxDepth < 1 || p.MaxDepth > maxMaxDepth {
		r.fail("max_depth는 1~%d다. 값=%d", maxMaxDepth, p.MaxDepth)
	}
}

func (r *parserReader) readHeader(p *schemagen.Parser) {
	cols, err := textList(r.body["header_columns"])
	if err != nil {
		r.fail("header_columns: %v", err)
	}
	seen := map[string]bool{}
	for _, c := range cols {
		if seen[c] || c == "" {
			r.fail("header_columns는 비어 있지 않고 이름이 겹치지 않아야 한다")
		}
		seen[c] = true
		if contains(schemagen.EnvelopeFields, c) {
			r.fail("header_columns의 %s는 봉투 칸 이름과 겹친다", quote(c))
		}
		if r.user && !validName(c) {
			r.fail("header_columns의 이름은 1~%d바이트, 제어문자 없음이다", MaxNameBytes)
		}
	}
	if len(cols) == 0 {
		r.fail("header_columns는 비어 있지 않아야 한다")
	}
	p.Header = cols
	p.HeaderSep = r.singleByte("header_delimiter", r.required("header_delimiter"))
	if src := r.text("pair_delimiter_source", ""); src != "" {
		name, ok := strings.CutPrefix(src, "header:")
		if !ok {
			r.fail("pair_delimiter_source는 'header:<칸 이름>' 꼴이어야 한다")
			return
		}
		idx := -1
		for i, c := range cols {
			if c == name {
				idx = i
			}
		}
		// LEEF 1.0에는 이 칸이 없다. 마지막 칸이어야 1.0 줄을 "그 칸만 빼고" 읽을 수 있다.
		if idx != len(cols)-1 {
			r.fail("pair_delimiter_source 헤더 칸 %s는 header_columns의 마지막 칸이어야 한다", quote(name))
		}
		p.PairSepHeader = idx
	}
}

func (r *parserReader) readModuleSource(p *schemagen.Parser, source string) {
	kind, value, ok := strings.Cut(source, ":")
	if !ok || kind == "" || value == "" {
		r.fail("module_id_source는 'column:N'·'header:<이름>'·'key:<이름>'·'const:<logId>' 꼴이다")
		return
	}
	switch kind {
	case "column":
		if p.Body != schemagen.BodyDelimited {
			r.fail("module_id_source column:은 delimited만 쓴다")
		}
		n, err := strconv.Atoi(value)
		if err != nil || n < 0 || n >= p.MinFields {
			r.fail("module_id_source 칸 번호는 min_fields(%d) 안의 정수여야 한다. 그 칸을 읽어야 로그 종류를 안다", p.MinFields)
		}
		p.ModuleSource, p.ModuleColumn = schemagen.ModuleSourceColumn, n
	case "header":
		if !contains(p.Header, value) && !contains(schemagen.EnvelopeFields, value) {
			r.fail("module_id_source 헤더 칸 %s가 header_columns에도 봉투 칸에도 없다", quote(value))
		}
		p.ModuleSource, p.ModuleName = schemagen.ModuleSourceHeader, value
	case "key":
		if p.Body == schemagen.BodyDelimited {
			r.fail("delimited에는 키가 없다. column:N을 쓴다")
		}
		if r.user && !validName(value) {
			r.fail("module_id_source 키는 1~%d바이트, 제어문자 없음이다", MaxNameBytes)
		}
		p.ModuleSource, p.ModuleName = schemagen.ModuleSourceKey, value
	case "const":
		p.ModuleSource, p.ModuleName = schemagen.ModuleSourceConst, value
	default:
		r.fail("module_id_source의 종류 %s를 모른다", quote(kind))
	}
}

func (r *parserReader) distinct(aName string, a byte, bName string, b byte) {
	if a == b {
		r.fail("%s와 %s가 같은 바이트다", aName, bName)
	}
}

// readFormatOf는 format_of 정의를 읽는다(S33, ingest-config.md §4.12 "같은 형식의 유형", IC-D33). 형식(framing·body·limits·
// module_id_source)은 주인 것을 그대로 옮긴다 — 두 곳에 적으면 콘텐츠가 올라갈 때 어긋나므로 이 정의에 다시 적으면 거절한다.
//
// 예외 하나: body에 module_id_source "const:<logId>"만 적으면 이 정의가 그 형식 칸의 **받는 쪽**이다(종류 칸 값이 없는 유형,
// 계약 "module_id_source: const:<logId>면 받는 쪽"). 그 밖의 body 칸은 거절한다.
func readFormatOf(pj *parserJSON, where string, user bool, owner *schemagen.Parser, ps *problems) *schemagen.Parser {
	if pj.ID == "" {
		ps.add(where, "id가 있어야 한다")
		return nil
	}
	where = where + " / " + pj.ID
	before := len(ps.list)
	r := &parserReader{where: where, body: pj.Body, ps: ps, user: user}
	if !user {
		r.fail("format_of는 사용자 묶음에만 쓴다(콘텐츠 정의는 자기 형식을 가진다)")
		return nil
	}
	if !validID(pj.ID) {
		r.fail("파서 id는 1~%d바이트 [A-Za-z0-9_-]다: %s", MaxIDBytes, quote(pj.ID))
	}
	if pj.Framing != nil || pj.Limits != nil {
		r.fail("format_of 정의는 framing·limits를 적지 않는다 — 주인 %s의 형식을 쓴다", quote(*pj.FormatOf))
	}
	if pj.Select != nil && pj.Select.Shape != nil {
		r.fail("format_of 정의는 select.shape를 적지 않는다 — 줄 모양은 주인의 조건이다")
	}
	for k := range pj.Body {
		if k != "module_id_source" && !isComment(k) {
			r.fail("format_of 정의는 body.%s를 적지 않는다 — 주인 %s의 형식을 쓴다(받는 쪽이면 module_id_source const:만)", k, quote(*pj.FormatOf))
		}
	}
	if owner == nil {
		r.fail("format_of 주인 %s가 이 판에 없다(사용자 유형이면 스냅샷의 log_types, 기본 제공이면 콘텐츠 팩 파서 id)", quote(*pj.FormatOf))
		return nil
	}
	p := *owner
	p.ID = pj.ID
	p.DeviceTypes = nil
	p.ShapeGroup, p.ShapeOrder, p.ShapeWhen = "", 0, nil
	if pj.Select != nil {
		types, err := textList(pj.Select.DeviceTypes)
		if err != nil {
			r.fail("select.device_types: %v", err)
		}
		p.DeviceTypes = types
		if pj.Select.FormatVersion != "" {
			if !validToken(pj.Select.FormatVersion) {
				r.fail("select.format_version은 1~%d바이트, 제어문자 없음이다", MaxIDBytes)
			}
			p.FormatVersion = pj.Select.FormatVersion
		}
	}
	if pj.DefaultTimezone != nil {
		p.DefaultTimezone = *pj.DefaultTimezone
	}
	if _, ok := pj.Body["module_id_source"]; ok {
		src := r.text("module_id_source", "")
		kind, value, _ := strings.Cut(src, ":")
		if kind != "const" || value == "" {
			r.fail("format_of 정의의 module_id_source는 받는 쪽 'const:<logId>'만 쓴다 — 종류 칸은 주인의 것이다")
		}
		p.ModuleSource, p.ModuleName, p.ModuleColumn = schemagen.ModuleSourceConst, value, -1
	} else if owner.ModuleSource == schemagen.ModuleSourceConst {
		// 주인이 받는 쪽(종류 칸 없음)이면 그 형식에 종류를 더 나눌 수 없다(§4.12 R4).
		r.fail("format_of 주인 %s에 종류 칸이 없다(module_id_source const) — 주인의 새 판에서 종류 칸을 정한다", quote(*pj.FormatOf))
	}
	if len(ps.list) > before || ps.truncated {
		return nil
	}
	return &p
}
