// RFC 8785(JSON Canonicalization Scheme) + SHA-256 무결성 값.
//
// services/ingest/go/internal/confsync/jcs.go와 같은 코드다. Go internal 패키지라 가져다 쓸 수 없어 옮겨 왔다
// (두 번째 사본 — 세 번째가 생기면 공통 모듈로 뺀다, docs/coding-rules.md §2.8). 규칙은 forwarding.yaml "전송 리비전"이
// ingest-config.yaml "무결성"을 그대로 따른다.

package snapshot

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"math"
	"sort"
	"strconv"
	"strings"
	"unicode/utf16"
	"unicode/utf8"
)

// Digest는 스냅샷 본문의 무결성 값이다(forwarding.yaml ForwardingSnapshot.digest = ingest-config.yaml "무결성"과 같은 방법): `digest` 멤버를 뺀 최상위 객체를
// RFC 8785(JSON Canonicalization Scheme)로 정규화한 바이트의 SHA-256, 소문자 16진수 64자.
//
// 데이터 경로가 아니다(스냅샷마다 한 번). 본문은 적대적이다 — 크기는 호출자가 먼저 묶고, 중첩 깊이는 encoding/json이
// 막는다(10,000단계).
func Digest(body []byte) (string, error) {
	dec := json.NewDecoder(bytes.NewReader(body))
	dec.UseNumber()
	var v any
	if err := dec.Decode(&v); err != nil {
		return "", fmt.Errorf("JSON을 읽을 수 없다: %w", err)
	}
	if dec.More() {
		return "", errors.New("JSON 값 뒤에 다른 값이 있다")
	}
	obj, ok := v.(map[string]any)
	if !ok {
		return "", errors.New("최상위가 객체가 아니다")
	}
	delete(obj, "digest")
	var buf bytes.Buffer
	if err := canonical(&buf, obj); err != nil {
		return "", err
	}
	sum := sha256.Sum256(buf.Bytes())
	return hex.EncodeToString(sum[:]), nil
}

// canonical은 RFC 8785 §3.2 규칙으로 쓴다: 공백 없음, 객체 멤버는 이름의 UTF-16 코드 단위 순, 문자열은 최소 이스케이프,
// 숫자는 ECMAScript Number.prototype.toString 형식.
func canonical(buf *bytes.Buffer, v any) error {
	switch x := v.(type) {
	case nil:
		buf.WriteString("null")
	case bool:
		if x {
			buf.WriteString("true")
		} else {
			buf.WriteString("false")
		}
	case json.Number:
		f, err := strconv.ParseFloat(string(x), 64)
		if err != nil || math.IsInf(f, 0) || math.IsNaN(f) {
			return fmt.Errorf("숫자 %q를 IEEE 754 double로 나타낼 수 없다", clip(string(x)))
		}
		buf.WriteString(es6Number(f))
	case string:
		writeString(buf, x)
	case []any:
		buf.WriteByte('[')
		for i, e := range x {
			if i > 0 {
				buf.WriteByte(',')
			}
			if err := canonical(buf, e); err != nil {
				return err
			}
		}
		buf.WriteByte(']')
	case map[string]any:
		keys := make([]string, 0, len(x))
		for k := range x {
			keys = append(keys, k)
		}
		sort.Slice(keys, func(i, j int) bool { return lessUTF16(keys[i], keys[j]) })
		buf.WriteByte('{')
		for i, k := range keys {
			if i > 0 {
				buf.WriteByte(',')
			}
			writeString(buf, k)
			buf.WriteByte(':')
			if err := canonical(buf, x[k]); err != nil {
				return err
			}
		}
		buf.WriteByte('}')
	default:
		return fmt.Errorf("모르는 JSON 값 %T", v)
	}
	return nil
}

func lessUTF16(a, b string) bool {
	ua, ub := utf16.Encode([]rune(a)), utf16.Encode([]rune(b))
	for i := 0; i < len(ua) && i < len(ub); i++ {
		if ua[i] != ub[i] {
			return ua[i] < ub[i]
		}
	}
	return len(ua) < len(ub)
}

func writeString(buf *bytes.Buffer, s string) {
	buf.WriteByte('"')
	for i := 0; i < len(s); {
		r, size := utf8.DecodeRuneInString(s[i:])
		switch {
		case r == '"':
			buf.WriteString(`\"`)
		case r == '\\':
			buf.WriteString(`\\`)
		case r == '\b':
			buf.WriteString(`\b`)
		case r == '\f':
			buf.WriteString(`\f`)
		case r == '\n':
			buf.WriteString(`\n`)
		case r == '\r':
			buf.WriteString(`\r`)
		case r == '\t':
			buf.WriteString(`\t`)
		case r < 0x20:
			fmt.Fprintf(buf, `\u%04x`, r)
		default:
			buf.WriteString(s[i : i+size])
		}
		i += size
	}
	buf.WriteByte('"')
}

// es6Number는 ECMAScript Number.prototype.toString(10진) 형식이다(RFC 8785 §3.2.2.3).
func es6Number(f float64) string {
	if f == 0 {
		return "0" // -0도 "0"
	}
	abs := math.Abs(f)
	if abs >= 1e21 || abs < 1e-6 {
		// 지수 표기: 가수는 가장 짧은 왕복 표현, 지수는 부호를 붙이고 앞 0을 없앤다(1e+21, 1.5e-7).
		s := strconv.FormatFloat(f, 'e', -1, 64)
		mant, exp, _ := strings.Cut(s, "e")
		sign := exp[0]
		exp = strings.TrimLeft(exp[1:], "0")
		if exp == "" {
			exp = "0"
		}
		return mant + "e" + string(sign) + exp
	}
	return strconv.FormatFloat(f, 'f', -1, 64)
}

func clip(s string) string {
	if len(s) > 64 {
		return s[:64] + "…"
	}
	return s
}
