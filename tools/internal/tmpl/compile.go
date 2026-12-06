package tmpl

import (
	"fmt"
	"hash/fnv"
	"math/rand/v2"
	"strconv"
	"strings"
	"time"
)

// Options는 컴파일 설정이다.
type Options struct {
	// Seed는 모든 난수의 출발점이다. 같은 Seed·같은 워커 번호면 같은 바이트가 나온다
	// (timestamp가 지금 시각을 쓰면 시각만 다르다).
	Seed uint64
	// ProbeTrailer는 줄 끝에 유실·지연 측정용 꼬리표를 붙인다(B1 --probe-trailer).
	ProbeTrailer bool
	// HeaderOverride가 비어 있지 않으면 모든 템플릿의 syslog 헤더 종류를 바꾼다.
	HeaderOverride string
	// Dicts는 dictionary 생성기가 쓰는 사전이다. nil이면 dictionary 생성기는 컴파일 오류다.
	Dicts *Dictionaries
}

// MixEntry는 템플릿 하나와 상대 비율이다.
type MixEntry struct {
	Template *Template
	Weight   float64
	// Overrides는 이 실행에서만 바꿀 필드 생성기(필드 이름 → 생성기)다(spec MixEntry.overrides).
	Overrides map[string]Generator
}

// ProbeMarker는 시험용 꼬리표의 시작이다. gen.ProbeMarker와 같아야 logsink가 읽는다
// (gen의 테스트가 두 값을 대조한다).
const ProbeMarker = " #clipsgen "

// Issue는 컴파일 문제 하나다. Path는 `fields[3].generator.cidr`처럼 어느 칸인지 가리킨다.
type Issue struct {
	Path    string `json:"field"`
	Message string `json:"reason"`
}

// CompileError는 템플릿을 생성 계획으로 바꾸지 못한 이유 목록이다.
type CompileError struct {
	Template string
	Issues   []Issue
}

func (e *CompileError) Error() string {
	var b strings.Builder
	fmt.Fprintf(&b, "템플릿 %s를 컴파일하지 못했다", e.Template)
	for i, is := range e.Issues {
		if i == 5 {
			fmt.Fprintf(&b, " 외 %d건", len(e.Issues)-5)
			break
		}
		fmt.Fprintf(&b, "; %s: %s", is.Path, is.Message)
	}
	return b.String()
}

// appendFn은 값 하나를 dst 뒤에 붙인다. 할당하지 않는다. c는 호출 중에만 유효하다.
type appendFn func(dst []byte, c *evctx) []byte

// evctx는 워커 하나의 생성 상태다. 워커(Program 복제)마다 하나이고 재사용한다.
type evctx struct {
	rng    *rand.Rand
	time   time.Time
	seq    uint64
	worker int64

	gidx    []int   // 무리별 이번 이벤트의 색인
	fstart  []int   // 필드 값이 dst(또는 scratch) 안에서 시작하는 위치
	fend    []int   // 끝 위치
	early   []bool  // 필드 값이 scratch에 있는가(헤더가 먼저 쓰는 필드)
	scratch []byte  // 헤더용으로 먼저 만든 필드 값
	state   []int64 // 순번 생성기의 워커별 상태
	stInit  []bool  // state를 채웠는가
}

type cfield struct {
	name        string
	key         []byte // kv·leef: "name=" / json: "\"name\":" / csv: 없음
	quoteWrap   bool   // json 문자열: 값을 "로 감싼다
	gen         appendFn
	alwaysEmpty bool
}

type cgroup struct {
	pick picker
	card int
}

type ctemplate struct {
	id        string
	moduleID  *int64
	kind      string
	delim     byte
	omitEmpty bool
	fields    []cfield
	groups    []cgroup
	early     []int // scratch에 먼저 만들 필드 색인(헤더가 쓰는 것)

	header    string
	pri       []byte // "<134>1 " 또는 "<134>"
	hostField int    // -1이면 hostName
	hostName  []byte
	appName   []byte
	msgID     []byte
	tz        *time.Location

	leefPrefix []byte // "LEEF:2.0|v|p|ver|"
	leefEID    int    // -1이면 leefEIDFixed
	leefEIDFix []byte
	leefSuffix []byte // "|x09|"
}

