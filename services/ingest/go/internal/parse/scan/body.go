package scan

// 본문: 구분자 분할(CSV, RFC 4180 따옴표), LEEF 1.0·2.0, CEF, key=value. JSON은 json.go.

import (
	"bytes"

	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
)

// delimited는 구분자 1바이트로 가른다. Quote가 있으면 따옴표로 시작하는 칸을 RFC 4180대로 읽는다:
// 칸 안의 구분자는 값이고 '""'는 '"'다. 닫는 따옴표 뒤는 구분자 또는 줄 끝이어야 한다.
// 줄 프레이밍(줄바꿈)은 수신기가 이미 했으므로 따옴표 안의 줄바꿈은 오지 않는다.
func (s *Scanner) delimited(line []byte, sp *Spec) (schemagen.RejectReason, bool) {
	n := len(line)
	start := s.BodyStart
	// 검사 순서(칸 길이 → 칸 수)는 기존 구현·기준 ReferenceParser와 같다.
	for {
		if sp.Quote != 0 && start < n && line[start] == sp.Quote {
			v, next, reason, ok := s.quotedCell(line, start, sp)
			if !ok {
				return reason, false
			}
			if len(s.Pos) >= sp.Limits.MaxFields {
				return schemagen.RejectTooManyFields, false
			}
			s.Pos = append(s.Pos, v)
			if next >= n {
				break
			}
			start = next + 1
			continue
		}
		i := bytes.IndexByte(line[start:], sp.Delimiter)
		end := n
		if i >= 0 {
			end = start + i
		}
		if end-start > sp.Limits.MaxFieldBytes {
			return schemagen.RejectFieldTooLong, false
		}
		if len(s.Pos) >= sp.Limits.MaxFields {
			return schemagen.RejectTooManyFields, false
		}
		s.Pos = append(s.Pos, spanOf(start, end))
		if i < 0 {
			break
		}
		start = end + 1
	}
	if len(s.Pos) < sp.MinFields {
		return schemagen.RejectTooFewFields, false
	}
	return 0, true
}

// quotedCell은 line[start]의 여는 따옴표부터 칸 하나를 읽는다. 값과 칸 다음 위치(구분자 또는 줄 끝)를 돌려준다.
func (s *Scanner) quotedCell(line []byte, start int, sp *Spec) (Span, int, schemagen.RejectReason, bool) {
	n := len(line)
	q := sp.Quote
	i := start + 1
	escaped := false
	for {
		if i >= n {
			return Absent, 0, schemagen.RejectSyntaxInvalid, false // 닫히지 않은 따옴표(잘린 줄)
		}
		if line[i] == q {
			if i+1 < n && line[i+1] == q {
				escaped = true
				i += 2
				continue
			}
			break
		}
		i++
	}
	if i-start-1 > sp.Limits.MaxFieldBytes {
		return Absent, 0, schemagen.RejectFieldTooLong, false
	}
	next := i + 1
	if next < n && line[next] != sp.Delimiter {
		return Absent, 0, schemagen.RejectSyntaxInvalid, false // 닫는 따옴표 뒤의 쓰레기
	}
	if !escaped {
		return spanOf(start+1, i), next, 0, true
	}
	v0 := s.workPos()
	for j := start + 1; j < i; j++ {
		s.work = append(s.work, line[j])
		if line[j] == q {
			j++ // '""'의 두 번째
		}
	}
	return Span{v0, s.workPos()}, next, 0, true
}

// leef는 LEEF 1.0·2.0을 읽는다.
//
//	LEEF:1.0|Vendor|Product|Version|EventID|속성…
//	LEEF:2.0|Vendor|Product|Version|EventID|DelimiterChar|속성…
//
// 버전은 첫 헤더 칸으로 고른다. 1.x면 속성 구분자 칸(PairSepHeader, 정의의 마지막 헤더 칸)이 없다. 2.0의 구분자
// 칸은 글자 하나 또는 16진('x09'·'0x09')이고, 비었으면 정의의 기본값이다. 2.0인데 구분자 칸을 생략한 줄은
// 그 자리 토막이 '='를 품거나 4바이트보다 길면 속성으로 본다.
//
// 검사 순서는 기존 구현(기준 ReferenceParser)과 같다: 헤더 칸 수 → 'LEEF:' 표지.
func (s *Scanner) leef(line []byte, sp *Spec) (schemagen.RejectReason, bool) {
	n := len(line)
	p := s.BodyStart
	want := sp.HeaderCount
	count := 0
	pairSep := sp.PairSep
	for count < want {
		i := bytes.IndexByte(line[p:], sp.HeaderSep)
		if count == sp.PairSepHeader {
			if i < 0 || i > 4 || bytes.IndexByte(line[p:p+i], sp.KVSep) >= 0 {
				break // 2.0인데 구분자 칸이 없다. 여기부터 속성이다
			}
			if d, ok := leefDelimiter(line[p : p+i]); ok {
				pairSep = d
			}
		}
		if i < 0 {
			p = n // 헤더가 끝나지 않았다. 속성은 없다
			break
		}
		s.addStatic(NumEnvelope+count, spanOf(p, p+i))
		count++
		p += i + 1
		if count == 1 && sp.PairSepHeader >= 0 && isLEEF1(line[s.BodyStart:p-1]) {
			want = sp.PairSepHeader // 1.0: 구분자 칸이 없다(정의상 마지막 칸이다)
		}
	}
	if count < sp.MinFields {
		return schemagen.RejectTooFewFields, false
	}
	if !hasPrefix(line, s.BodyStart, leefMagic) {
		return schemagen.RejectFramingInvalid, false
	}
	return s.pairs(line, p, pairSep, sp.KVSep, sp)
}

