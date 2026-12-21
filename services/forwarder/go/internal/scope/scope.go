// Package scope는 전송 규칙의 범위 조건(IR 필터, spec/ir/filter.schema.json)을 Go에서 평가한다.
//
// forwarding.md §4.6·FW-D8: 지원 연산은 and·or·not, eq·ne·in·lt·lte·gt·gte·range·exists뿐이다. IP 대역은 `cidr` 리터럴
// (spec/ir README §3.8, S28)로 eq·ne·in에서 받는다. 정규식·와일드카드·
// contains·starts_with·ends_with는 **거절한다**(레코드마다 비싸고 적대적 무늬 방어를 Go로 다시 만들어야 한다). server가
// 저장할 때 먼저 거절하고, forwarder는 스냅샷을 적용할 때 다시 본다(forwarding.yaml "상한").
//
// 의미는 spec/ir/README.md §3을 따른다: 값이 없는 필드의 비교는 모두 거짓(3.1), ne는 "있고 다르다"(3.2), 문자열 비교는
// 비교 키(normalize → ci면 소문자 접기, 3.13~3.15), IPv4와 IPv6는 서로 같지 않다(3.7), range 기본은 [from, to)(3.4),
// 목록 필드는 원소 하나라도 맞으면 참(3.14).
//
// 데이터 경로다(AGENTS.md §5-6). 컴파일은 규칙을 적용할 때 한 번, Eval은 레코드마다 할당 없이 돈다.
// 헤더 칸 조건은 Field를 풀지 않고 평가한다 — 본문 칸은 그 조건에 닿을 때만 푼다(§4.6 "헤더 조건을 먼저").
package scope

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"math"
	"net/netip"
	"time"
	"unicode"
	"unicode/utf8"

	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
	"github.com/life-coding/clips/services/forwarder/go/internal/record"
)

// 상한 (forwarding.md §4.6 "상한": 조건 노드 ≤ 64, in 값 ≤ 1,000 — 추정값).
const (
	MaxNodes    = 64
	MaxInValues = 1000
	// maxScopeBytes는 범위 JSON 하나의 상한이다. in 1,000개 × 문자열 4,096자(common.schema.json Literal)가 최악이라 그보다 크게 둔다.
	maxScopeBytes = 8 << 20
)

// ErrUnsupported는 FW-D8 밖의 조건이다. 감싼 오류의 문장이 이유다(규칙 적용 보고 reason).
var ErrUnsupported = errors.New("지원하지 않는 범위 조건")

// Filter는 컴파일된 범위 조건이다. nil Filter는 "전체"다(모든 레코드가 맞는다 — FW-D10).
//
// 동시성: **고루틴 하나에서만** Eval한다. 문자열 비교 키를 만드는 스크래치 버퍼를 가진다. 규칙 러너마다 따로 컴파일한다.
type Filter struct {
	root    *node
	scratch []byte
}

// Eval은 레코드가 범위에 맞는지 본다. 본문 칸을 풀 수 없는 레코드는 본문 칸 조건에서 "값 없음"(거짓)이다.
func (f *Filter) Eval(v *record.View) bool {
	if f == nil || f.root == nil {
		return true
	}
	return f.eval(f.root, v)
}

type opcode uint8

const (
	opAnd opcode = iota + 1
	opOr
	opNot
	opEq
	opNe
	opLt
	opLte
	opGt
	opGte
	opIn
	opRange
	opExists
)

type litType uint8

const (
	litString litType = iota + 1
	litInt
	litDouble
	litBool
	litIP
	litCountry
	litTimestamp
	litCIDR
)

// literal은 미리 풀어 둔 리터럴이다. 문자열은 그 필드의 비교 키로 바꿔 둔다(3.13).
type literal struct {
	key []byte // string·country: 비교 키
	ip  netip.Addr
	// cidr는 호스트 비트를 0으로 맞춘 대역이다(README §3.52). litCIDR일 때만 쓴다.
	cidr netip.Prefix
	i    int64 // int64·timestamp(마이크로초)
	f   float64
	typ litType
	b   bool
}

type headerField uint8

