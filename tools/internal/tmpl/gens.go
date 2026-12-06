package tmpl

import (
	"encoding/json"
	"fmt"
	"math"
	"strconv"
	"time"
)

// 생성기 기본값 (spec의 default와 같다).
const (
	defaultIPCardinality = 1000
	defaultSeqStride     = 1_000_000_000
	defaultFloatDecimals = 2
	maxZipfRange         = MaxCardinality // Zipf 정수 범위는 누적표를 만들므로 상한을 둔다
	maxIntSpan           = int64(1) << 62 // max-min이 넘치지 않게
)

// buildField는 필드 i의 생성 함수를 만든다.
func (b *builder) buildField(i int) cfield {
	f := &b.t.Fields[i]
	path := fmt.Sprintf("fields[%d].generator", i)
	cf := cfield{name: f.Name}
	vt := f.ValueType
	if vt == "" {
		vt = ValueString
	}
	switch vt {
	case ValueString, ValueNumber, ValueBoolean:
	default:
		b.fail(fmt.Sprintf("fields[%d].value_type", i), "값 표시 %q를 모른다 (string, number, boolean)", vt)
	}
	switch b.t.Format.Kind {
	case FormatKV:
		cf.key = append([]byte(f.Name), b.enc.kvSep)
	case FormatLEEF:
		cf.key = append([]byte(f.Name), '=')
	case FormatJSON:
		cf.key = append(append(append([]byte{'"'}, jsonEscape(f.Name)...), '"'), ':')
		cf.quoteWrap = vt == ValueString
	}
	g := &f.Generator
	if g.variant() == nil {
		b.fail(path, "생성기가 비어 있다")
		cf.gen = func(dst []byte, _ *evctx) []byte { return dst }
		return cf
	}
	gen, empty := b.compileGen(i, path, g)
	if gen == nil {
		gen = func(dst []byte, _ *evctx) []byte { return dst }
	}
	cf.gen, cf.alwaysEmpty = gen, empty
	return cf
}

// compileGen은 생성기 하나를 appendFn으로 바꾼다. 두 번째 값은 "항상 빈 값"이다.
func (b *builder) compileGen(i int, path string, g *Generator) (appendFn, bool) {
	gi := -1
	if name := g.group(); name != "" {
		if v, ok := b.groupIdx[name]; ok {
			gi = v
		}
	}
	switch g.Kind {
	case KindFixed:
		if len(g.Fixed.Value) > MaxStringBytes {
			b.fail(path+".value", "고정값은 %d바이트까지다", MaxStringBytes)
		}
		v := b.enc.value(g.Fixed.Value)
		return func(dst []byte, _ *evctx) []byte { return append(dst, v...) }, len(v) == 0
	case KindEnum:
		return b.genEnum(path, g.Enum, gi), false
	case KindIntRange:
		return b.genIntRange(path, g.IntRange), false
	case KindFloatRange:
		return b.genFloatRange(path, g.FloatRange), false
	case KindSequence:
		return b.genSequence(path, g.Sequence), false
	case KindIP:
		return b.genIP(path, g.IP, gi), false
	case KindPort:
		return b.genPort(path, g.Port), false
	case KindTimestamp:
		return b.genTimestamp(path, g.Timestamp), false
	case KindUUID:
		return genUUID(g.UUID.Upper), false
	case KindPattern:
		return b.genPattern(path, g.Pattern, gi), false
	case KindCharset:
		return b.genCharset(path, g.Charset, gi), false
	case KindDictionary:
		return b.genDictionary(path, g.Dictionary), false
	case KindRef:
		return b.genRef(i, path, g.Ref), false
	}
	b.fail(path+".kind", "생성기 종류 %q를 모른다", g.Kind)
	return nil, false
}

