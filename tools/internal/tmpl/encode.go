package tmpl

import (
	"strconv"
	"strings"
)

// encoder는 줄 형식에 맞게 **고정 문자열을 시작 때 한 번** 안전하게 바꾼다.
//
// 생성 중에 값마다 구분자를 찾아 이스케이프하면 이벤트마다 바이트를 훑어야 한다. 대신
// 고정값·풀 값·패턴의 글자 조각처럼 미리 아는 문자열을 여기서 바꿔 두고, 생성 중에 만드는
// 값(숫자, IP, 16진, 영숫자)은 원래 어느 형식에도 안전한 글자만 쓴다. 그래서 생성 경로에는
// 이스케이프가 없다 (AGENTS.md §5.6).
type encoder struct {
	kind  string
	delim byte
	quote byte // 0이면 감싸지 않는다
	kvSep byte
}

// replacement는 안전하지 않은 글자를 바꿀 글자다. 원본 gen(sanitizeValue)과 같다.
const replacement = '_'

// unsafe는 형식 안에서 값에 들어가면 줄·필드 경계를 깨는 글자인지 본다.
func (e *encoder) unsafe(c byte) bool {
	if c < 0x20 || c == 0x7f {
		return true // 줄바꿈·제어 문자는 어느 형식에서든 줄을 깬다
	}
	switch e.kind {
	case FormatJSON:
		return c == '"' || c == '\\'
	case FormatKV:
		return c == e.delim || (e.quote != 0 && c == e.quote)
	default: // csv, leef
		return c == e.delim || (e.quote != 0 && c == e.quote)
	}
}

// clean은 값의 **조각**(패턴의 글자, 시각 레이아웃의 글자)을 바꾼다. 감싸지 않는다.
func (e *encoder) clean(s string) []byte {
	if e.kind == FormatJSON {
		return jsonEscape(s)
	}
	out := []byte(s)
	for i, c := range out {
		if e.unsafe(c) {
			out[i] = replacement
		}
	}
	return out
}

// value는 **값 하나 전체**를 바꾼다. 따옴표가 있고 구분자가 들어 있으면 감싼다
// (CSV·key=value), 아니면 바꾼다.
func (e *encoder) value(s string) []byte {
	if e.kind == FormatJSON {
		return jsonEscape(s)
	}
	if e.quote != 0 && (strings.IndexByte(s, e.delim) >= 0 || (e.kind == FormatKV && strings.IndexByte(s, ' ') >= 0)) {
		out := make([]byte, 0, len(s)+2)
		out = append(out, e.quote)
		for i := 0; i < len(s); i++ {
			c := s[i]
			if c < 0x20 || c == 0x7f || c == e.quote {
				c = replacement
			}
			out = append(out, c)
		}
		return append(out, e.quote)
	}
	return e.clean(s)
}

// safeChar는 생성 중에 만드는 글자(문자 집합)가 이 형식에 안전한지 본다.
func (e *encoder) safeChar(c byte) bool {
	if c < 0x21 || c > 0x7e { // 공백도 뺀다: key=value와 syslog에서 경계가 된다
		return false
	}
	return !e.unsafe(c)
}

// jsonEscape는 JSON 문자열 본문(따옴표 제외)으로 바꾼다 (RFC 8259 §7).
func jsonEscape(s string) []byte {
	out := make([]byte, 0, len(s))
	for i := 0; i < len(s); i++ {
		c := s[i]
		switch {
		case c == '"' || c == '\\':
			out = append(out, '\\', c)
		case c == '\n':
			out = append(out, '\\', 'n')
		case c == '\r':
			out = append(out, '\\', 'r')
		case c == '\t':
			out = append(out, '\\', 't')
		case c < 0x20:
			out = append(out, '\\', 'u', '0', '0')
			out = append(out, hexDigit(c>>4), hexDigit(c&0xf))
		default:
			out = append(out, c)
		}
	}
	return out
}

func hexDigit(v byte) byte { return "0123456789abcdef"[v&0xf] }

// headerToken은 syslog 헤더의 HOSTNAME·APP-NAME·MSGID로 쓸 수 있게 바꾼다.
// RFC 5424 §6.2: PRINTUSASCII(33~126), 공백 없음. 비면 NILVALUE("-").
func headerToken(s string, max int) []byte {
	if s == "" {
		return []byte("-")
	}
	if len(s) > max {
		s = s[:max]
	}
	out := []byte(s)
	for i, c := range out {
		if c < 33 || c > 126 {
			out[i] = '-'
		}
	}
	return out
}

// appendPadded는 v를 width자리로 0을 채워 붙인다. 할당하지 않는다.
func appendPadded(dst []byte, v int64, width int) []byte {
	if width <= 0 {
		return strconv.AppendInt(dst, v, 10)
	}
	if v < 0 {
		dst = append(dst, '-')
		v = -v
	}
	var tmp [20]byte
	i := len(tmp)
	for v > 0 || i == len(tmp) {
		i--
		tmp[i] = byte('0' + v%10)
		v /= 10
	}
	for n := len(tmp) - i; n < width; n++ {
		dst = append(dst, '0')
	}
	return append(dst, tmp[i:]...)
}