const (
	hdrNone headerField = iota
	hdrEventTime
	hdrRecvTime
	hdrTenantID
	hdrSiteID
	hdrDeviceID
	hdrDeviceType
	hdrModuleID
)

// fieldRef는 이름을 풀어 둔 필드다. 헤더 칸이거나 본문 Field id 목록이다(장비 고유 칸은 모듈마다 id가 달라 여럿일 수 있다).
type fieldRef struct {
	ids    []uint32
	header headerField
	// ci·upper는 문자열 비교 키 규칙이다(3.13). known이 false면 리터럴 타입의 기본값을 쓴다(레지스트리에 없는 이름).
	ci, upper, known bool
	// typ은 레지스트리의 필드 타입이다(known일 때만 뜻이 있다). cidr 리터럴의 "ip 필드에만"(4.20) 검사에 쓴다.
	typ schemagen.FieldType
}

type node struct {
	kids     []*node
	field    fieldRef
	lit      literal
	from, to *literal
	strSet   map[string]struct{}
	intSet   map[int64]struct{}
	lits     []literal // in: 집합에 넣지 못한 타입(double·ip·bool)
	op       opcode
	incFrom  bool
	incTo    bool
}

// irNode는 IR JSON 노드 하나다. 모르는 칸은 거절한다(filter.schema.json의 각 노드는 additionalProperties: false).
type irNode struct {
	Op            string      `json:"op"`
	Nodes         []irNode    `json:"nodes"`
	Node          *irNode     `json:"node"`
	Field         string      `json:"field"`
	Value         *irLiteral  `json:"value"`
	Values        []irLiteral `json:"values"`
	From          *irLiteral  `json:"from"`
	To            *irLiteral  `json:"to"`
	IncludeFrom   *bool       `json:"include_from"`
	IncludeTo     *bool       `json:"include_to"`
	Pattern       *string     `json:"pattern"`
	CaseSensitive *bool       `json:"case_sensitive"`
}

type irLiteral struct {
	Type  string          `json:"type"`
	Value json.RawMessage `json:"value"`
}

// Names는 필드 이름을 푸는 표다. 내장(공통·카테고리·장비 고유) 필드는 생성 표에서, 사용자 등록 로그 유형의 필드는 스냅샷의
// log_type_fields에서 온다(forwarding.yaml ForwardingSnapshot.log_type_fields).
type Names struct {
	user map[string]uint32
}

// NewNames는 사용자 필드 이름 → field_id 표로 Names를 만든다. user는 복사하지 않는다(호출 뒤 고치지 않는다).
func NewNames(user map[string]uint32) *Names { return &Names{user: user} }

// columnIDs는 장비 고유 칸의 질의 이름(QueryName) → field_id 목록이다. 생성 표에서 한 번 만든다.
var columnIDs = func() map[string]*fieldRef {
	out := map[string]*fieldRef{}
	for _, cols := range schemagen.ModuleColumns {
		for _, c := range cols {
			if c.Mapped {
				continue // 공통·카테고리 필드로 옮겨져 장비 고유 필드로 저장되지 않는다(Column.Mapped)
			}
			ref := out[c.QueryName]
			if ref == nil {
				ref = &fieldRef{known: true, ci: c.Collation == "ci", upper: c.Normalize == "upper_ascii", typ: c.Type}
				out[c.QueryName] = ref
			}
			if !containsID(ref.ids, uint32(c.FieldID)) {
				ref.ids = append(ref.ids, uint32(c.FieldID))
			}
		}
	}
	return out
}()

func containsID(ids []uint32, id uint32) bool {
	for _, x := range ids {
		if x == id {
			return true
		}
	}
	return false
}