// pooled는 미리 만든 값 풀에서 고르는 생성 함수다. gi >= 0이면 무리 색인을 쓴다.
func pooled(values [][]byte, pk picker, gi int) appendFn {
	if gi >= 0 {
		n := len(values)
		return func(dst []byte, c *evctx) []byte { return append(dst, values[c.gidx[gi]%n]...) }
	}
	if len(values) == 1 {
		v := values[0]
		return func(dst []byte, _ *evctx) []byte { return append(dst, v...) }
	}
	return func(dst []byte, c *evctx) []byte { return append(dst, values[pk.pick(c.rng)]...) }
}

func (b *builder) genEnum(path string, g *GenEnum, gi int) appendFn {
	if len(g.Values) == 0 || len(g.Values) > MaxEnumValues {
		b.fail(path+".values", "값은 1~%d개다", MaxEnumValues)
		return nil
	}
	values := make([][]byte, len(g.Values))
	weights := make([]float64, len(g.Values))
	for k, v := range g.Values {
		if v.Weight <= 0 || math.IsNaN(v.Weight) || math.IsInf(v.Weight, 0) {
			b.fail(fmt.Sprintf("%s.values[%d].weight", path, k), "비율은 0보다 큰 수다")
			return nil
		}
		if len(v.Value) > MaxStringBytes {
			b.fail(fmt.Sprintf("%s.values[%d].value", path, k), "값은 %d바이트까지다", MaxStringBytes)
			return nil
		}
		values[k], weights[k] = b.enc.value(v.Value), v.Weight
	}
	pk := weightedPicker(weights)
	if gi < 0 {
		return pooled(values, pk, -1)
	}
	// 무리 안의 목록: 색인 i마다 값 하나를 비율대로 미리 붙여 둔다. 출발지 IP 하나의 국가가
	// 이벤트마다 바뀌지 않게 하려는 것이다(원본 gen의 srcCC).
	card := b.groupDefs[gi].card
	r := b.poolRand("enum-group", b.groupDefs[gi].name, fmt.Sprint(g.Values))
	table := make([][]byte, card)
	for k := range table {
		table[k] = values[pk.pick(r)]
	}
	return pooled(table, picker{}, gi)
}

func (b *builder) genIntRange(path string, g *GenIntRange) appendFn {
	if g.Max < g.Min {
		b.fail(path+".max", "max(%d)가 min(%d)보다 작다", g.Max, g.Min)
		return nil
	}
	if span := g.Max - g.Min; span < 0 || span >= maxIntSpan {
		b.fail(path, "범위가 너무 넓다(max − min < 2^62)")
		return nil
	}
	min := g.Min
	span := uint64(g.Max-g.Min) + 1
	if g.Distribution == DistZipf {
		if span > maxZipfRange {
			b.fail(path, "Zipf 범위는 %d개까지다(누적표를 만든다)", maxZipfRange)
			return nil
		}
		pk := zipfPicker(int(span), zipfOr(g.ZipfS))
		return func(dst []byte, c *evctx) []byte { return strconv.AppendInt(dst, min+int64(pk.pick(c.rng)), 10) }
	}
	return func(dst []byte, c *evctx) []byte { return strconv.AppendInt(dst, min+int64(c.rng.Uint64N(span)), 10) }
}

func zipfOr(s float64) float64 {
	if s <= 1 {
		return defaultZipfS
	}
	return s
}

func (b *builder) genFloatRange(path string, g *GenFloatRange) appendFn {
	if math.IsNaN(g.Min) || math.IsNaN(g.Max) || math.IsInf(g.Min, 0) || math.IsInf(g.Max, 0) || g.Max < g.Min {
		b.fail(path, "min ≤ max인 유한한 수여야 한다")
		return nil
	}
	dec := defaultFloatDecimals
	if g.Decimals != nil {
		dec = *g.Decimals
	}
	if dec < 0 || dec > 9 {
		b.fail(path+".decimals", "소수 자릿수는 0~9다")
		return nil
	}
	min, width := g.Min, g.Max-g.Min
	return func(dst []byte, c *evctx) []byte {
		return strconv.AppendFloat(dst, min+c.rng.Float64()*width, 'f', dec, 64)
	}
}