// Program은 컴파일된 템플릿 묶음이다. Append로 줄을 만든다.
//
// **스레드 안전하지 않다.** 워커마다 Clone으로 복제해 쓴다. 복제는 생성 계획·값 풀을 함께
// 읽고(불변) 난수원·상태만 따로 가진다.
type Program struct {
	tmpls  []*ctemplate
	cum    []float64
	opt    Options
	nState int
	maxF   int
	maxG   int
	rng    *rand.Rand
	ctx    evctx
	last   int
}

// Compile은 템플릿 묶음을 생성 계획으로 바꾼다. 값 풀을 만들기 때문에 비용이 크다 — 워커마다
// 부르지 말고 Clone을 쓴다. 문제는 *CompileError로 돌려준다.
func Compile(mix []MixEntry, opt Options) (*Program, error) {
	if len(mix) == 0 {
		return nil, fmt.Errorf("생성할 템플릿이 없다")
	}
	total := 0.0
	for _, m := range mix {
		if m.Template == nil {
			return nil, fmt.Errorf("템플릿이 비어 있다")
		}
		if m.Weight <= 0 {
			return nil, fmt.Errorf("템플릿 %s의 비율이 0 이하다: %v", m.Template.ID, m.Weight)
		}
		total += m.Weight
	}
	p := &Program{opt: opt, cum: make([]float64, len(mix))}
	acc := 0.0
	for i, m := range mix {
		t := m.Template
		if len(m.Overrides) > 0 {
			t = withOverrides(t, m.Overrides)
		}
		b := &builder{p: p, t: t, opt: opt}
		ct, err := b.build()
		if err != nil {
			return nil, err
		}
		p.tmpls = append(p.tmpls, ct)
		if len(ct.fields) > p.maxF {
			p.maxF = len(ct.fields)
		}
		if len(ct.groups) > p.maxG {
			p.maxG = len(ct.groups)
		}
		acc += m.Weight
		p.cum[i] = acc / total
	}
	p.cum[len(p.cum)-1] = 1.0
	p.useStream(0)
	return p, nil
}

// Check는 템플릿 하나를 컴파일해 보고 문제를 돌려준다(저장 전 검사, 화면의 422).
func Check(t *Template, opt Options) error {
	_, err := Compile([]MixEntry{{Template: t, Weight: 1}}, opt)
	return err
}

func withOverrides(t *Template, ov map[string]Generator) *Template {
	c := *t
	c.Fields = make([]Field, len(t.Fields))
	copy(c.Fields, t.Fields)
	for i := range c.Fields {
		if g, ok := ov[c.Fields[i].Name]; ok {
			c.Fields[i].Generator = g
		}
	}
	return &c
}

// useStream은 난수원과 작업 상태를 새로 둔다. PCG의 (seed, stream)으로 워커마다 겹치지 않는
// 수열을 쓴다 (gen과 같은 방식).
func (p *Program) useStream(stream uint64) {
	p.rng = rand.New(rand.NewPCG(p.opt.Seed, stream)) //nolint:gosec // 부하 생성용 분포. 암호학적 난수가 필요하지 않다 (docs/coding-rules.md §3.6)
	p.ctx = evctx{
		rng:     p.rng,
		worker:  int64(stream),
		gidx:    make([]int, p.maxG),
		fstart:  make([]int, p.maxF),
		fend:    make([]int, p.maxF),
		early:   make([]bool, p.maxF),
		scratch: make([]byte, 0, 256),
		state:   make([]int64, p.nState),
		stInit:  make([]bool, p.nState),
	}
}

// Clone은 생성 계획을 함께 쓰고 난수원·상태만 분리한 복제를 돌려준다. 워커 i는 Clone(i)를 쓴다.
func (p *Program) Clone(stream uint64) *Program {
	c := &Program{tmpls: p.tmpls, cum: p.cum, opt: p.opt, nState: p.nState, maxF: p.maxF, maxG: p.maxG}
	c.useStream(stream)
	return c
}