func (n *Names) resolve(name string) (fieldRef, bool) {
	if id, ok := schemagen.FieldIDByName(name); ok {
		meta, ok := schemagen.FieldMetaByID(id)
		if !ok {
			return fieldRef{}, false
		}
		ref := fieldRef{known: true, ci: meta.Collation == "ci", upper: meta.Normalize == "upper_ascii", typ: meta.Type}
		if meta.InHeader {
			ref.header = headerFor(meta.ID)
			if ref.header == hdrNone {
				return fieldRef{}, false
			}
			return ref, true
		}
		ref.ids = []uint32{uint32(meta.ID)}
		return ref, true
	}
	if ref, ok := columnIDs[name]; ok {
		return *ref, true
	}
	if n != nil {
		if id, ok := n.user[name]; ok {
			// 사용자 필드의 타입·collation은 스냅샷에 없다. 리터럴 타입의 기본값을 쓴다(3.13 "레지스트리에 없는 이름").
			return fieldRef{ids: []uint32{id}}, true
		}
	}
	return fieldRef{}, false
}

func headerFor(id schemagen.FieldID) headerField {
	switch id {
	case schemagen.FieldEventTime:
		return hdrEventTime
	case schemagen.FieldRecvTime:
		return hdrRecvTime
	case schemagen.FieldTenantID:
		return hdrTenantID
	case schemagen.FieldSiteID:
		return hdrSiteID
	case schemagen.FieldDeviceID:
		return hdrDeviceID
	case schemagen.FieldDeviceType:
		return hdrDeviceType
	case schemagen.FieldModuleID:
		return hdrModuleID
	}
	return hdrNone
}

// Compile은 범위 JSON을 컴파일한다. 비었거나 null이면 nil(전체)이다.
// 오류는 ErrUnsupported를 감싸고, 문장은 사람이 읽는 이유(어느 노드·무엇)다. 원본 값을 오류에 그대로 넣지 않는다.
func Compile(raw json.RawMessage, names *Names) (*Filter, error) {
	trimmed := bytes.TrimSpace(raw)
	if len(trimmed) == 0 || bytes.Equal(trimmed, []byte("null")) {
		return nil, nil
	}
	if len(trimmed) > maxScopeBytes {
		return nil, fmt.Errorf("%w: 범위 조건 %d바이트가 상한 %d를 넘는다", ErrUnsupported, len(trimmed), maxScopeBytes)
	}
	var top irNode
	dec := json.NewDecoder(bytes.NewReader(trimmed))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&top); err != nil {
		return nil, fmt.Errorf("%w: 범위 조건 모양이 맞지 않다: %v", ErrUnsupported, err)
	}
	c := compiler{names: names}
	root, err := c.compile(&top, "")
	if err != nil {
		return nil, err
	}
	return &Filter{root: root}, nil
}

type compiler struct {
	names *Names
	count int
}

func (c *compiler) unsupported(path, format string, args ...any) error {
	if path == "" {
		path = "/"
	}
	return fmt.Errorf("%w: %s: %s", ErrUnsupported, path, fmt.Sprintf(format, args...))
}

func (c *compiler) compile(in *irNode, path string) (*node, error) {
	c.count++
	if c.count > MaxNodes {
		return nil, c.unsupported(path, "조건 노드가 %d개를 넘는다", MaxNodes)
	}
	switch in.Op {
	case "and", "or":
		if len(in.Nodes) == 0 {
			return nil, c.unsupported(path, "%s에 조건이 없다", in.Op)
		}
		n := &node{op: opAnd}
		if in.Op == "or" {
			n.op = opOr
		}
		for i := range in.Nodes {
			kid, err := c.compile(&in.Nodes[i], fmt.Sprintf("%s/nodes/%d", path, i))
			if err != nil {
				return nil, err
			}
			n.kids = append(n.kids, kid)
		}
		return n, nil
	case "not":
		if in.Node == nil {
			return nil, c.unsupported(path, "not에 조건이 없다")
		}
		kid, err := c.compile(in.Node, path+"/node")
		if err != nil {
			return nil, err
		}
		return &node{op: opNot, kids: []*node{kid}}, nil
	case "eq", "ne", "lt", "lte", "gt", "gte":
		return c.compare(in, path)
	case "in":
		return c.in(in, path)
	case "range":
		return c.rangeNode(in, path)
	case "exists":
		ref, err := c.field(in, path)
		if err != nil {
			return nil, err
		}
		return &node{op: opExists, field: ref}, nil
	case "contains", "starts_with", "ends_with", "wildcard", "regex":
		return nil, c.unsupported(path, "%s는 전송 범위에서 쓸 수 없다(FW-D8: 정규식·와일드카드·문자열 무늬 제외)", in.Op)
	default:
		return nil, c.unsupported(path, "모르는 연산 %q", clip(in.Op))
	}
}