func (b *builder) genSequence(path string, g *GenSequence) appendFn {
	start, step, stride := int64(1), int64(1), int64(defaultSeqStride)
	if g.Start != nil {
		start = *g.Start
	}
	if g.Step != nil {
		step = *g.Step
	}
	if g.Stride != nil {
		stride = *g.Stride
	}
	if start < 0 || step < 1 || stride < 0 {
		b.fail(path, "start ≥ 0, step ≥ 1, stride ≥ 0이어야 한다")
		return nil
	}
	if g.Pad < 0 || g.Pad > 20 {
		b.fail(path+".pad", "자릿수는 0~20이다")
		return nil
	}
	var wrap int64
	if g.WrapAt != nil {
		wrap = *g.WrapAt
		if wrap < 1 {
			b.fail(path+".wrap_at", "wrap_at은 1 이상이다")
			return nil
		}
	}
	slot := b.p.nState
	b.p.nState++
	pad := g.Pad
	return func(dst []byte, c *evctx) []byte {
		if !c.stInit[slot] {
			// 워커마다 stride만큼 떨어진 곳에서 시작한다(워커 사이 잠금 없이 겹치지 않게).
			c.state[slot] = start + c.worker*stride
			c.stInit[slot] = true
		}
		v := c.state[slot]
		next := v + step
		if wrap > 0 && next > wrap {
			next = start
		}
		c.state[slot] = next
		return appendPadded(dst, v, pad)
	}
}

func (b *builder) genIP(path string, g *GenIP, gi int) appendFn {
	card := intOr(g.Cardinality, defaultIPCardinality)
	if card < 1 || card > MaxCardinality {
		b.fail(path+".cardinality", "카디널리티는 1~%d다", MaxCardinality)
		return nil
	}
	if len(g.CIDR) > 64 {
		b.fail(path+".cidr", "CIDR은 64개까지다")
		return nil
	}
	if g.Distribution != "" && g.Distribution != DistUniform && g.Distribution != DistZipf {
		b.fail(path+".distribution", "분포는 uniform 또는 zipf다")
		return nil
	}
	r := b.poolRand("ip", fmt.Sprint(g.CIDR), strconv.Itoa(card))
	pool, err := buildIPPool(g.CIDR, card, r)
	if err != nil {
		b.fail(path+".cidr", "%v", err)
		return nil
	}
	if gi >= 0 {
		return pooled(pool, picker{}, gi)
	}
	return pooled(pool, distPicker(len(pool), g.Distribution, g.ZipfS), -1)
}

func (b *builder) genPort(path string, g *GenPort) appendFn {
	rmin, rmax := intOr(g.RandomMin, 1024), intOr(g.RandomMax, 65535)
	if rmin < 0 || rmax > 65535 || rmax < rmin {
		b.fail(path, "random_min ≤ random_max, 0~65535여야 한다")
		return nil
	}
	if g.RandomRatio < 0 || g.RandomRatio > 1 {
		b.fail(path+".random_ratio", "비율은 0~1이다")
		return nil
	}
	if len(g.Values) > 1024 {
		b.fail(path+".values", "포트 목록은 1024개까지다")
		return nil
	}
	ratio := g.RandomRatio
	if len(g.Values) == 0 {
		ratio = 1 // 목록이 없으면 전부 범위에서
	}
	values := make([][]byte, len(g.Values))
	weights := make([]float64, len(g.Values))
	for k, v := range g.Values {
		if v.Port < 0 || v.Port > 65535 || v.Weight <= 0 {
			b.fail(fmt.Sprintf("%s.values[%d]", path, k), "포트는 0~65535, 비율은 0보다 크다")
			return nil
		}
		values[k], weights[k] = []byte(strconv.Itoa(v.Port)), v.Weight
	}
	pk := weightedPicker(weights)
	base, span := uint64(rmin), uint64(rmax-rmin+1)
	return func(dst []byte, c *evctx) []byte {
		if ratio >= 1 || c.rng.Float64() < ratio {
			return strconv.AppendUint(dst, base+c.rng.Uint64N(span), 10)
		}
		return append(dst, values[pk.pick(c.rng)]...)
	}
}