// Len은 템플릿 수다.
func (p *Program) Len() int { return len(p.tmpls) }

// Last는 마지막 Append가 고른 템플릿의 색인이다(템플릿별 보낸 수를 세려고).
func (p *Program) Last() int { return p.last }

// TemplateID는 색인 i의 템플릿 ID다.
func (p *Program) TemplateID(i int) string { return p.tmpls[i].id }

// ModuleID는 색인 i의 템플릿이 흉내 내는 모듈 코드다(없으면 nil).
func (p *Program) ModuleID(i int) *int64 { return p.tmpls[i].moduleID }

// Append는 이벤트 한 건을 dst 뒤에 붙인다. 개행은 붙이지 않는다(프레이밍은 전송 계층 몫).
// seq·t는 호출자가 정한다(과거 구간 채우기에서는 t가 과거다). **할당하지 않는다** — dst의
// 용량이 모자랄 때만 append가 늘린다.
func (p *Program) Append(dst []byte, seq uint64, t time.Time) []byte {
	idx := 0
	if len(p.cum) > 1 {
		idx = pickCum(p.cum, p.rng.Float64())
	}
	p.last = idx
	ct := p.tmpls[idx]
	c := &p.ctx
	c.time, c.seq = t, seq
	for g := range ct.groups {
		c.gidx[g] = ct.groups[g].pick.pick(c.rng)
	}
	for i := range ct.fields {
		c.early[i] = false
	}
	if len(ct.early) > 0 {
		c.scratch = c.scratch[:0]
		for _, i := range ct.early {
			c.fstart[i] = len(c.scratch)
			c.scratch = ct.fields[i].gen(c.scratch, c)
			c.fend[i] = len(c.scratch)
			c.early[i] = true
		}
	}
	dst = ct.appendHeader(dst, c)
	switch ct.kind {
	case FormatCSV:
		dst = ct.appendCSV(dst, c)
	case FormatJSON:
		dst = ct.appendJSON(dst, c)
	default: // leef, kv
		dst = ct.appendPairs(dst, c)
	}
	if p.opt.ProbeTrailer {
		dst = append(dst, ProbeMarker...)
		dst = append(dst, "seq="...)
		dst = strconv.AppendUint(dst, seq, 10)
		dst = append(dst, " ts="...)
		dst = strconv.AppendInt(dst, t.UnixMicro(), 10)
	}
	return dst
}

func pickCum(cum []float64, u float64) int {
	lo, hi := 0, len(cum)-1
	for lo < hi {
		mid := int(uint(lo+hi) >> 1)
		if cum[mid] <= u {
			lo = mid + 1
		} else {
			hi = mid
		}
	}
	return lo
}

// value는 필드 i의 값을 붙이고 위치를 기록한다. 헤더가 먼저 만든 값이면 그것을 복사한다.
func (ct *ctemplate) value(dst []byte, i int, c *evctx) []byte {
	if c.early[i] {
		return append(dst, c.scratch[c.fstart[i]:c.fend[i]]...)
	}
	c.fstart[i] = len(dst)
	dst = ct.fields[i].gen(dst, c)
	c.fend[i] = len(dst)
	return dst
}

func (ct *ctemplate) appendCSV(dst []byte, c *evctx) []byte {
	for i := range ct.fields {
		if i > 0 {
			dst = append(dst, ct.delim)
		}
		dst = ct.value(dst, i, c)
	}
	return dst
}