func (c *compiler) field(in *irNode, path string) (fieldRef, error) {
	if in.Field == "" {
		return fieldRef{}, c.unsupported(path, "field가 없다")
	}
	ref, ok := c.names.resolve(in.Field)
	if !ok {
		return fieldRef{}, c.unsupported(path+"/field", "모르는 필드 %q", clip(in.Field))
	}
	return ref, nil
}

var compareOps = map[string]opcode{"eq": opEq, "ne": opNe, "lt": opLt, "lte": opLte, "gt": opGt, "gte": opGte}

func (c *compiler) compare(in *irNode, path string) (*node, error) {
	ref, err := c.field(in, path)
	if err != nil {
		return nil, err
	}
	if in.Value == nil {
		return nil, c.unsupported(path, "value가 없다")
	}
	lit, err := c.literal(in.Value, ref, path+"/value")
	if err != nil {
		return nil, err
	}
	op := compareOps[in.Op]
	if lit.typ == litBool && op != opEq && op != opNe {
		return nil, c.unsupported(path, "bool에는 순서 비교를 쓸 수 없다(spec/ir README §4 4.4)")
	}
	if lit.typ == litCIDR && op != opEq && op != opNe {
		return nil, c.unsupported(path, "cidr에는 순서 비교를 쓸 수 없다(spec/ir README §4 4.20)")
	}
	return &node{op: op, field: ref, lit: lit}, nil
}

func (c *compiler) in(in *irNode, path string) (*node, error) {
	ref, err := c.field(in, path)
	if err != nil {
		return nil, err
	}
	if len(in.Values) == 0 {
		return nil, c.unsupported(path, "values가 비었다")
	}
	if len(in.Values) > MaxInValues {
		return nil, c.unsupported(path+"/values", "값 %d개가 상한 %d를 넘는다", len(in.Values), MaxInValues)
	}
	n := &node{op: opIn, field: ref}
	var first litType
	for i := range in.Values {
		lit, err := c.literal(&in.Values[i], ref, fmt.Sprintf("%s/values/%d", path, i))
		if err != nil {
			return nil, err
		}
		if i == 0 {
			first = lit.typ
		} else if lit.typ != first {
			return nil, c.unsupported(path+"/values", "값의 타입이 섞였다(spec/ir README §4 4.1)")
		}
		switch lit.typ {
		case litString, litCountry:
			if n.strSet == nil {
				n.strSet = make(map[string]struct{}, len(in.Values))
			}
			n.strSet[string(lit.key)] = struct{}{}
		case litInt, litTimestamp:
			if n.intSet == nil {
				n.intSet = make(map[int64]struct{}, len(in.Values))
			}
			n.intSet[lit.i] = struct{}{}
		default:
			n.lits = append(n.lits, lit)
		}
	}
	n.lit.typ = first
	return n, nil
}

func (c *compiler) rangeNode(in *irNode, path string) (*node, error) {
	ref, err := c.field(in, path)
	if err != nil {
		return nil, err
	}
	if in.From == nil && in.To == nil {
		return nil, c.unsupported(path, "from과 to가 둘 다 없다")
	}
	n := &node{op: opRange, field: ref, incFrom: true}
	if in.IncludeFrom != nil {
		n.incFrom = *in.IncludeFrom
	}
	if in.IncludeTo != nil {
		n.incTo = *in.IncludeTo
	}
	if in.From != nil {
		lit, err := c.literal(in.From, ref, path+"/from")
		if err != nil {
			return nil, err
		}
		n.from = &lit
	}
	if in.To != nil {
		lit, err := c.literal(in.To, ref, path+"/to")
		if err != nil {
			return nil, err
		}
		n.to = &lit
	}
	if n.from != nil && n.to != nil && n.from.typ != n.to.typ {
		return nil, c.unsupported(path, "from과 to의 타입이 다르다(spec/ir README §4 4.2)")
	}
	if (n.from != nil && n.from.typ == litBool) || (n.to != nil && n.to.typ == litBool) {
		return nil, c.unsupported(path, "bool에는 범위를 쓸 수 없다")
	}
	if (n.from != nil && n.from.typ == litCIDR) || (n.to != nil && n.to.typ == litCIDR) {
		return nil, c.unsupported(path, "cidr에는 범위를 쓸 수 없다(spec/ir README §4 4.20)")
	}
	return n, nil
}