func genUUID(upper bool) appendFn {
	digits := "0123456789abcdef"
	if upper {
		digits = "0123456789ABCDEF"
	}
	return func(dst []byte, c *evctx) []byte {
		hi, lo := c.rng.Uint64(), c.rng.Uint64()
		// RFC 9562 §5.4: 버전 4, 변형 10xx.
		hi = (hi &^ (0xf << 12)) | (4 << 12)
		lo = (lo &^ (0x3 << 62)) | (0x2 << 62)
		var raw [16]byte
		for k := 0; k < 8; k++ {
			raw[k] = byte(hi >> (56 - 8*k))
			raw[8+k] = byte(lo >> (56 - 8*k))
		}
		for k, v := range raw {
			if k == 4 || k == 6 || k == 8 || k == 10 {
				dst = append(dst, '-')
			}
			dst = append(dst, digits[v>>4], digits[v&0xf])
		}
		return dst
	}
}

func (b *builder) genDictionary(path string, g *GenDictionary) appendFn {
	d, ok := b.opt.Dicts.Get(g.Name)
	if !ok {
		b.fail(path+".name", "사전 %q가 없다", g.Name)
		return nil
	}
	if len(d.Values) == 0 {
		b.fail(path+".name", "사전 %q가 비어 있다", g.Name)
		return nil
	}
	emitLabel := g.Emit == "label"
	if g.Emit != "" && g.Emit != "code" && g.Emit != "label" {
		b.fail(path+".emit", "emit은 code 또는 label이다")
		return nil
	}
	weightOf := map[string]float64{}
	for k, w := range g.Weights {
		if w.Weight <= 0 {
			b.fail(fmt.Sprintf("%s.weights[%d].weight", path, k), "비율은 0보다 크다")
			return nil
		}
		weightOf[w.Value] = w.Weight
	}
	var values [][]byte
	var weights []float64
	for _, e := range d.Values {
		w := 1.0
		if len(g.Weights) > 0 {
			w = weightOf[e.Code]
			if w == 0 {
				continue // 비율을 준 경우 준 코드만 쓴다
			}
		}
		v := e.Code
		if emitLabel {
			v = e.Label
		}
		values = append(values, b.enc.value(v))
		weights = append(weights, w)
	}
	if len(values) == 0 {
		b.fail(path+".weights", "사전 %q에 있는 코드가 하나도 없다", g.Name)
		return nil
	}
	return pooled(values, weightedPicker(weights), -1)
}

func (b *builder) genRef(i int, path string, g *GenRef) appendFn {
	j, ok := b.names[g.Field]
	if !ok {
		b.fail(path+".field", "필드 %q가 없다", g.Field)
		return nil
	}
	if j >= i {
		b.fail(path+".field", "ref는 앞에 있는 필드만 가리킬 수 있다(%q는 자기 자신이거나 뒤에 있다)", g.Field)
		return nil
	}
	if b.t.Fields[j].Generator.Kind == KindRef {
		// 앞 필드가 다시 ref여도 그 값은 이미 dst에 있으므로 동작은 한다. 다만 사슬을 허용하면
		// 화면에서 원천을 찾기 어렵다. 한 단계만 받는다.
		b.fail(path+".field", "ref가 다시 ref를 가리킬 수 없다")
		return nil
	}
	return func(dst []byte, c *evctx) []byte {
		if c.early[j] {
			return append(dst, c.scratch[c.fstart[j]:c.fend[j]]...)
		}
		return append(dst, dst[c.fstart[j]:c.fend[j]]...)
	}
}

