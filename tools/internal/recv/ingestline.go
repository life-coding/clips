// NDJSON 한 줄(IngestLine) 검사. 계약은 spec/openapi/ingest.yaml IngestLine이다.
//
// 줄은 신뢰할 수 없는 입력이다 (docs/coding-rules.md §3.1). json.Valid로 구조를
// 먼저 확인한 뒤에만 아래 스캐너가 돈다. 그래도 인덱스는 모두 길이를 확인하고 쓴다.
//
// encoding/json.Unmarshal을 쓰지 않는 이유: 줄마다 맵·문자열을 할당한다. logsink는
// loggen의 상한을 재는 상대라 수신 쪽이 먼저 느려지면 측정이 왜곡된다.
package recv

import (
	"encoding/json"

	"github.com/life-coding/clips/tools/internal/ingestapi"
)

// checkIngestLine은 줄 하나를 검사한다.
//
// 받아들이면 (raw 문자열의 따옴표 안 바이트, "")를 돌려준다. raw는 JSON
// 이스케이프가 풀리지 않은 채다 — 시험용 꼬리표는 이스케이프할 문자가 없어 그대로
// 읽힌다. 거절하면 (nil, 사유)다. line은 줄바꿈을 벗긴 것이고 공백만인 줄이 아니다.
func checkIngestLine(line []byte, maxLineBytes int) ([]byte, string) {
	if len(line) > maxLineBytes {
		return nil, ingestapi.ReasonLineTooLong
	}
	if !json.Valid(line) {
		return nil, ingestapi.ReasonInvalidJSON
	}
	i := skipSpace(line, 0)
	if i >= len(line) || line[i] != '{' {
		return nil, ingestapi.ReasonNotAnObject
	}
	i = skipSpace(line, i+1)
	var raw []byte
	reason := ingestapi.ReasonRawMissing
	for i < len(line) && line[i] == '"' {
		keyEnd := scanString(line, i)
		isRaw := keyIsRaw(line[i:keyEnd])
		i = skipSpace(line, keyEnd)
		if i >= len(line) || line[i] != ':' {
			return nil, ingestapi.ReasonInvalidJSON // json.Valid를 지났으면 오지 않는다
		}
		valueStart := skipSpace(line, i+1)
		valueEnd := skipValue(line, valueStart)
		// 같은 이름이 여럿이면 첫 값을 본다. 명세가 정하지 않은 경우라 단순하게 둔다.
		if isRaw && reason == ingestapi.ReasonRawMissing {
			switch {
			case valueStart >= len(line) || line[valueStart] != '"':
				reason = ingestapi.ReasonRawNotString
			case valueEnd-valueStart <= 2:
				reason = ingestapi.ReasonRawEmpty
			default:
				raw, reason = line[valueStart+1:valueEnd-1], ""
			}
		}
		i = skipSpace(line, valueEnd)
		if i < len(line) && line[i] == ',' {
			i = skipSpace(line, i+1)
		}
	}
	if reason != "" {
		return nil, reason
	}
	return raw, ""
}

// keyIsRaw는 따옴표를 포함한 키 토큰이 "raw"인지 본다.
//
// 이스케이프된 키("raw")는 드물어서 그때만 encoding/json으로 푼다.
func keyIsRaw(token []byte) bool {
	if string(token) == `"raw"` {
		return true
	}
	for _, c := range token {
		if c == '\\' {
			var key string
			return json.Unmarshal(token, &key) == nil && key == "raw"
		}
	}
	return false
}

func skipSpace(b []byte, i int) int {
	for i < len(b) && (b[i] == ' ' || b[i] == '\t' || b[i] == '\r' || b[i] == '\n') {
		i++
	}
	return i
}

// scanString은 b[i]의 '"'에서 시작한 문자열의 닫는 따옴표 다음 위치를 돌려준다.
func scanString(b []byte, i int) int {
	i++ // 여는 따옴표
	for i < len(b) {
		switch b[i] {
		case '\\':
			i += 2
		case '"':
			return i + 1
		default:
			i++
		}
	}
	return len(b)
}

// skipValue는 b[i]에서 시작한 JSON 값 하나의 끝 위치를 돌려준다.
//
// 중첩 깊이를 재귀 없이 센다 — 깊이를 외부 입력이 정하므로 재귀하면 스택을
// 공격자가 정하게 된다. 루프 횟수는 줄 길이로 묶인다.
func skipValue(b []byte, i int) int {
	if i >= len(b) {
		return i
	}
	switch b[i] {
	case '"':
		return scanString(b, i)
	case '{', '[':
		depth := 0
		for i < len(b) {
			switch b[i] {
			case '"':
				i = scanString(b, i)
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
	default:
		for i < len(b) {
			switch b[i] {
			case ',', '}', ']', ' ', '\t', '\r', '\n':
				return i
			}
			i++
		}
		return i
	}
}