func (c *compiler) literal(in *irLiteral, ref fieldRef, path string) (literal, error) {
	var lit literal
	switch in.Type {
	case "string", "country":
		var s string
		if err := json.Unmarshal(in.Value, &s); err != nil {
			return lit, c.unsupported(path, "%s 리터럴이 문자열이 아니다", in.Type)
		}
		if len(s) > 4096 {
			return lit, c.unsupported(path, "문자열이 4,096바이트를 넘는다")
		}
		lit.typ = litString
		ci, upper := ref.ci, ref.upper
		if in.Type == "country" {
			lit.typ = litCountry
		}
		if !ref.known {
			// 3.13: 레지스트리에 없는 이름은 타입 기본값 — string은 ci, country는 cs + upper_ascii.
			ci, upper = lit.typ == litString, lit.typ == litCountry
		}
		lit.key = appendKey(nil, []byte(s), ci, upper)
	case "int64":
		var x int64
		if err := json.Unmarshal(in.Value, &x); err != nil {
			return lit, c.unsupported(path, "int64 리터럴이 정수가 아니다")
		}
		lit.typ, lit.i = litInt, x
	case "double":
		var x float64
		if err := json.Unmarshal(in.Value, &x); err != nil || math.IsNaN(x) {
			return lit, c.unsupported(path, "double 리터럴이 수가 아니다")
		}
		lit.typ, lit.f = litDouble, x
	case "bool":
		var x bool
		if err := json.Unmarshal(in.Value, &x); err != nil {
			return lit, c.unsupported(path, "bool 리터럴이 아니다")
		}
		lit.typ, lit.b = litBool, x
	case "ip":
		var s string
		if err := json.Unmarshal(in.Value, &s); err != nil {
			return lit, c.unsupported(path, "ip 리터럴이 문자열이 아니다")
		}
		addr, err := netip.ParseAddr(s)
		if err != nil || addr.Zone() != "" {
			return lit, c.unsupported(path, "ip 리터럴을 읽을 수 없다")
		}
		lit.typ, lit.ip = litIP, addr
	case "timestamp":
		var s string
		if err := json.Unmarshal(in.Value, &s); err != nil {
			return lit, c.unsupported(path, "timestamp 리터럴이 문자열이 아니다")
		}
		t, err := time.Parse(time.RFC3339Nano, s)
		if err != nil {
			return lit, c.unsupported(path, "timestamp 리터럴이 RFC 3339가 아니다")
		}
		lit.typ, lit.i = litTimestamp, t.UnixMicro()
	case "cidr":
		prefix, err := parseCIDR(in.Value)
		if err != nil {
			return lit, c.unsupported(path, "%v", err)
		}
		if ref.known && ref.header == hdrNone && ref.typ != schemagen.TypeIP {
			return lit, c.unsupported(path, "cidr는 ip 필드에만 쓴다(spec/ir README §4 4.20)")
		}
		lit.typ, lit.cidr = litCIDR, prefix
	default:
		return lit, c.unsupported(path, "모르는 리터럴 타입 %q", clip(in.Type))
	}
	if ref.header != hdrNone {
		if err := checkHeaderLiteral(ref.header, lit.typ); err != nil {
			return lit, c.unsupported(path, "%v", err)
		}
	}
	return lit, nil
}

// maxCIDRLen은 cidr 리터럴 글자 수 상한이다(spec/ir/common.schema.json cidr maxLength 49).
const maxCIDRLen = 49