// isLEEF1은 첫 헤더 칸이 'LEEF:1'로 시작하는가다(1.0).
func isLEEF1(tok []byte) bool {
	return len(tok) >= 6 && bytes.HasPrefix(tok, leefMagic) && tok[5] == '1'
}

// leefDelimiter는 LEEF 2.0 헤더의 구분자 표기를 바이트로 바꾼다: 글자 하나, 'x09'·'X09', '0x09'·'0X09'.
func leefDelimiter(tok []byte) (byte, bool) {
	switch len(tok) {
	case 1:
		return tok[0], true
	case 3:
		if tok[0] == 'x' || tok[0] == 'X' {
			return hexByte(tok[1], tok[2])
		}
	case 4:
		if tok[0] == '0' && (tok[1] == 'x' || tok[1] == 'X') {
			return hexByte(tok[2], tok[3])
		}
	}
	return 0, false
}

func hexByte(hi, lo byte) (byte, bool) {
	h, ok1 := hexVal(hi)
	l, ok2 := hexVal(lo)
	return h<<4 | l, ok1 && ok2
}

func hexVal(c byte) (byte, bool) {
	switch {
	case c >= '0' && c <= '9':
		return c - '0', true
	case c >= 'a' && c <= 'f':
		return c - 'a' + 10, true
	case c >= 'A' && c <= 'F':
		return c - 'A' + 10, true
	}
	return 0, false
}

// pairs는 LEEF 속성을 읽는다: pairSep으로 가르고 각 토막에서 첫 kvSep 한 번만 가른다(값에 '='가 더 있어도
// 쪼개지 않는다). 빈 토막도 칸 상한에 센다(기존 동작). '='가 없거나 키가 빈 토막은 Malformed.
func (s *Scanner) pairs(line []byte, start int, pairSep, kvSep byte, sp *Spec) (schemagen.RejectReason, bool) {
	n := len(line)
	if start >= n {
		return 0, true
	}
	for {
		i := bytes.IndexByte(line[start:], pairSep)
		end := n
		if i >= 0 {
			end = start + i
		}
		if end-start > sp.Limits.MaxFieldBytes {
			return schemagen.RejectFieldTooLong, false
		}
		s.fields++
		if s.fields > sp.Limits.MaxFields {
			return schemagen.RejectTooManyFields, false
		}
		if end > start {
			eq := bytes.IndexByte(line[start:end], kvSep)
			if eq <= 0 {
				s.Malformed = true
			} else {
				s.Named = append(s.Named, Named{Static: -1, Key: spanOf(start, start+eq), Val: spanOf(start+eq+1, end)})
			}
		}
		if i < 0 {
			break
		}
		start = end + 1
	}
	return 0, true
}

// cef는 CEF를 읽는다(ArcSight CEF 문서의 모양).
//
//	CEF:Version|Device Vendor|Device Product|Device Version|Signature ID|Name|Severity|Extension
//
// 헤더 칸의 '\|'·'\\'를 푼다. 7번째 칸(Severity) 뒤에 '|'가 없으면 확장이 없는 줄로 본다. 검사 순서는 LEEF와 같다:
// 헤더 칸 수 → 'CEF:' 표지.
func (s *Scanner) cef(line []byte, sp *Spec) (schemagen.RejectReason, bool) {
	n := len(line)
	p := s.BodyStart
	count := 0
	for count < sp.HeaderCount {
		i := p
		escaped := false
		for i < n && line[i] != '|' {
			if line[i] == '\\' && i+1 < n {
				escaped = true
				i++
			}
			i++
		}
		if i >= n && (count != sp.HeaderCount-1 || i <= p) {
			p = n
			break
		}
		if i-p > sp.Limits.MaxFieldBytes {
			return schemagen.RejectFieldTooLong, false
		}
		v := spanOf(p, i)
		if escaped {
			v = s.unescapeCEFHeader(line, p, i)
		}
		s.addStatic(NumEnvelope+count, v)
		count++
		p = i + 1
	}
	if count < sp.MinFields {
		return schemagen.RejectTooFewFields, false
	}
	if !hasPrefix(line, s.BodyStart, cefMagic) {
		return schemagen.RejectFramingInvalid, false
	}
	if p >= n {
		return 0, true
	}
	return s.cefExtension(line, p, sp)
}