// appendPairs는 LEEF·key=value 본문이다. 항상 빈 값인 필드는 키째 뺀다(LEEF는 없는 속성을
// "값 없음"으로 읽는다). omit_empty면 이번에 빈 값도 뺀다.
func (ct *ctemplate) appendPairs(dst []byte, c *evctx) []byte {
	if ct.kind == FormatLEEF {
		dst = append(dst, ct.leefPrefix...)
		if ct.leefEID >= 0 {
			dst = ct.value(dst, ct.leefEID, c)
		} else {
			dst = append(dst, ct.leefEIDFix...)
		}
		dst = append(dst, ct.leefSuffix...)
	}
	first := true
	for i := range ct.fields {
		f := &ct.fields[i]
		if f.alwaysEmpty {
			continue
		}
		mark := len(dst)
		if !first {
			dst = append(dst, ct.delim)
		}
		dst = append(dst, f.key...)
		before := len(dst)
		dst = ct.value(dst, i, c)
		if ct.omitEmpty && len(dst) == before {
			dst = dst[:mark]
			continue
		}
		first = false
	}
	return dst
}

func (ct *ctemplate) appendJSON(dst []byte, c *evctx) []byte {
	dst = append(dst, '{')
	first := true
	for i := range ct.fields {
		f := &ct.fields[i]
		if f.alwaysEmpty && ct.omitEmpty {
			continue
		}
		mark := len(dst)
		if !first {
			dst = append(dst, ',')
		}
		dst = append(dst, f.key...)
		if f.quoteWrap {
			dst = append(dst, '"')
		}
		before := len(dst)
		dst = ct.value(dst, i, c)
		if len(dst) == before && (ct.omitEmpty || !f.quoteWrap) {
			// 빈 숫자는 JSON이 아니다(`"n":`). 빼거나 null로 둔다.
			if ct.omitEmpty {
				dst = dst[:mark]
				continue
			}
			dst = append(dst, "null"...)
		}
		if f.quoteWrap {
			dst = append(dst, '"')
		}
		first = false
	}
	return append(dst, '}')
}

// RFC 5424 TIMESTAMP(마이크로초, UTC). 원본 gen과 같다.
const layoutRFC5424 = "2006-01-02T15:04:05.000000Z07:00"

// RFC 3164 TIMESTAMP: "Mmm dd hh:mm:ss", 날짜 한 자리는 공백으로 채운다(§4.1.2).
const layoutRFC3164 = "Jan _2 15:04:05"

func (ct *ctemplate) appendHeader(dst []byte, c *evctx) []byte {
	switch ct.header {
	case HeaderRFC5424:
		dst = append(dst, ct.pri...)
		dst = c.time.In(ct.tz).AppendFormat(dst, layoutRFC5424)
		dst = append(dst, ' ')
		dst = ct.appendHost(dst, c)
		dst = append(dst, ' ')
		dst = append(dst, ct.appName...)
		dst = append(dst, " - "...)
		dst = append(dst, ct.msgID...)
		dst = append(dst, " - "...)
	case HeaderRFC3164:
		dst = append(dst, ct.pri...)
		dst = c.time.In(ct.tz).AppendFormat(dst, layoutRFC3164)
		dst = append(dst, ' ')
		dst = ct.appendHost(dst, c)
		dst = append(dst, ' ')
		dst = append(dst, ct.appName...)
		dst = append(dst, ": "...)
	}
	return dst
}

func (ct *ctemplate) appendHost(dst []byte, c *evctx) []byte {
	if ct.hostField >= 0 && c.fend[ct.hostField] > c.fstart[ct.hostField] {
		return append(dst, c.scratch[c.fstart[ct.hostField]:c.fend[ct.hostField]]...)
	}
	return append(dst, ct.hostName...)
}

// ---------------------------------------------------------------------------
// builder: 템플릿 하나를 ctemplate으로

type builder struct {
	p      *Program
	t      *Template
	opt    Options
	enc    encoder
	issues []Issue
	names  map[string]int

	groupIdx  map[string]int
	groupDefs []groupDef
}

type groupDef struct {
	name    string
	card    int
	dist    string
	zipfS   float64
	fromIP  bool
	members []int
}

func (b *builder) fail(path, format string, args ...any) {
	b.issues = append(b.issues, Issue{Path: path, Message: fmt.Sprintf(format, args...)})
}