// parseCIDR는 cidr 리터럴 값(`<주소>/<접두어 길이>`)을 읽는다(README §3.52). 호스트 비트는 0으로 맞춘다(Masked).
// zone(`%…`)은 netip.ParsePrefix가 거절한다. 오류 문장에 원본 값을 넣지 않는다.
func parseCIDR(raw json.RawMessage) (netip.Prefix, error) {
	var s string
	if err := json.Unmarshal(raw, &s); err != nil {
		return netip.Prefix{}, errors.New("cidr 리터럴이 문자열이 아니다")
	}
	if len(s) > maxCIDRLen {
		return netip.Prefix{}, fmt.Errorf("cidr 리터럴이 %d자를 넘는다", maxCIDRLen)
	}
	prefix, err := netip.ParsePrefix(s)
	if err != nil {
		return netip.Prefix{}, errors.New("cidr 리터럴을 읽을 수 없다(<주소>/<접두어 길이>)")
	}
	return prefix.Masked(), nil
}

func checkHeaderLiteral(h headerField, t litType) error {
	switch h {
	case hdrEventTime, hdrRecvTime:
		if t != litTimestamp {
			return errors.New("시각 칸에는 timestamp 리터럴만 쓴다")
		}
	default:
		if t != litInt {
			return errors.New("헤더 번호 칸에는 int64 리터럴만 쓴다")
		}
	}
	return nil
}

func clip(s string) string {
	const n = 64
	if len(s) <= n {
		return s
	}
	cut := n
	for cut > 0 && !utf8.RuneStart(s[cut]) {
		cut--
	}
	return s[:cut] + "…"
}

// appendKey는 비교 키를 dst 뒤에 붙인다(3.13): upper_ascii면 ASCII 소문자를 대문자로, 그다음 ci면 소문자로 접는다.
// ASCII 밖 글자의 소문자 접기는 unicode.ToLower다(Java toLowerCase(Locale.ROOT)와 일부 글자에서 다를 수 있다 — README §10 I10).
// 잘못된 UTF-8 바이트는 그대로 둔다.
func appendKey(dst, s []byte, ci, upper bool) []byte {
	if !ci && !upper {
		return append(dst, s...)
	}
	for i := 0; i < len(s); {
		c := s[i]
		if c < utf8.RuneSelf {
			if upper && 'a' <= c && c <= 'z' {
				c -= 'a' - 'A'
			}
			if ci && 'A' <= c && c <= 'Z' {
				c += 'a' - 'A'
			}
			dst = append(dst, c)
			i++
			continue
		}
		r, size := utf8.DecodeRune(s[i:])
		if r == utf8.RuneError && size == 1 || !ci {
			dst = append(dst, s[i:i+size]...)
		} else {
			dst = utf8.AppendRune(dst, unicode.ToLower(r))
		}
		i += size
	}
	return dst
}

// ---------- 평가 ----------

func (f *Filter) eval(n *node, v *record.View) bool {
	switch n.op {
	case opAnd:
		for _, k := range n.kids {
			if !f.eval(k, v) {
				return false
			}
		}
		return true
	case opOr:
		for _, k := range n.kids {
			if f.eval(k, v) {
				return true
			}
		}
		return false
	case opNot:
		return !f.eval(n.kids[0], v)
	}
	if n.field.header != hdrNone {
		return f.evalHeader(n, v)
	}
	fld := findField(v, n.field.ids)
	if fld == nil {
		return false // 3.1 값이 없으면 모든 비교는 거짓. exists도 거짓
	}
	if n.op == opExists {
		return true
	}
	switch fld.Kind {
	case record.KindStr:
		return f.matchString(n, fld.Bytes)
	case record.KindStrList:
		it := record.NewStrIter(fld.Bytes)
		for s, ok := it.Next(); ok; s, ok = it.Next() {
			if f.matchString(n, s) {
				return true
			}
		}
		return false
	case record.KindI64:
		return matchInt(n, fld.I64(), litInt)
	case record.KindTS:
		return matchInt(n, fld.I64(), litTimestamp)
	case record.KindI64List:
		it := record.NewI64Iter(fld.Bytes)
		for x, ok := it.Next(); ok; x, ok = it.Next() {
			if matchInt(n, x, litInt) {
				return true
			}
		}
		return false
	case record.KindF64:
		return matchFloat(n, fld.F64())
	case record.KindBool:
		return matchBool(n, fld.Num == 1)
	case record.KindIP:
		return matchIP(n, fld.Bytes)
	}
	return false
}