// ---------------------------------------------------------------------------
// pattern·charset

// patOp은 패턴 한 글자다. lit이 0이 아니면 그 글자 조각을 그대로 쓴다.
type patOp struct {
	class byte // '#', '?', '^', '*' 또는 0(글자)
	lit   []byte
}

const (
	charsDigits = "0123456789"
	charsLower  = "abcdefghijklmnopqrstuvwxyz"
	charsUpper  = "ABCDEFGHIJKLMNOPQRSTUVWXYZ"
	charsAlnum  = charsDigits + charsLower + charsUpper
	charsHex    = "0123456789abcdef"
)

func classChars(c byte) string {
	switch c {
	case '#':
		return charsDigits
	case '?':
		return charsLower
	case '^':
		return charsUpper
	default:
		return charsAlnum
	}
}

// compilePattern은 패턴을 글자 조각과 문자 종류의 목록으로 바꾼다. 정규식이 아니다.
func (b *builder) compilePattern(path, pat string) []patOp {
	if pat == "" || len(pat) > MaxPatternLen {
		b.fail(path, "패턴은 1~%d자다", MaxPatternLen)
		return nil
	}
	var ops []patOp
	var lit []byte
	flush := func() {
		if len(lit) > 0 {
			ops = append(ops, patOp{lit: b.enc.clean(string(lit))})
			lit = nil
		}
	}
	for k := 0; k < len(pat); k++ {
		c := pat[k]
		switch c {
		case '\\':
			if k+1 < len(pat) {
				k++
				lit = append(lit, pat[k])
			}
		case '#', '?', '^', '*':
			flush()
			ops = append(ops, patOp{class: c})
		default:
			lit = append(lit, c)
		}
	}
	flush()
	return ops
}

func appendPattern(dst []byte, ops []patOp, c *evctx) []byte {
	for k := range ops {
		op := &ops[k]
		if op.class == 0 {
			dst = append(dst, op.lit...)
			continue
		}
		set := classChars(op.class)
		dst = append(dst, set[c.rng.IntN(len(set))])
	}
	return dst
}

func (b *builder) genPattern(path string, g *GenPattern, gi int) appendFn {
	ops := b.compilePattern(path+".pattern", g.Pattern)
	if ops == nil {
		return nil
	}
	if g.Cardinality == nil {
		return func(dst []byte, c *evctx) []byte { return appendPattern(dst, ops, c) }
	}
	card := *g.Cardinality
	if card < 1 || card > MaxCardinality {
		b.fail(path+".cardinality", "카디널리티는 1~%d다", MaxCardinality)
		return nil
	}
	r := b.poolRand("pattern", g.Pattern, strconv.Itoa(card))
	tmp := &evctx{rng: r}
	pool := make([][]byte, card)
	for k := range pool {
		pool[k] = appendPattern(nil, ops, tmp)
	}
	if gi >= 0 {
		return pooled(pool, picker{}, gi)
	}
	return pooled(pool, distPicker(card, g.Distribution, g.ZipfS), -1)
}