func (s *Scanner) unescapeCEFHeader(line []byte, from, to int) Span {
	start := s.workPos()
	for i := from; i < to; i++ {
		c := line[i]
		if c == '\\' && i+1 < to && (line[i+1] == '|' || line[i+1] == '\\') {
			i++
			c = line[i]
		}
		s.work = append(s.work, c)
	}
	return Span{start, s.workPos()}
}

// isCEFKeyChar는 CEF 확장 키 글자다. 표준 키는 영숫자이고, 장비가 붙이는 사용자 키에 '_'·'.'·'-'가 흔하다.
func isCEFKeyChar(b byte) bool {
	return b >= 'a' && b <= 'z' || b >= 'A' && b <= 'Z' || isDigit(b) || b == '_' || b == '.' || b == '-'
}

// cefExtension은 확장 'key=value key=value…'을 읽는다. 값에는 공백이 들어갈 수 있고, 값은 **다음 ' key='가 시작하는
// 곳**에서 끝난다: 값을 읽다가 이스케이프되지 않은 '='를 만나면, 그 앞의 마지막 공백 뒤 토막이 키 글자로만 되어 있을 때
// 그 공백이 경계다. 아니면 '='도 값이다(규격 위반이지만 URL 질의처럼 흔하다). 값 끝의 공백은 지운다.
// 이스케이프: '\='→'=', '\\'→'\', '\n'→LF, '\r'→CR. 그 밖의 '\x'는 그대로 둔다(윈도 경로).
func (s *Scanner) cefExtension(line []byte, p int, sp *Spec) (schemagen.RejectReason, bool) {
	n := len(line)
	for p < n && line[p] == ' ' {
		p++
	}
	for p < n {
		k0 := p
		for p < n && isCEFKeyChar(line[p]) {
			p++
		}
		if p >= n || line[p] != '=' || p == k0 || p-k0 > MaxNameBytes {
			s.Malformed = true // 키 모양이 아니다. 나머지는 raw에만 남는다
			return 0, true
		}
		key := spanOf(k0, p)
		p++
		v0 := p
		end, next, escaped := cefValueEnd(line, v0)
		for end > v0 && line[end-1] == ' ' {
			end--
		}
		if end-v0 > sp.Limits.MaxFieldBytes {
			return schemagen.RejectFieldTooLong, false
		}
		val := spanOf(v0, end)
		if escaped {
			val = s.unescapeCEFValue(line, v0, end)
		}
		if !s.addDynamic(key, val, sp) {
			return schemagen.RejectTooManyFields, false
		}
		p = next
	}
	return 0, true
}

// cefValueEnd는 v0에서 시작한 값의 끝(뒤 공백 포함)과 다음 키 위치를 돌려준다. 다음 키가 없으면 둘 다 줄 끝이다.
func cefValueEnd(line []byte, v0 int) (end, next int, escaped bool) {
	n := len(line)
	cand := -1     // 마지막 공백 다음 위치(다음 키 후보 시작)
	keyOK := false // cand부터 지금까지가 키 글자뿐인가
	for i := v0; i < n; i++ {
		c := line[i]
		switch c {
		case '\\':
			escaped = true
			keyOK = false
			if i+1 < n {
				i++
			}
		case ' ':
			cand = i + 1
			keyOK = true
		case '=':
			if cand >= 0 && keyOK && i > cand && i-cand <= MaxNameBytes {
				return cand - 1, cand, escaped
			}
			keyOK = false
		default:
			if !isCEFKeyChar(c) {
				keyOK = false
			}
		}
	}
	return n, n, escaped
}

func (s *Scanner) unescapeCEFValue(line []byte, from, to int) Span {
	start := s.workPos()
	for i := from; i < to; i++ {
		c := line[i]
		if c == '\\' && i+1 < to {
			switch line[i+1] {
			case '=', '\\':
				c = line[i+1]
				i++
			case 'n':
				c = '\n'
				i++
			case 'r':
				c = '\r'
				i++
			}
		}
		s.work = append(s.work, c)
	}
	return Span{start, s.workPos()}
}