func findField(v *record.View, ids []uint32) *record.Field {
	for _, id := range ids {
		if fld := v.Find(id); fld != nil {
			return fld
		}
	}
	return nil
}

func (f *Filter) evalHeader(n *node, v *record.View) bool {
	if n.op == opExists {
		return true // 헤더 칸은 늘 있다
	}
	switch n.field.header {
	case hdrEventTime:
		return matchInt(n, v.EventTimeUS, litTimestamp)
	case hdrRecvTime:
		return matchInt(n, v.RecvTimeUS, litTimestamp)
	case hdrTenantID:
		return matchInt(n, int64(v.TenantID), litInt)
	case hdrSiteID:
		return matchInt(n, int64(v.SiteID), litInt)
	case hdrDeviceID:
		if v.DeviceID > math.MaxInt64 {
			return false
		}
		return matchInt(n, int64(v.DeviceID), litInt)
	case hdrDeviceType:
		return matchInt(n, int64(v.DeviceType), litInt)
	case hdrModuleID:
		return matchInt(n, int64(v.ModuleID), litInt)
	}
	return false
}

// decide는 비교 결과(저장 값 대 리터럴의 순서)를 연산의 참거짓으로 바꾼다.
// 비교할 수 없는 경우(타입이 다르다)는 호출자가 먼저 거짓으로 걸러 낸다.
func decide(op opcode, cmp int) bool {
	switch op {
	case opEq:
		return cmp == 0
	case opNe:
		return cmp != 0
	case opLt:
		return cmp < 0
	case opLte:
		return cmp <= 0
	case opGt:
		return cmp > 0
	case opGte:
		return cmp >= 0
	}
	return false
}

func inRange(n *node, cmpFrom, cmpTo func(*literal) (int, bool)) bool {
	if n.from != nil {
		c, ok := cmpFrom(n.from)
		if !ok || c < 0 || (c == 0 && !n.incFrom) {
			return false
		}
	}
	if n.to != nil {
		c, ok := cmpTo(n.to)
		if !ok || c > 0 || (c == 0 && !n.incTo) {
			return false
		}
	}
	return true
}

func (f *Filter) matchString(n *node, stored []byte) bool {
	typ := n.lit.typ
	if n.op == opRange {
		if n.from != nil {
			typ = n.from.typ
		} else {
			typ = n.to.typ
		}
	}
	if typ != litString && typ != litCountry {
		return false
	}
	ci, upper := n.field.ci, n.field.upper
	if !n.field.known {
		ci, upper = typ == litString, typ == litCountry
	}
	f.scratch = appendKey(f.scratch[:0], stored, ci, upper)
	key := f.scratch
	switch n.op {
	case opIn:
		_, ok := n.strSet[string(key)] // string(key) 변환은 맵 조회에서 할당하지 않는다(컴파일러 최적화)
		return ok
	case opRange:
		cmp := func(l *literal) (int, bool) { return bytes.Compare(key, l.key), true }
		return inRange(n, cmp, cmp)
	default:
		return decide(n.op, bytes.Compare(key, n.lit.key))
	}
}

func cmpInt(a, b int64) int {
	switch {
	case a < b:
		return -1
	case a > b:
		return 1
	}
	return 0
}

func cmpFloat(a, b float64) (int, bool) {
	if math.IsNaN(a) || math.IsNaN(b) {
		return 0, false
	}
	switch {
	case a < b:
		return -1, true
	case a > b:
		return 1, true
	}
	return 0, true
}