func (b *builder) genCharset(path string, g *GenCharset, gi int) appendFn {
	var set string
	switch g.Charset {
	case "", "alnum":
		set = charsAlnum
	case "alpha":
		set = charsLower + charsUpper
	case "lower":
		set = charsLower
	case "upper":
		set = charsUpper
	case "digits":
		set = charsDigits
	case "hex":
		set = charsHex
	case "custom":
		// 형식을 깨는 글자(구분자, 따옴표, 공백, 제어 문자)는 뺀다. 생성 중에는 이스케이프하지
		// 않으므로 여기서 걸러야 한다.
		var keep []byte
		for k := 0; k < len(g.Chars) && k < 256; k++ {
			if b.enc.safeChar(g.Chars[k]) {
				keep = append(keep, g.Chars[k])
			}
		}
		if len(keep) == 0 {
			b.fail(path+".chars", "이 형식에서 쓸 수 있는 글자가 없다(구분자·따옴표·공백·제어 문자는 뺀다)")
			return nil
		}
		set = string(keep)
	default:
		b.fail(path+".charset", "문자 집합 %q를 모른다", g.Charset)
		return nil
	}
	if g.MinLength < 0 || g.MaxLength > MaxStringBytes || g.MaxLength < g.MinLength {
		b.fail(path, "0 ≤ min_length ≤ max_length ≤ %d여야 한다", MaxStringBytes)
		return nil
	}
	minL, spanL := g.MinLength, g.MaxLength-g.MinLength+1
	gen := func(dst []byte, c *evctx) []byte {
		n := minL
		if spanL > 1 {
			n += c.rng.IntN(spanL)
		}
		for k := 0; k < n; k++ {
			dst = append(dst, set[c.rng.IntN(len(set))])
		}
		return dst
	}
	if g.Cardinality == nil {
		return gen
	}
	card := *g.Cardinality
	if card < 1 || card > MaxCardinality {
		b.fail(path+".cardinality", "카디널리티는 1~%d다", MaxCardinality)
		return nil
	}
	tmp := &evctx{rng: b.poolRand("charset", set, strconv.Itoa(g.MinLength), strconv.Itoa(g.MaxLength), strconv.Itoa(card))}
	pool := make([][]byte, card)
	for k := range pool {
		pool[k] = gen(nil, tmp)
	}
	if gi >= 0 {
		return pooled(pool, picker{}, gi)
	}
	return pooled(pool, distPicker(card, g.Distribution, 0), -1)
}

// ---------------------------------------------------------------------------
// timestamp

// tsOp은 사용자 시각 레이아웃의 조각이다.
type tsOp struct {
	tok byte // 'y','M','d','H','m','s','S' 또는 0(글자)
	lit []byte
}

// compileTimeLayout은 "yyyy-MM-dd HH:mm:ss.SSS" 같은 토큰을 덧붙이기 단계로 바꾼다.
// Go 레이아웃으로 옮기지 않는 이유: 사용자 글자에 Go가 토큰으로 읽는 숫자(1, 2, 06…)가
// 섞이면 뜻이 바뀐다.
func (b *builder) compileTimeLayout(path, pat string) []tsOp {
	if pat == "" || len(pat) > 64 {
		b.fail(path, "레이아웃 패턴은 1~64자다")
		return nil
	}
	tokens := []struct {
		s   string
		tok byte
	}{{"yyyy", 'y'}, {"SSS", 'S'}, {"MM", 'M'}, {"dd", 'd'}, {"HH", 'H'}, {"mm", 'm'}, {"ss", 's'}}
	var ops []tsOp
	var lit []byte
	for k := 0; k < len(pat); {
		matched := false
		for _, t := range tokens {
			if len(pat)-k >= len(t.s) && pat[k:k+len(t.s)] == t.s {
				if len(lit) > 0 {
					ops = append(ops, tsOp{lit: b.enc.clean(string(lit))})
					lit = nil
				}
				ops = append(ops, tsOp{tok: t.tok})
				k += len(t.s)
				matched = true
				break
			}
		}
		if !matched {
			lit = append(lit, pat[k])
			k++
		}
	}
	if len(lit) > 0 {
		ops = append(ops, tsOp{lit: b.enc.clean(string(lit))})
	}
	return ops
}

func appendTimeOps(dst []byte, ops []tsOp, t time.Time) []byte {
	year, month, day := t.Date()
	hour, min, sec := t.Clock()
	for k := range ops {
		switch ops[k].tok {
		case 'y':
			dst = appendPadded(dst, int64(year), 4)
		case 'M':
			dst = appendPadded(dst, int64(month), 2)
		case 'd':
			dst = appendPadded(dst, int64(day), 2)
		case 'H':
			dst = appendPadded(dst, int64(hour), 2)
		case 'm':
			dst = appendPadded(dst, int64(min), 2)
		case 's':
			dst = appendPadded(dst, int64(sec), 2)
		case 'S':
			dst = appendPadded(dst, int64(t.Nanosecond()/1e6), 3)
		default:
			dst = append(dst, ops[k].lit...)
		}
	}
	return dst
}

