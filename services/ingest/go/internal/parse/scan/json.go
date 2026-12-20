package scan

// JSON 본문: 한 줄에 객체 하나(RFC 8259). 잎(문자열·숫자·true·false)마다 점으로 이은 경로 이름의 칸이 된다.
// 배열 원소는 번호 경로(a.0.b) 또는 건너뛴다. null은 값 없음이다.
//
// 재귀하지 않는다. 깊이 스택(jsonFrame)을 MaxDepth까지만 쌓고 넘으면 nesting_too_deep으로 거절한다 —
// 입력이 호출 깊이를 정하게 두지 않는다(docs/coding-rules.md §3.1 역직렬화 폭탄). 문법은 엄격하다: 끝의 쓰레기,
// 뒤따르는 쉼표, 문자열 안의 날 제어문자, 잘못된 이스케이프·서로게이트는 syntax_invalid다.

import (
	"unicode/utf8"

	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
)

type jsonFrame struct {
	array   bool
	skip    bool // 건너뛰는 배열 안이다. 문법만 검사하고 칸을 내지 않는다
	pathLen int  // 이 컨테이너의 경로 길이(자식 이름의 앞부분)
	index   int  // 배열의 다음 원소 번호
}

// JSON 상태 기계의 상태.
const (
	jsKeyOrClose  = iota // '{' 직후: 키 또는 '}'
	jsKey                // ',' 뒤(객체): 키
	jsElemOrClose        // '[' 직후: 값 또는 ']'
	jsElem               // ',' 뒤(배열): 값
	jsValue              // 값
	jsAfter              // 값 뒤: ',' 또는 닫는 괄호
)

func isJSONSpace(b byte) bool { return b == ' ' || b == '\t' || b == '\r' || b == '\n' }

func (s *Scanner) json(line []byte, sp *Spec) (schemagen.RejectReason, bool) {
	n := len(line)
	p := s.BodyStart
	for p < n && isJSONSpace(line[p]) {
		p++
	}
	if p >= n || line[p] != '{' {
		return schemagen.RejectSyntaxInvalid, false
	}
	s.stack = append(s.stack[:0], jsonFrame{})
	s.path = s.path[:0]
	p++
	state := jsKeyOrClose
	for len(s.stack) > 0 {
		for p < n && isJSONSpace(line[p]) {
			p++
		}
		if p >= n {
			return schemagen.RejectSyntaxInvalid, false // 잘린 줄
		}
		top := &s.stack[len(s.stack)-1]
		switch state {
		case jsKeyOrClose, jsKey:
			if state == jsKeyOrClose && line[p] == '}' {
				s.stack = s.stack[:len(s.stack)-1]
				p++
				state = jsAfter
				continue
			}
			next, reason, ok := s.jsonKey(line, p, top)
			if !ok {
				return reason, false
			}
			p = next
			state = jsValue
		case jsElemOrClose, jsElem:
			if state == jsElemOrClose && line[p] == ']' {
				s.stack = s.stack[:len(s.stack)-1]
				p++
				state = jsAfter
				continue
			}
			if !top.skip {
				s.path = s.path[:top.pathLen]
				if top.pathLen > 0 {
					s.path = append(s.path, '.')
				}
				s.path = appendDecimal(s.path, top.index)
				if len(s.path) > MaxNameBytes {
					return schemagen.RejectFieldTooLong, false
				}
			}
			top.index++
			state = jsValue
		case jsValue:
			next, reason, ok := s.jsonValue(line, p, top, sp)
			if !ok {
				return reason, false
			}
			switch line[p] {
			case '{':
				state = jsKeyOrClose
			case '[':
				state = jsElemOrClose
			default:
				state = jsAfter
			}
			p = next
		case jsAfter:
			switch {
			case line[p] == ',':
				p++
				if top.array {
					state = jsElem
				} else {
					state = jsKey
				}
			case line[p] == '}' && !top.array, line[p] == ']' && top.array:
				s.stack = s.stack[:len(s.stack)-1]
				p++
			default:
				return schemagen.RejectSyntaxInvalid, false
			}
		}
	}
	for p < n && isJSONSpace(line[p]) {
		p++
	}
	if p != n {
		return schemagen.RejectSyntaxInvalid, false // 객체 뒤의 쓰레기
	}
	if s.fields < sp.MinFields {
		return schemagen.RejectTooFewFields, false
	}
	return 0, true
}

