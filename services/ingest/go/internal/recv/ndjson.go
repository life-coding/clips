package recv

import (
	"encoding/json"
	"unicode/utf16"
	"unicode/utf8"
)

// 줄 거절 사유 (spec/openapi/ingest.yaml IngestRejectReason).
const (
	reasonInvalidJSON  = "invalid_json"
	reasonNotAnObject  = "not_an_object"
	reasonRawMissing   = "raw_missing"
	reasonRawNotString = "raw_not_string"
	reasonRawEmpty     = "raw_empty"
	reasonLineTooLong  = "line_too_long"
)

// extractRaw는 NDJSON 한 줄(IngestLine)에서 최상위 멤버 "raw"의 문자열 값을 풀어 dst 뒤에
// 붙인다. 실패하면 거절 사유를 돌려준다.
//
// encoding/json으로 구조체에 풀면 줄마다 문자열을 할당한다. 여기서는 json.Valid로 문법만
// 검사한 뒤(재귀·할당 없음) 최상위 멤버를 건너뛰며 "raw"만 찾아 재사용 버퍼에 푼다.
// 모르는 멤버는 무시한다. 장비·테넌트 멤버(tenant_id 등)는 읽지 않는다 — 위조할 수 있다.
// 같은 키가 둘이면 마지막 값을 쓴다(encoding/json과 같다).
func extractRaw(dst, line []byte) ([]byte, string) {
	if !json.Valid(line) {
		return dst, reasonInvalidJSON
	}
	i := skipWS(line, 0)
	if line[i] != '{' {
		return dst, reasonNotAnObject
	}
	i = skipWS(line, i+1)
	rawStart, rawEnd := -1, -1
	rawIsString := false
	found := false
	for i < len(line) && line[i] != '}' {
		keyStart := i
		i = skipString(line, i)
		key := line[keyStart+1 : i-1]
		i = skipWS(line, i)
		i = skipWS(line, i+1) // ':'
		valStart := i
		i = skipValue(line, i)
		if keyIsRaw(key) {
			found = true
			rawIsString = line[valStart] == '"'
			rawStart, rawEnd = valStart, i
		}
		i = skipWS(line, i)
		if i < len(line) && line[i] == ',' {
			i = skipWS(line, i+1)
		}
	}
	if !found {
		return dst, reasonRawMissing
	}
	if !rawIsString {
		return dst, reasonRawNotString
	}
	before := len(dst)
	dst = unescapeString(dst, line[rawStart+1:rawEnd-1])
	if len(dst) == before {
		return dst, reasonRawEmpty
	}
	return dst, ""
}

// keyIsRaw는 키 원문(따옴표 안)이 "raw"인지 본다. 이스케이프된 키("raw")도 같은 키다.
func keyIsRaw(key []byte) bool {
	if len(key) == 3 {
		return key[0] == 'r' && key[1] == 'a' && key[2] == 'w'
	}
	if len(key) > 3*6 { // "raw"를 전부 \uXXXX로 써도 18바이트다
		return false
	}
	var buf [32]byte
	out := unescapeString(buf[:0], key)
	return string(out) == "raw"
}

func skipWS(b []byte, i int) int {
	for i < len(b) && (b[i] == ' ' || b[i] == '\t' || b[i] == '\n' || b[i] == '\r') {
		i++
	}
	return i
}

// skipString은 b[i]의 '"'에서 시작한 문자열 끝 다음 위치다. json.Valid를 통과한 입력만 받는다.
func skipString(b []byte, i int) int {
	for i++; i < len(b); i++ {
		switch b[i] {
		case '\\':
			i++
		case '"':
			return i + 1
		}
	}
	return i
}

// skipValue는 b[i]에서 시작한 값 하나를 건너뛴다. 객체·배열은 깊이를 세며 반복으로 돌기 때문에
// 깊게 중첩된 입력에서도 스택을 쓰지 않는다(입력이 재귀 깊이를 정하지 않는다).
func skipValue(b []byte, i int) int {
	switch b[i] {
	case '"':
		return skipString(b, i)
	case '{', '[':
		depth := 0
		for i < len(b) {
			switch b[i] {
			case '"':
				i = skipString(b, i)
				continue
			case '{', '[':
				depth++
			case '}', ']':
				depth--
				if depth == 0 {
					return i + 1
				}
			}
			i++
		}
		return i
	}
	// 숫자·true·false·null
	for i < len(b) && !isValueEnd(b[i]) {
		i++
	}
	return i
}

func isValueEnd(c byte) bool {
	return c == ',' || c == '}' || c == ']' || c == ' ' || c == 0x09 || c == 0x0A || c == 0x0D
}

// unescapeString은 JSON 문자열 본문(따옴표 제외)을 풀어 dst 뒤에 붙인다. json.Valid를 통과한
// 입력만 받는다. 짝이 맞지 않는 서로게이트는 U+FFFD로 바꾼다(encoding/json과 같다).
func unescapeString(dst, s []byte) []byte {
	for i := 0; i < len(s); {
		c := s[i]
		if c != '\\' {
			dst = append(dst, c)
			i++
			continue
		}
		if i+1 >= len(s) {
			break
		}
		switch s[i+1] {
		case '"', '\\', '/':
			dst = append(dst, s[i+1])
		case 'b':
			dst = append(dst, '\b')
		case 'f':
			dst = append(dst, '\f')
		case 'n':
			dst = append(dst, '\n')
		case 'r':
			dst = append(dst, '\r')
		case 't':
			dst = append(dst, '\t')
		case 'u':
			r, n := decodeU(s[i:])
			dst = utf8.AppendRune(dst, r)
			i += n
			continue
		}
		i += 2
	}
	return dst
}

// decodeU는 \uXXXX(서로게이트 쌍이면 \uXXXX\uXXXX)를 읽는다. 읽은 바이트 수를 함께 돌려준다.
func decodeU(s []byte) (rune, int) {
	r1, ok := hex4(s)
	if !ok {
		return utf8.RuneError, 2
	}
	if utf16.IsSurrogate(r1) {
		if len(s) >= 12 && s[6] == '\\' && s[7] == 'u' {
			if r2, ok := hex4(s[6:]); ok {
				if r := utf16.DecodeRune(r1, r2); r != utf8.RuneError {
					return r, 12
				}
			}
		}
		return utf8.RuneError, 6
	}
	return r1, 6
}

func hex4(s []byte) (rune, bool) {
	if len(s) < 6 {
		return 0, false
	}
	var r rune
	for _, c := range s[2:6] {
		r <<= 4
		switch {
		case c >= '0' && c <= '9':
			r |= rune(c - '0')
		case c >= 'a' && c <= 'f':
			r |= rune(c-'a') + 10
		case c >= 'A' && c <= 'F':
			r |= rune(c-'A') + 10
		default:
			return 0, false
		}
	}
	return r, true
}