// kv는 key=value 나열을 읽는다. 쌍은 PairSep으로 가르고(연속 구분자는 빈 쌍이라 건너뛴다), 키는 첫 KVSep 앞이며 앞뒤
// 공백·Tab을 지운다. 값이 따옴표(Quote1·Quote2)로 시작하면 짝이 되는 따옴표까지가 값이고(백슬래시 이스케이프는
// Backslash일 때 백슬래시 뒤의 백슬래시·큰따옴표·작은따옴표만 푼다), 닫는 따옴표 뒤는 공백 다음 PairSep 또는 줄 끝이어야 한다. 맨값은 PairSep까지다
// (PairSep이 공백이 아니면 앞뒤 공백을 지운다). '='가 없는 토막과 빈 키는 Malformed.
func (s *Scanner) kv(line []byte, sp *Spec) (schemagen.RejectReason, bool) {
	n := len(line)
	p := s.BodyStart
	for {
		for p < n && (line[p] == sp.PairSep || line[p] == ' ' || line[p] == '\t') {
			p++
		}
		if p >= n {
			break
		}
		k0 := p
		for p < n && line[p] != sp.KVSep && line[p] != sp.PairSep {
			p++
		}
		if p >= n || line[p] != sp.KVSep {
			s.Malformed = true // '='가 없는 토막
			continue
		}
		k1 := p
		for k1 > k0 && (line[k1-1] == ' ' || line[k1-1] == '\t') {
			k1--
		}
		p++
		if k1-k0 > MaxNameBytes {
			return schemagen.RejectFieldTooLong, false
		}
		var val Span
		var reason schemagen.RejectReason
		var ok bool
		if p < n && sp.Quote1 != 0 && (line[p] == sp.Quote1 || line[p] == sp.Quote2) {
			val, p, reason, ok = s.quotedValue(line, p, sp)
			if !ok {
				return reason, false
			}
		} else {
			v0 := p
			for p < n && line[p] != sp.PairSep {
				p++
			}
			end := p
			if sp.PairSep != ' ' && sp.PairSep != '\t' {
				// 'a = 1, b = 2'처럼 구분자 둘레에 공백을 두는 장비가 있다. 공백이 구분자가 아니면 값 앞뒤 공백은 값이 아니다.
				for v0 < end && (line[v0] == ' ' || line[v0] == '\t') {
					v0++
				}
				for end > v0 && (line[end-1] == ' ' || line[end-1] == '\t') {
					end--
				}
			}
			if end-v0 > sp.Limits.MaxFieldBytes {
				return schemagen.RejectFieldTooLong, false
			}
			val = spanOf(v0, end)
		}
		if k1 == k0 {
			s.Malformed = true // 빈 키
			continue
		}
		if !s.addDynamic(spanOf(k0, k1), val, sp) {
			return schemagen.RejectTooManyFields, false
		}
	}
	if s.fields < sp.MinFields {
		return schemagen.RejectTooFewFields, false
	}
	return 0, true
}

// quotedValue는 line[p]의 여는 따옴표부터 값을 읽는다. 값과 다음 쌍을 찾을 위치를 돌려준다.
func (s *Scanner) quotedValue(line []byte, p int, sp *Spec) (Span, int, schemagen.RejectReason, bool) {
	n := len(line)
	q := line[p]
	i := p + 1
	escaped := false
	for i < n && line[i] != q {
		if sp.Backslash && line[i] == '\\' && i+1 < n {
			escaped = true
			i++
		}
		i++
	}
	if i >= n {
		return Absent, 0, schemagen.RejectSyntaxInvalid, false // 닫히지 않은 따옴표
	}
	if i-p-1 > sp.Limits.MaxFieldBytes {
		return Absent, 0, schemagen.RejectFieldTooLong, false
	}
	v := spanOf(p+1, i)
	if escaped {
		v = s.unescapeKV(line, p+1, i)
	}
	j := i + 1
	if j < n && line[j] != sp.PairSep {
		if line[j] != ' ' && line[j] != '\t' {
			return Absent, 0, schemagen.RejectSyntaxInvalid, false // 닫는 따옴표 바로 뒤의 쓰레기
		}
		for j < n && (line[j] == ' ' || line[j] == '\t') {
			j++
		}
		// 쌍 구분자가 공백이면 지나온 공백이 곧 구분자다.
		if j < n && line[j] != sp.PairSep && sp.PairSep != ' ' && sp.PairSep != '\t' {
			return Absent, 0, schemagen.RejectSyntaxInvalid, false
		}
	}
	return v, j, 0, true
}

func (s *Scanner) unescapeKV(line []byte, from, to int) Span {
	start := s.workPos()
	for i := from; i < to; i++ {
		c := line[i]
		if c == '\\' && i+1 < to && (line[i+1] == '\\' || line[i+1] == '"' || line[i+1] == '\'') {
			i++
			c = line[i]
		}
		s.work = append(s.work, c)
	}
	return Span{start, s.workPos()}
}