// matchInt는 정수 계열 저장 값(kind: litInt 또는 litTimestamp)을 비교한다. double 리터럴은 수로 비교한다.
func matchInt(n *node, x int64, kind litType) bool {
	litCmp := func(l *literal) (int, bool) {
		switch {
		case l.typ == kind:
			return cmpInt(x, l.i), true
		case kind == litInt && l.typ == litDouble:
			return cmpFloat(float64(x), l.f)
		}
		return 0, false
	}
	switch n.op {
	case opIn:
		if n.intSet != nil && n.lit.typ == kind {
			_, ok := n.intSet[x]
			return ok
		}
		for i := range n.lits {
			if c, ok := litCmp(&n.lits[i]); ok && c == 0 {
				return true
			}
		}
		return false
	case opRange:
		return inRange(n, litCmp, litCmp)
	default:
		c, ok := litCmp(&n.lit)
		return ok && decide(n.op, c)
	}
}

func matchFloat(n *node, x float64) bool {
	litCmp := func(l *literal) (int, bool) {
		switch l.typ {
		case litDouble:
			return cmpFloat(x, l.f)
		case litInt:
			return cmpFloat(x, float64(l.i))
		}
		return 0, false
	}
	switch n.op {
	case opIn:
		if n.intSet != nil && n.lit.typ == litInt && x == math.Trunc(x) && math.Abs(x) < 1<<53 {
			_, ok := n.intSet[int64(x)]
			return ok
		}
		for i := range n.lits {
			if c, ok := litCmp(&n.lits[i]); ok && c == 0 {
				return true
			}
		}
		return false
	case opRange:
		return inRange(n, litCmp, litCmp)
	default:
		c, ok := litCmp(&n.lit)
		return ok && decide(n.op, c)
	}
}

func matchBool(n *node, x bool) bool {
	switch n.op {
	case opEq, opNe:
		if n.lit.typ != litBool {
			return false
		}
		return (x == n.lit.b) == (n.op == opEq)
	case opIn:
		for i := range n.lits {
			if n.lits[i].typ == litBool && n.lits[i].b == x {
				return true
			}
		}
	}
	return false
}

// matchIP는 저장된 IP 바이트(4 또는 16바이트)를 비교한다. 3.7: IPv4와 IPv6는 서로 같지 않다(IPv4-mapped도 다르다).
// 순서 비교도 같은 길이끼리만 한다 — 다른 계열은 비교할 수 없어 거짓이다.
func matchIP(n *node, stored []byte) bool {
	if len(stored) != 4 && len(stored) != 16 {
		return false
	}
	if n.lit.typ == litCIDR {
		return matchCIDR(n, stored)
	}
	litCmp := func(l *literal) (int, bool) {
		if l.typ != litIP {
			return 0, false
		}
		if l.ip.Is4() {
			if len(stored) != 4 {
				return 0, false
			}
			a := l.ip.As4()
			return bytes.Compare(stored, a[:]), true
		}
		if len(stored) != 16 {
			return 0, false
		}
		a := l.ip.As16()
		return bytes.Compare(stored, a[:]), true
	}
	switch n.op {
	case opIn:
		for i := range n.lits {
			if c, ok := litCmp(&n.lits[i]); ok && c == 0 {
				return true
			}
		}
		return false
	case opRange:
		return inRange(n, litCmp, litCmp)
	default:
		c, ok := litCmp(&n.lit)
		return ok && decide(n.op, c)
	}
}

// matchCIDR는 저장된 IP가 대역 안인지 본다(README §3.50·3.51). netip.Addr는 값 타입이라 레코드마다 할당하지 않는다.
//
// 3.51: 체계가 같아야 맞는다 — 16바이트 값은 IPv4-mapped여도 IPv6로 두고(AddrFrom16은 Unmap하지 않는다), netip.Prefix.Contains는
// 체계가 다르면 거짓이다. ne는 "값이 있고 대역 밖"(3.50)이므로 체계가 달라 안에 들 수 없는 값도 참이다.
func matchCIDR(n *node, stored []byte) bool {
	var addr netip.Addr
	if len(stored) == 4 {
		addr = netip.AddrFrom4([4]byte(stored))
	} else {
		addr = netip.AddrFrom16([16]byte(stored))
	}
	switch n.op {
	case opIn:
		for i := range n.lits {
			if n.lits[i].cidr.Contains(addr) {
				return true
			}
		}
		return false
	case opEq:
		return n.lit.cidr.Contains(addr)
	case opNe:
		return !n.lit.cidr.Contains(addr)
	}
	return false
}
