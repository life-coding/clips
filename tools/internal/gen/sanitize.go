// example 값에서 실제처럼 보이는 주소·도메인을 걷어내는 부분.
//
// log-schema.json의 example은 장비 문서에서 온 값이라 공인 IP와 실제 도메인이
// 섞여 있다. 생성 데이터가 실제 조직을 가리키면 안 되므로 줄을 만들기 전에
// 한 번 바꿔 둔다 (docs/coding-rules.md §3.5).
package gen

import (
	"strconv"
	"strings"
)

// realTLDSuffixes는 실제 등록 가능한 도메인 꼬리다. 이 꼬리로 끝나는 토큰은
// example.com으로 바꾼다. 파일 확장자(.exe)나 소수점(.671)을 건드리지 않기
// 위해 전체 목록이 아니라 example에 실제로 나타나는 것만 둔다.
var realTLDSuffixes = []string{
	".com", ".net", ".org", ".io", ".kr", ".jp", ".cn", ".ru", ".de", ".info", ".biz",
}

// replacementHost는 도메인 자리에 넣는 값이다. RFC 2606 예약 이름이다.
const replacementHost = "host0" + exampleDomain

// hostTokenByte는 호스트 이름·IP 주소에 쓰일 수 있는 문자다. 이 문자가 이어진
// 구간을 토큰 하나로 본다.
func hostTokenByte(c byte) bool {
	return c >= '0' && c <= '9' || c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c == '.' || c == '-'
}

// sanitizeValue는 example을 포맷에 안전하고 실제를 가리키지 않는 형태로 다듬는다.
//
// 세 가지를 바꾼다.
//  1. 구분자·개행·탭: 값 안에 있으면 줄이 깨져 수신 측이 필드 수를 잘못 센다.
//  2. 공인 IPv4처럼 보이는 토큰: 192.0.2.0/24(RFC 5737)로 바꾼다.
//  3. 실제 TLD로 끝나는 토큰: host0.example.com(RFC 2606)으로 바꾼다.
//
// 생성 시작 때 필드마다 한 번만 부른다. 이벤트 경로에서는 부르지 않는다.
// s가 빈 문자열이면 nil을 돌려준다(값 없는 필드).
func sanitizeValue(s string, delim byte) []byte {
	if s == "" {
		return nil
	}
	var out []byte
	for i := 0; i < len(s); {
		c := s[i]
		if !hostTokenByte(c) {
			out = append(out, maskControl(c, delim))
			i++
			continue
		}
		j := i
		for j < len(s) && hostTokenByte(s[j]) {
			j++
		}
		out = append(out, replaceToken(s[i:j])...)
		i = j
	}
	return out
}

func maskControl(c, delim byte) byte {
	if c == delim || c == '\n' || c == '\r' || c == '\t' {
		return '_'
	}
	return c
}

// replaceToken은 토큰 하나를 검사해 필요하면 바꾼다.
func replaceToken(tok string) string {
	if isPublicIPv4Text(tok) {
		// 토큰마다 다른 호스트 번호를 주어 서로 다른 필드가 같은 주소가 되지
		// 않게 한다. 결정적이어야 하므로 난수를 쓰지 않는다.
		return "192.0.2." + strconv.Itoa(1+int(fnv1a(tok)%maxHostOctet))
	}
	lower := strings.ToLower(tok)
	for _, suffix := range realTLDSuffixes {
		if strings.HasSuffix(lower, suffix) {
			return replacementHost
		}
	}
	return tok
}

// isPublicIPv4Text는 토큰이 점 표기 IPv4이고 문서·사설 대역이 아닌지 본다.
//
// net.ParseIP를 쓰지 않는 이유: "1.2" 같은 토큰도 걸러야 하고, 생성 시작 때만
// 쓰는 경로라 할당을 아낄 필요도 없지만 판정 규칙을 명시하는 쪽이 읽기 쉽다.
func isPublicIPv4Text(tok string) bool {
	var octets [4]int
	parts := strings.Split(tok, ".")
	if len(parts) != 4 {
		return false
	}
	for i, p := range parts {
		n, err := strconv.Atoi(p)
		if err != nil || n < 0 || n > 255 || (len(p) > 1 && p[0] == '0') {
			return false
		}
		octets[i] = n
	}
	switch {
	case octets[0] == 0 || octets[0] == 10 || octets[0] == 127 || octets[0] >= 224:
		return false // 예약, 사설, 루프백, 멀티캐스트
	case octets[0] == 169 && octets[1] == 254:
		return false // 링크 로컬
	case octets[0] == 172 && octets[1] >= 16 && octets[1] < 32:
		return false // RFC 1918
	case octets[0] == 192 && octets[1] == 168:
		return false // RFC 1918
	case octets[0] == 100 && octets[1] >= 64 && octets[1] < 128:
		return false // RFC 6598
	case octets[0] == 192 && octets[1] == 0 && octets[2] == 2:
		return false // RFC 5737 TEST-NET-1
	case octets[0] == 198 && octets[1] == 51 && octets[2] == 100:
		return false // RFC 5737 TEST-NET-2
	case octets[0] == 203 && octets[1] == 0 && octets[2] == 113:
		return false // RFC 5737 TEST-NET-3
	}
	return true
}

// fnv1a는 FNV-1a 32비트 해시다. 토큰을 결정적으로 호스트 번호에 대응시킬 때만
// 쓴다. 암호 용도가 아니다.
func fnv1a(s string) uint32 {
	const (
		offset32 = 2166136261
		prime32  = 16777619
	)
	h := uint32(offset32)
	for i := 0; i < len(s); i++ {
		h ^= uint32(s[i])
		h *= prime32
	}
	return h
}