// jsonKey는 키 문자열과 ':'를 읽고, 건너뛰는 배열 밖이면 경로를 '<부모>.<키>'로 맞춘다.
func (s *Scanner) jsonKey(line []byte, p int, top *jsonFrame) (int, schemagen.RejectReason, bool) {
	n := len(line)
	if line[p] != '"' {
		return 0, schemagen.RejectSyntaxInvalid, false
	}
	q, escaped, ok := jsonStringEnd(line, p)
	if !ok {
		return 0, schemagen.RejectSyntaxInvalid, false
	}
	if !top.skip {
		s.path = s.path[:top.pathLen]
		if top.pathLen > 0 {
			s.path = append(s.path, '.')
		}
		if q-p-1 > MaxNameBytes {
			return 0, schemagen.RejectFieldTooLong, false
		}
		if escaped {
			// 이름의 제어문자는 지우기만 한다. Sanitized는 값에서 지운 수다.
			s.path, _, ok = decodeJSONString(s.path, line, p+1, q)
			if !ok {
				return 0, schemagen.RejectSyntaxInvalid, false
			}
		} else {
			s.path = append(s.path, line[p+1:q]...)
		}
		if len(s.path) > MaxNameBytes {
			return 0, schemagen.RejectFieldTooLong, false
		}
	}
	p = q + 1
	for p < n && isJSONSpace(line[p]) {
		p++
	}
	if p >= n || line[p] != ':' {
		return 0, schemagen.RejectSyntaxInvalid, false
	}
	return p + 1, 0, true
}

// jsonValue는 line[p]의 값 하나를 읽는다. 컨테이너면 스택에 쌓고 여는 괄호 다음 위치를, 잎이면 값 다음 위치를 돌려준다.
func (s *Scanner) jsonValue(line []byte, p int, top *jsonFrame, sp *Spec) (int, schemagen.RejectReason, bool) {
	skip := top.skip
	switch c := line[p]; c {
	case '{', '[':
		if len(s.stack) >= sp.MaxDepth {
			return 0, schemagen.RejectNestingTooDeep, false
		}
		array := c == '['
		s.stack = append(s.stack, jsonFrame{array: array, skip: skip || (array && sp.ArraysSkip), pathLen: len(s.path)})
		return p + 1, 0, true
	case '"':
		q, escaped, ok := jsonStringEnd(line, p)
		if !ok {
			return 0, schemagen.RejectSyntaxInvalid, false
		}
		if q-p-1 > sp.Limits.MaxFieldBytes {
			return 0, schemagen.RejectFieldTooLong, false
		}
		if skip {
			return q + 1, 0, true
		}
		val := spanOf(p+1, q)
		if escaped {
			start := s.workPos()
			var dropped int
			s.work, dropped, ok = decodeJSONString(s.work, line, p+1, q)
			if !ok {
				return 0, schemagen.RejectSyntaxInvalid, false
			}
			s.Sanitized += dropped
			val = Span{start, s.workPos()}
		}
		return s.jsonLeaf(q+1, val, sp)
	case 't', 'f', 'n':
		end := jsonLiteralEnd(line, p)
		if end < 0 {
			return 0, schemagen.RejectSyntaxInvalid, false
		}
		if skip || c == 'n' {
			return end, 0, true // null은 값 없음이다
		}
		return s.jsonLeaf(end, spanOf(p, end), sp)
	default:
		end := jsonNumberEnd(line, p)
		if end < 0 {
			return 0, schemagen.RejectSyntaxInvalid, false
		}
		if end-p > sp.Limits.MaxFieldBytes {
			return 0, schemagen.RejectFieldTooLong, false
		}
		if skip {
			return end, 0, true
		}
		return s.jsonLeaf(end, spanOf(p, end), sp)
	}
}

// jsonLeaf는 지금 경로를 이름으로 잎 칸 하나를 내고 next를 그대로 돌려준다. 칸 상한을 넘으면 too_many_fields.
func (s *Scanner) jsonLeaf(next int, val Span, sp *Spec) (int, schemagen.RejectReason, bool) {
	start := s.workPos()
	s.work = append(s.work, s.path...)
	if !s.addDynamic(Span{start, s.workPos()}, val, sp) {
		return 0, schemagen.RejectTooManyFields, false
	}
	return next, 0, true
}