func (b *builder) build() (*ctemplate, error) {
	t := b.t
	ct := &ctemplate{id: t.ID, moduleID: t.ModuleID, hostField: -1, leefEID: -1, tz: time.UTC}
	b.checkBasics()
	b.setupFormat(ct)
	b.names = map[string]int{}
	for i, f := range t.Fields {
		path := fmt.Sprintf("fields[%d]", i)
		if f.Name == "" || len(f.Name) > MaxFieldName || !validFieldName(f.Name) {
			b.fail(path+".name", "필드 이름은 1~%d자의 영숫자와 _ . @ -만 쓸 수 있다", MaxFieldName)
		}
		if _, dup := b.names[f.Name]; dup && f.Name != "" {
			b.fail(path+".name", "필드 이름 %q가 겹친다", f.Name)
		}
		b.names[f.Name] = i
	}
	b.planGroups()
	ct.fields = make([]cfield, len(t.Fields))
	for i := range t.Fields {
		ct.fields[i] = b.buildField(i)
	}
	b.setupHeader(ct)
	ct.groups = b.finishGroups()
	if len(b.issues) > 0 {
		return nil, &CompileError{Template: t.ID, Issues: b.issues}
	}
	return ct, nil
}

func validFieldName(s string) bool {
	for i := 0; i < len(s); i++ {
		c := s[i]
		if !fieldNameByte(c) {
			return false
		}
	}
	return true
}

func (b *builder) checkBasics() {
	t := b.t
	if t.ID == "" {
		b.fail("id", "ID가 없다")
	}
	if t.Name == "" || len(t.Name) > MaxNameLen {
		b.fail("name", "이름은 1~%d자다", MaxNameLen)
	}
	if len(t.Fields) == 0 {
		b.fail("fields", "필드가 하나도 없다")
	}
	if len(t.Fields) > MaxFields {
		b.fail("fields", "필드는 %d개까지다: %d", MaxFields, len(t.Fields))
	}
}

// parseDelim은 구분자 표기("\t" 또는 한 바이트)를 읽는다.
func parseDelim(s string, def byte) (byte, bool) {
	switch {
	case s == "":
		return def, true
	case s == `\t` || s == "\t":
		return '\t', true
	case len(s) == 1:
		return s[0], true
	}
	return 0, false
}

func (b *builder) setupFormat(ct *ctemplate) {
	f := b.t.Format
	ct.kind = f.Kind
	ct.omitEmpty = f.OmitEmpty
	var def byte
	switch f.Kind {
	case FormatCSV:
		def = ','
	case FormatLEEF:
		def = '\t'
	case FormatKV:
		def = ' '
	case FormatJSON:
		def = ','
	default:
		b.fail("format.kind", "형식 %q를 모른다 (csv, leef, kv, json)", f.Kind)
		return
	}
	d, ok := parseDelim(f.Delimiter, def)
	if !ok {
		b.fail("format.delimiter", "구분자는 한 바이트 또는 \\t다: %q", f.Delimiter)
	}
	if isAlnum(d) || d == '\n' || d == '\r' {
		b.fail("format.delimiter", "구분자로 영숫자·줄바꿈은 쓸 수 없다(생성 값과 섞인다): %q", d)
	}
	ct.delim = d
	var quote byte
	if len(f.Quote) > 1 {
		b.fail("format.quote", "따옴표는 한 글자다")
	} else if len(f.Quote) == 1 {
		quote = f.Quote[0]
	}
	kvSep := byte('=')
	if f.KVSeparator != "" {
		if len(f.KVSeparator) != 1 {
			b.fail("format.kv_separator", "key=value 구분자는 한 글자다")
		} else {
			kvSep = f.KVSeparator[0]
		}
	}
	b.enc = encoder{kind: f.Kind, delim: d, quote: quote, kvSep: kvSep}
	if f.Kind == FormatLEEF {
		b.setupLEEF(ct)
	}
}

func isAlnum(c byte) bool {
	return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9'
}

