package unmatched

// 후보의 본문 형식 추정과 서명(H13, ops-metrics.yaml CandidateCounter.format·signature).
//
// 규칙은 server의 제안 감지(log-onboarding.yaml MappingSuggestion.detected_format, Java SampleParser.detect)와 같다:
// syslog 머리를 건너뛴 본문이 CEF:·LEEF:로 시작하면 그 형식, '{'로 시작하고 JSON 객체면 json, key=value가 셋 이상이면 kv,
// 쉼표로 가른 칸이 셋 이상이면 csv, 아니면 unknown. **후보가 표에 처음 들어갈 때 첫 줄 하나로 한 번만** 부른다 — 줄마다
// 감지하지 않는다(데이터 경로 규칙). 정규식을 쓰지 않는다.

import (
	"bytes"
	"encoding/json"
	"sort"
	"strconv"
	"strings"
	"unicode/utf8"
)

// 감지 결과 확신도(Java SampleParser.detect와 같은 값).
const (
	confCEF     = 0.98
	confJSON    = 0.95
	confKV      = 0.8
	confCSV     = 0.6
	confUnknown = 0.2
)

// MaxSignatureBytes는 서명 길이 상한이다(CandidateCounter.signature maxLength 256).
const MaxSignatureBytes = 256

// maxDetectBytes는 감지에 보는 원본 앞부분이다. 서명과 형식은 머리에서 정해진다.
const maxDetectBytes = 8 << 10

// signatureKeys는 kv·json 서명에 넣는 키 수다(spec "최상위 키 집합의 앞부분").
const signatureKeys = 6

// Detection은 형식 추정 하나다.
type Detection struct {
	Format     string
	Confidence float64
	Signature  string
}

// Detect는 원본 한 줄의 형식과 서명을 정한다. raw는 적대적 입력이다 — 길이를 자르고, 서명은 출력할 수 있는 글자로 만든다.
func Detect(raw []byte) Detection {
	if len(raw) > maxDetectBytes {
		raw = raw[:maxDetectBytes]
	}
	body := bytes.TrimLeft(syslogBody(raw), " \t")
	switch {
	case bytes.HasPrefix(body, []byte("CEF:")):
		return Detection{"cef", confCEF, signature(pipeHead(body, 4))}
	case bytes.HasPrefix(body, []byte("LEEF:")):
		return Detection{"leef", confCEF, signature(pipeHead(body, 3))}
	case len(body) > 0 && body[0] == '{':
		var obj map[string]json.RawMessage
		if json.Unmarshal(bytes.TrimRight(body, " \t\r\n"), &obj) == nil {
			keys := make([]string, 0, len(obj))
			for k := range obj {
				keys = append(keys, k)
			}
			return Detection{"json", confJSON, signature([]byte(strings.Join(firstSorted(keys, signatureKeys), ",")))}
		}
	}
	if keys := kvKeys(body); len(keys) >= 3 {
		if len(keys) > signatureKeys {
			keys = keys[:signatureKeys]
		}
		return Detection{"kv", confKV, signature([]byte(strings.Join(keys, ",")))}
	}
	if n := bytes.Count(body, []byte{','}) + 1; n >= 3 {
		return Detection{"csv", confCSV, "csv:" + strconv.Itoa(n) + " cols"}
	}
	return Detection{"unknown", confUnknown, ""}
}

// syslogBody는 syslog 머리(<PRI> + 시각 + 호스트) 뒤의 본문이다. Java SampleParser.syslogBody와 같다.
func syslogBody(raw []byte) []byte {
	if len(raw) == 0 || raw[0] != '<' {
		return raw
	}
	closeAt := bytes.IndexByte(raw, '>')
	if closeAt < 0 || closeAt > 5 {
		return raw
	}
	for _, marker := range [][]byte{[]byte("CEF:"), []byte("LEEF:"), []byte("{")} {
		if at := bytes.Index(raw[closeAt:], marker); at >= 0 {
			return raw[closeAt+at:]
		}
	}
	// kv: <PRI>Mmm dd hh:mm:ss host 다음부터 — 공백으로 가른 앞 네 덩어리를 건너뛴다.
	rest := raw[closeAt+1:]
	parts := 0
	for i := 0; i < len(rest); {
		for i < len(rest) && rest[i] == ' ' {
			i++
		}
		if i >= len(rest) {
			break
		}
		if parts == 4 {
			return rest[i:]
		}
		for i < len(rest) && rest[i] != ' ' {
			i++
		}
		parts++
	}
	return nil
}

// pipeHead는 '|'로 가른 앞 n칸을 '|'로 이은 것이다(CEF:0|vendor|product|version, LEEF:ver|vendor|product).
func pipeHead(body []byte, n int) []byte {
	seen := 0
	for i, c := range body {
		if c == '|' {
			seen++
			if seen == n {
				return body[:i]
			}
		}
	}
	return body
}

// kvKeys는 공백으로 가른 key=value 덩어리의 키다(Java SampleParser.kv의 키 규칙: 글자·숫자·_.-, 64자 이하).
func kvKeys(body []byte) []string {
	var keys []string
	for _, tok := range bytes.Fields(body) {
		eq := bytes.IndexByte(tok, '=')
		if eq <= 0 || eq > 64 {
			continue
		}
		ok := true
		for _, c := range tok[:eq] {
			if !keyByte(c) {
				ok = false
				break
			}
		}
		if ok {
			keys = append(keys, string(tok[:eq]))
		}
	}
	return keys
}

// keyByte는 kv 키 글자인가(글자·숫자·_.-).
func keyByte(c byte) bool {
	return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '_' || c == '.' || c == '-'
}

func firstSorted(keys []string, n int) []string {
	// 맵 순서는 정해져 있지 않다 — 같은 줄이면 같은 서명이 되게 정렬한다.
	sort.Strings(keys)
	if len(keys) > n {
		keys = keys[:n]
	}
	return keys
}

// signature는 서명을 출력할 수 있는 UTF-8로 만들고 256바이트에서 자른다(로그·화면 주입 방지, coding-rules §3.2).
func signature(b []byte) string {
	var sb strings.Builder
	for len(b) > 0 {
		r, size := utf8.DecodeRune(b)
		b = b[size:]
		if r == utf8.RuneError || r < 0x20 || r == 0x7f {
			r = '?'
		}
		if sb.Len()+utf8.RuneLen(r) > MaxSignatureBytes {
			break
		}
		sb.WriteRune(r)
	}
	return sb.String()
}