func (b *builder) genTimestamp(path string, g *GenTimestamp) appendFn {
	if g.UTCOffsetMinutes < -840 || g.UTCOffsetMinutes > 840 {
		b.fail(path+".utc_offset_minutes", "시간대는 -840~840분이다")
		return nil
	}
	if g.JitterMS < 0 || g.JitterMS > 86_400_000 || g.OffsetMS < -86_400_000 || g.OffsetMS > 86_400_000 {
		b.fail(path, "offset_ms·jitter_ms는 하루 안이다")
		return nil
	}
	loc := time.UTC
	if g.UTCOffsetMinutes != 0 {
		loc = time.FixedZone("", g.UTCOffsetMinutes*60)
	}
	offset := time.Duration(g.OffsetMS) * time.Millisecond
	jitter := g.JitterMS * 2
	// 시각 고르기
	var when func(c *evctx) time.Time
	switch g.Source {
	case "", "event":
		when = func(c *evctx) time.Time { return c.time.Add(offset) }
	case "range":
		start, err1 := parseTS(g.Start)
		end, err2 := parseTS(g.End)
		if err1 != nil || err2 != nil || !end.After(start) {
			b.fail(path, "source=range에는 start < end인 RFC 3339 시각이 필요하다")
			return nil
		}
		span := uint64(end.Sub(start))
		when = func(c *evctx) time.Time { return start.Add(time.Duration(c.rng.Uint64N(span))) }
	default:
		b.fail(path+".source", "source는 event 또는 range다")
		return nil
	}
	pick := when
	if jitter > 0 {
		pick = func(c *evctx) time.Time {
			return when(c).Add(time.Duration(c.rng.Int64N(jitter+1)-g.JitterMS) * time.Millisecond)
		}
	}
	switch g.Layout {
	case "rfc3339":
		return func(dst []byte, c *evctx) []byte { return pick(c).In(loc).AppendFormat(dst, time.RFC3339) }
	case "rfc3339_ms":
		return func(dst []byte, c *evctx) []byte {
			return pick(c).In(loc).AppendFormat(dst, "2006-01-02T15:04:05.000Z07:00")
		}
	case "epoch_s":
		return func(dst []byte, c *evctx) []byte { return strconv.AppendInt(dst, pick(c).Unix(), 10) }
	case "epoch_ms":
		return func(dst []byte, c *evctx) []byte { return strconv.AppendInt(dst, pick(c).UnixMilli(), 10) }
	case "custom":
		ops := b.compileTimeLayout(path+".pattern", g.Pattern)
		if ops == nil {
			return nil
		}
		return func(dst []byte, c *evctx) []byte { return appendTimeOps(dst, ops, pick(c).In(loc)) }
	}
	b.fail(path+".layout", "레이아웃 %q를 모른다 (rfc3339, rfc3339_ms, epoch_s, epoch_ms, custom)", g.Layout)
	return nil
}

func parseTS(p *string) (time.Time, error) {
	if p == nil {
		return time.Time{}, fmt.Errorf("없음")
	}
	return time.Parse(time.RFC3339Nano, *p)
}

// Clone은 템플릿의 깊은 복사본이다(JSON 왕복). 저장소·화면이 서로의 값을 고치지 않게.
func (t *Template) Clone() (*Template, error) {
	raw, err := json.Marshal(t)
	if err != nil {
		return nil, err
	}
	var out Template
	if err := json.Unmarshal(raw, &out); err != nil {
		return nil, err
	}
	return &out, nil
}