func (b *builder) setupLEEF(ct *ctemplate) {
	h := b.t.Format.LEEF
	if h == nil {
		h = &LEEFHeader{}
	}
	ver := h.Version
	if ver == "" {
		ver = "2.0"
	}
	if ver != "1.0" && ver != "2.0" {
		b.fail("format.leef.version", "LEEF 버전은 1.0 또는 2.0이다")
	}
	pipe := encoder{kind: FormatCSV, delim: '|'}
	pre := []byte("LEEF:" + ver + "|")
	for _, v := range []string{h.Vendor, h.Product, h.ProductVersion} {
		pre = append(pre, pipe.clean(v)...)
		pre = append(pre, '|')
	}
	ct.leefPrefix = pre
	ct.leefEIDFix = pipe.clean(h.EventID)
	if ver == "2.0" {
		// LEEF 2.0: 머리 끝에 구분자 글자를 적는다. Tab을 그대로 넣으면 머리와 속성 경계가
		// 섞이므로 16진 표기(x09)를 쓴다(원본 gen과 같다).
		ct.leefSuffix = []byte(fmt.Sprintf("|x%02x|", ct.delim))
	} else {
		ct.leefSuffix = []byte("|")
	}
	if h.EventIDField != nil && *h.EventIDField != "" {
		ct.leefEID = -2 // 필드 색인은 이름을 다 읽은 뒤 setupHeader에서 정한다
	}
}

// setupHeader는 syslog 헤더와 머리가 먼저 쓰는 필드(early)를 정한다.
func (b *builder) setupHeader(ct *ctemplate) {
	if ct.leefEID == -2 {
		name := *b.t.Format.LEEF.EventIDField
		if i, ok := b.names[name]; ok {
			ct.leefEID = i
			// LEEF 머리의 event_id는 본문보다 먼저 쓰지만 ctemplate.value가 위치를 기록하므로
			// scratch가 필요 없다. 본문에서는 같은 필드가 앞에서 쓴 위치를 복사하지 않고 다시
			// 만들면 값이 달라지므로 early로 둔다.
			b.markEarly(ct, i, "format.leef.event_id_field")
		} else {
			b.fail("format.leef.event_id_field", "필드 %q가 없다", name)
			ct.leefEID = -1
		}
	}
	kind := b.t.HeaderKind()
	if b.opt.HeaderOverride != "" {
		kind = b.opt.HeaderOverride
	}
	switch kind {
	case HeaderNone:
		ct.header = HeaderNone
		return
	case HeaderRFC5424, HeaderRFC3164:
		ct.header = kind
	default:
		b.fail("header.kind", "헤더 %q를 모른다 (none, rfc5424, rfc3164)", kind)
		return
	}
	h := b.t.Header
	if h == nil {
		h = &SyslogHeader{}
	}
	fac, sev := 16, 6 // local0, informational (RFC 5424 §6.2.1)
	if h.Facility != nil {
		fac = *h.Facility
	}
	if h.Severity != nil {
		sev = *h.Severity
	}
	if fac < 0 || fac > 23 {
		b.fail("header.facility", "facility는 0~23이다")
	}
	if sev < 0 || sev > 7 {
		b.fail("header.severity", "severity는 0~7이다")
	}
	if kind == HeaderRFC5424 {
		ct.pri = []byte("<" + strconv.Itoa(fac*8+sev) + ">1 ")
	} else {
		ct.pri = []byte("<" + strconv.Itoa(fac*8+sev) + ">")
	}
	ct.hostName = headerToken(h.Hostname, 255)
	ct.appName = headerToken(h.AppName, 48)
	if kind == HeaderRFC3164 && h.AppName == "" {
		ct.appName = []byte("loggen")
	}
	ct.msgID = headerToken(h.MsgID, 32)
	if h.HostnameField != nil && *h.HostnameField != "" {
		if i, ok := b.names[*h.HostnameField]; ok {
			ct.hostField = i
			b.markEarly(ct, i, "header.hostname_field")
		} else {
			b.fail("header.hostname_field", "필드 %q가 없다", *h.HostnameField)
		}
	}
}

func (b *builder) markEarly(ct *ctemplate, i int, path string) {
	if b.t.Fields[i].Generator.Kind == KindRef {
		b.fail(path, "머리에 쓰는 필드는 ref 생성기일 수 없다(앞 필드가 아직 없다)")
		return
	}
	for _, e := range ct.early {
		if e == i {
			return
		}
	}
	ct.early = append(ct.early, i)
}

