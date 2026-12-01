// 받은 내용을 사람이 읽을 출력에 담기 전에 다듬는 부분.
//
// 수신한 로그에는 공격자가 넣은 줄바꿈·제어문자가 있을 수 있다. 그대로 찍으면
// 로그를 위조할 수 있다 (docs/coding-rules.md §3.2).
package recv

import "strings"

// EscapeForLog는 바이트열을 로그에 담을 수 있는 문자열로 바꾼다.
//
// 제어문자를 \xNN으로 바꾸고 maxBytes까지만 쓴다. 잘렸으면 "..."을 붙인다.
func EscapeForLog(b []byte, maxBytes int) string {
	const hexDigits = "0123456789abcdef"
	var out strings.Builder
	limit := len(b)
	truncated := false
	if maxBytes > 0 && limit > maxBytes {
		limit, truncated = maxBytes, true
	}
	for i := 0; i < limit; i++ {
		c := b[i]
		if c < 0x20 || c == 0x7f {
			out.WriteString(`\x`)
			out.WriteByte(hexDigits[c>>4])
			out.WriteByte(hexDigits[c&0xf])
			continue
		}
		out.WriteByte(c)
	}
	if truncated {
		out.WriteString("...")
	}
	return out.String()
}