// jsonStringEnd는 line[p]의 '"'로 시작한 문자열의 닫는 '"' 위치를 찾는다. 이스케이프 모양과 날 제어문자를 검사한다.
func jsonStringEnd(line []byte, p int) (q int, escaped, ok bool) {
	n := len(line)
	for i := p + 1; i < n; {
		c := line[i]
		switch {
		case c == '"':
			return i, escaped, true
		case c < 0x20:
			return 0, false, false
		case c == '\\':
			escaped = true
			if i+1 >= n {
				return 0, false, false
			}
			switch line[i+1] {
			case '"', '\\', '/', 'b', 'f', 'n', 'r', 't':
				i += 2
			case 'u':
				if i+6 > n {
					return 0, false, false
				}
				if _, ok := hex4(line[i+2 : i+6]); !ok {
					return 0, false, false
				}
				i += 6
			default:
				return 0, false, false
			}
		default:
			i++
		}
	}
	return 0, false, false
}

func hex4(b []byte) (rune, bool) {
	var r rune
	for _, c := range b {
		v, ok := hexVal(c)
		if !ok {
			return 0, false
		}
		r = r<<4 | rune(v)
	}
	return r, true
}

// decodeJSONString은 jsonStringEnd가 검사한 line[from:to)의 이스케이프를 풀어 dst 뒤에 붙인다. 풀어서 생긴 C0 제어문자
// (\b·\f·\u0000 등, Tab·LF·CR 제외)는 지우고 그 수를 돌려준다(control_char_policy). 짝 없는 서로게이트는 실패다.
func decodeJSONString(dst, line []byte, from, to int) ([]byte, int, bool) {
	dropped := 0
	for i := from; i < to; {
		c := line[i]
		if c != '\\' {
			dst = append(dst, c)
			i++
			continue
		}
		e := line[i+1]
		i += 2
		var r rune
		switch e {
		case '"', '\\', '/':
			r = rune(e)
		case 'b':
			r = '\b'
		case 'f':
			r = '\f'
		case 'n':
			r = '\n'
		case 'r':
			r = '\r'
		case 't':
			r = '\t'
		case 'u':
			r, _ = hex4(line[i : i+4])
			i += 4
			switch {
			case r >= 0xD800 && r <= 0xDBFF:
				if i+6 > to || line[i] != '\\' || line[i+1] != 'u' {
					return dst, dropped, false
				}
				lo, ok := hex4(line[i+2 : i+6])
				if !ok || lo < 0xDC00 || lo > 0xDFFF {
					return dst, dropped, false
				}
				r = 0x10000 + (r-0xD800)<<10 + (lo - 0xDC00)
				i += 6
			case r >= 0xDC00 && r <= 0xDFFF:
				return dst, dropped, false
			}
		}
		if r < 0x20 && controlByte[r] {
			dropped++
			continue
		}
		dst = utf8.AppendRune(dst, r)
	}
	return dst, dropped, true
}

var (
	litTrue  = []byte("true")
	litFalse = []byte("false")
	litNull  = []byte("null")
)

func jsonLiteralEnd(line []byte, p int) int {
	for _, lit := range [...][]byte{litTrue, litFalse, litNull} {
		if hasPrefix(line, p, lit) {
			return p + len(lit)
		}
	}
	return -1
}

// jsonNumberEnd는 RFC 8259 §6의 숫자 모양을 확인하고 끝 위치를 돌려준다. 아니면 -1.
func jsonNumberEnd(line []byte, p int) int {
	n := len(line)
	i := p
	if i < n && line[i] == '-' {
		i++
	}
	switch {
	case i < n && line[i] == '0':
		i++
	case i < n && line[i] >= '1' && line[i] <= '9':
		for i < n && isDigit(line[i]) {
			i++
		}
	default:
		return -1
	}
	if i < n && line[i] == '.' {
		i++
		d := i
		for i < n && isDigit(line[i]) {
			i++
		}
		if i == d {
			return -1
		}
	}
	if i < n && (line[i] == 'e' || line[i] == 'E') {
		i++
		if i < n && (line[i] == '+' || line[i] == '-') {
			i++
		}
		d := i
		for i < n && isDigit(line[i]) {
			i++
		}
		if i == d {
			return -1
		}
	}
	return i
}

func appendDecimal(dst []byte, v int) []byte {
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
	return append(dst, digits[i:]...)
}