// ---------------------------------------------------------------------------
// 무리(group)

// planGroups는 무리마다 색인 범위와 분포를 정한다. 처음 나온 ip 구성원이 정하고, ip가
// 없으면 처음 나온 카디널리티, 그것도 없으면 목록 길이다(spec GenIP.group).
func (b *builder) planGroups() {
	b.groupIdx = map[string]int{}
	for i := range b.t.Fields {
		g := &b.t.Fields[i].Generator
		if g.variant() == nil {
			continue
		}
		name := g.group()
		if name == "" {
			continue
		}
		path := fmt.Sprintf("fields[%d].generator.group", i)
		if len(name) > MaxGroupName {
			b.fail(path, "무리 이름은 %d자까지다", MaxGroupName)
			continue
		}
		gi, ok := b.groupIdx[name]
		if !ok {
			gi = len(b.groupDefs)
			b.groupIdx[name] = gi
			b.groupDefs = append(b.groupDefs, groupDef{name: name})
		}
		d := &b.groupDefs[gi]
		d.members = append(d.members, i)
		switch g.Kind {
		case KindIP:
			if !d.fromIP {
				d.fromIP = true
				d.card = intOr(g.IP.Cardinality, defaultIPCardinality)
				d.dist, d.zipfS = g.IP.Distribution, g.IP.ZipfS
			}
		case KindPattern:
			if g.Pattern.Cardinality == nil {
				b.fail(path, "무리에 든 pattern에는 cardinality가 있어야 한다(색인마다 값 하나)")
			} else if d.card == 0 && !d.fromIP {
				d.card, d.dist, d.zipfS = *g.Pattern.Cardinality, g.Pattern.Distribution, g.Pattern.ZipfS
			}
		case KindCharset:
			if g.Charset.Cardinality == nil {
				b.fail(path, "무리에 든 charset에는 cardinality가 있어야 한다")
			} else if d.card == 0 && !d.fromIP {
				d.card, d.dist = *g.Charset.Cardinality, g.Charset.Distribution
			}
		case KindEnum:
			if d.card == 0 && !d.fromIP {
				d.card, d.dist = len(g.Enum.Values), DistUniform
			}
		}
	}
	for i := range b.groupDefs {
		d := &b.groupDefs[i]
		if d.card < 1 {
			d.card = 1
		}
		if d.card > MaxCardinality {
			d.card = MaxCardinality
		}
	}
}

func (b *builder) finishGroups() []cgroup {
	out := make([]cgroup, len(b.groupDefs))
	for i, d := range b.groupDefs {
		out[i] = cgroup{pick: distPicker(d.card, d.dist, d.zipfS), card: d.card}
	}
	return out
}

func intOr(p *int, def int) int {
	if p == nil {
		return def
	}
	return *p
}

// poolRand는 생성기 하나 전용 난수원이다. seed와 생성기 설정(무리 이름 제외)에서 정해서,
// 같은 설정의 생성기 두 개(예: 출발지 IP와 출발지 NAT IP)는 **같은 풀**을 갖는다 — 원본 gen에서
// NAT 주소가 출발지와 같은 풀에서 다른 색인으로 나오던 동작을 그대로 둔다.
func (b *builder) poolRand(parts ...string) *rand.Rand {
	h := fnv.New64a()
	for _, p := range parts {
		_, _ = h.Write([]byte(p)) //nolint:errcheck // hash.Hash.Write는 오류를 내지 않는다
		_, _ = h.Write([]byte{0}) //nolint:errcheck // 위와 같다
	}
	return rand.New(rand.NewPCG(b.opt.Seed, h.Sum64())) //nolint:gosec // 풀 구성용 분포. 암호학적 난수가 필요 없다
}

// fieldNameByte는 이름에 쓸 수 있는 글자인지 본다(정규식 대신 바이트 비교).
func fieldNameByte(c byte) bool {
	return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '_' || c == '.' || c == '@' || c == '-'
}
