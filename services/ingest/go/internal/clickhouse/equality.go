package clickhouse

// 문자열 eq·ne·in의 비교 키 (F9 후속 2, H5 collation). 규칙의 기준은 Java data-query의
// fields.StringEquality이고 F9 writer(Java)가 같은 키를 저장한다. 이 파일은 그 규칙의 Go 이식이다.
// 이식이 어긋나지 않았는지는 TestEqualityKeysMatchJava가 F9 생성물 schema/ddl/clickhouse/equality-keys.json
// (Java StringEquality가 만든 시험 벡터)으로 지킨다.
//
// 왜 키를 저장하는가: ClickHouse lowerUTF8은 Java toLowerCase(Locale.ROOT)와 ASCII 밖에서 다르다
// (Kelvin 기호 U+212A, İ U+0130, 어말 시그마). 질의에서 접으면 기준 구현과 결과가 갈린다.
// 키는 값과 다를 때만 저장한다(schema/ddl/clickhouse/README.md "비교 키").

import (
	"fmt"
	"unicode"
	"unicode/utf8"
)

// fold는 비교 키를 만드는 방식이다(columns.json device_fields[].key와 같은 이름).
type fold uint8

const (
	foldNone       fold = iota // cs, 정규화 없음: 키 = 값. 저장하지 않는다
	foldLower                  // ci: Java toLowerCase(Locale.ROOT)
	foldUpperASCII             // cs + upper_ascii: ASCII a~z만 대문자
)

func (f fold) String() string {
	switch f {
	case foldLower:
		return "lower"
	case foldUpperASCII:
		return "upper_ascii"
	default:
		return "none"
	}
}

// foldFor는 생성물의 Collation·Normalize와 값이 국가 타입인지로 방식을 정한다.
// StringEquality의 effectiveCollation·effectiveNormalize와 같다: "n/a"(또는 빈 값)이면 값 타입의 기본값 —
// string·string[]은 ci, country는 cs + upper_ascii(schema/types.json).
func foldFor(collation, normalize string, country bool) (fold, error) {
	if collation == "" || collation == "n/a" {
		if country {
			collation, normalize = "cs", "upper_ascii"
		} else {
			collation, normalize = "ci", ""
		}
	}
	if normalize != "" && normalize != "upper_ascii" {
		return foldNone, fmt.Errorf("모르는 정규화 %q", normalize)
	}
	switch collation {
	case "cs":
		if normalize == "upper_ascii" {
			return foldUpperASCII, nil
		}
		return foldNone, nil
	case "ci":
		// ci에서 upper_ascii 뒤 소문자 접기는 소문자 접기와 같다(a~z → A~Z → a~z).
		return foldLower, nil
	}
	return foldNone, fmt.Errorf("모르는 collation %q", collation)
}

// appendKey는 s의 비교 키를 dst 뒤에 붙인다. 키가 s와 같으면 dst를 그대로 두고 false다
// (흔한 경우: 소문자 라벨. 바이트를 복사하지 않는다).
func appendKey(dst []byte, f fold, s []byte) ([]byte, bool) {
	switch f {
	case foldUpperASCII:
		i := 0
		for i < len(s) && (s[i] < 'a' || s[i] > 'z') {
			i++
		}
		if i == len(s) {
			return dst, false
		}
		for _, c := range s {
			if c >= 'a' && c <= 'z' {
				c -= 'a' - 'A'
			}
			dst = append(dst, c)
		}
		return dst, true
	case foldLower:
		if !lowerChanges(s) {
			return dst, false
		}
		return appendLowerROOT(dst, s), true
	}
	return dst, false
}

// lowerChanges는 소문자 접기가 s를 바꾸는지 본다. 모든 코드 포인트가 소문자 변환의 고정점이면 바꾸지 않는다
// (특수 규칙이 있는 İ·Σ는 고정점이 아니다).
func lowerChanges(s []byte) bool {
	for i := 0; i < len(s); {
		c := s[i]
		if c < utf8.RuneSelf {
			if c >= 'A' && c <= 'Z' {
				return true
			}
			i++
			continue
		}
		r, n := utf8.DecodeRune(s[i:])
		if unicode.ToLower(r) != r {
			return true
		}
		i += n
	}
	return false
}

// appendLowerROOT는 Java String.toLowerCase(Locale.ROOT)를 따른다: 코드 포인트마다 단순 소문자 변환에
// 로케일과 무관한 특수 규칙 둘을 더한다.
//   - İ(U+0130) → "i̇"(i + U+0307)
//   - Σ(U+03A3): 같은 단어 안에서 앞에 대소문자가 있는 글자가 있고 뒤에는 없으면 어말 시그마 ς(U+03C2), 아니면 σ
//
// 단어 경계는 Java의 BreakIterator 대신 "글자·숫자·결합 문자가 아닌 글자"로 근사한다. 차이는 문장부호가
// 단어 안에 있는 그리스어 어말 시그마에서만 난다(보안 장비 로그에서는 드물다, README 남은 문제).
func appendLowerROOT(dst, s []byte) []byte {
	for i := 0; i < len(s); {
		r, n := utf8.DecodeRune(s[i:])
		switch r {
		case 'İ':
			dst = append(dst, 'i', 0xCC, 0x87)
		case 'Σ':
			if finalSigma(s, i, n) {
				dst = utf8.AppendRune(dst, 'ς')
			} else {
				dst = utf8.AppendRune(dst, 'σ')
			}
		default:
			dst = utf8.AppendRune(dst, unicode.ToLower(r))
		}
		i += n
	}
	return dst
}

func finalSigma(s []byte, at, width int) bool {
	before := false
	for i := at; i > 0; {
		r, n := utf8.DecodeLastRune(s[:i])
		if !wordRune(r) {
			break
		}
		if cased(r) {
			before = true
			break
		}
		i -= n
	}
	if !before {
		return false
	}
	for i := at + width; i < len(s); {
		r, n := utf8.DecodeRune(s[i:])
		if !wordRune(r) {
			break
		}
		if cased(r) {
			return false
		}
		i += n
	}
	return true
}

func wordRune(r rune) bool {
	return unicode.IsLetter(r) || unicode.IsDigit(r) || unicode.IsMark(r)
}

func cased(r rune) bool {
	return unicode.IsLower(r) || unicode.IsUpper(r) || unicode.IsTitle(r)
}

// ComparisonKey는 값 v의 비교 키를 돌려준다. 키가 v와 같으면(저장하지 않는 경우) differs가 false다.
// collation·normalize는 생성물(schemagen)의 값이고 country는 값이 국가 타입인지다. 이 writer가 저장하는 규칙과
// 같은 함수이므로, 저장된 키를 검사하는 테스트(app 왕복)의 기대값으로 쓴다.
func ComparisonKey(collation, normalize string, country bool, v []byte) (key []byte, differs bool, err error) {
	f, err := foldFor(collation, normalize, country)
	if err != nil {
		return nil, false, err
	}
	key, differs = appendKey(nil, f, v)
	return key, differs, nil
}
