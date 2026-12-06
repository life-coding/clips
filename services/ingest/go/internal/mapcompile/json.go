package mapcompile

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"sort"
	"strconv"
)

// decodeDoc는 JSON 문서 하나를 v로 읽는다. 크기 상한을 먼저 본다 — 큰 문서는 읽기 전에 거절한다
// (docs/coding-rules.md §3.1 역직렬화 폭탄). 중첩 깊이는 encoding/json의 내장 상한(10,000)과 크기 상한이 묶는다.
// 문서 뒤에 다른 값이 이어지면 거절한다(두 문서를 이어 붙여 앞의 것만 검사받는 일을 막는다).
func decodeDoc(raw []byte, v any, limit int) error {
	if len(raw) == 0 {
		return errors.New("문서가 비어 있다")
	}
	if len(raw) > limit {
		return fmt.Errorf("문서 크기 %d바이트가 상한 %d를 넘는다", len(raw), limit)
	}
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.UseNumber()
	if err := dec.Decode(v); err != nil {
		return fmt.Errorf("JSON 읽기 실패: %w", err)
	}
	if _, err := dec.Token(); !errors.Is(err, io.EOF) {
		return errors.New("JSON 문서 뒤에 다른 값이 있다")
	}
	return nil
}

// readFile은 콘텐츠 디렉터리의 파일을 읽어 v로 푼다. 콘텐츠 팩은 신뢰하는 입력이지만 같은 상한 검사를 거친다.
func readFile(path string, v any, limit int) error {
	raw, err := os.ReadFile(path) // #nosec G304 -- 경로는 운영자가 정한 콘텐츠 디렉터리 + 코드 상수 파일 이름이다
	if err != nil {
		return fmt.Errorf("콘텐츠 파일 읽기 실패: %w", err)
	}
	if err := decodeDoc(raw, v, limit); err != nil {
		return fmt.Errorf("%s: %w", path, err)
	}
	return nil
}

// textOf는 JSON 값을 문자열로 읽는다. Java 생성기의 JsonNode.asText()와 같다: 문자열은 그대로, 수는 원문, 불리언은
// true/false, 없거나 null이면 빈 문자열. 객체·배열은 오류다.
func textOf(raw json.RawMessage) (string, error) {
	raw = bytes.TrimSpace(raw)
	if len(raw) == 0 || bytes.Equal(raw, []byte("null")) {
		return "", nil
	}
	switch raw[0] {
	case '"':
		var s string
		if err := json.Unmarshal(raw, &s); err != nil {
			return "", err
		}
		return s, nil
	case '{', '[':
		return "", errors.New("문자열·수 자리에 객체·배열이 왔다")
	case 't', 'f':
		var b bool
		if err := json.Unmarshal(raw, &b); err != nil {
			return "", err
		}
		return strconv.FormatBool(b), nil
	}
	var n json.Number
	if err := json.Unmarshal(raw, &n); err != nil {
		return "", err
	}
	return n.String(), nil
}

// textList는 "from"처럼 문자열 하나 또는 문자열 배열을 받는 칸을 읽는다(Java Content.textList).
func textList(raw json.RawMessage) ([]string, error) {
	raw = bytes.TrimSpace(raw)
	if len(raw) == 0 || bytes.Equal(raw, []byte("null")) {
		return nil, nil
	}
	if raw[0] == '"' {
		var s string
		if err := json.Unmarshal(raw, &s); err != nil {
			return nil, err
		}
		return []string{s}, nil
	}
	var list []string
	if err := json.Unmarshal(raw, &list); err != nil {
		return nil, errors.New("문자열 또는 문자열 배열이어야 한다")
	}
	return list, nil
}

// isComment는 사람용 설명 키($comment 등)다. 데이터로 읽지 않는다(Java Content.isComment).
func isComment(key string) bool { return len(key) > 0 && key[0] == '$' }

// dataKeys는 객체의 데이터 키를 정렬해 돌려준다(설명 키 제외). 맵 순회 순서에 결과가 흔들리지 않게 한다.
func dataKeys[V any](m map[string]V) []string {
	keys := make([]string, 0, len(m))
	for k := range m {
		if !isComment(k) {
			keys = append(keys, k)
		}
	}
	sort.Strings(keys)
	return keys
}

// orderedKeys는 JSON 객체의 데이터 키를 문서에 적힌 순서대로 돌려준다. 원천 log-schema.json의 모듈 순서처럼
// 순서가 뜻을 갖는 곳에 쓴다.
func orderedKeys(raw json.RawMessage) ([]string, error) {
	dec := json.NewDecoder(bytes.NewReader(raw))
	tok, err := dec.Token()
	if err != nil {
		return nil, err
	}
	if d, ok := tok.(json.Delim); !ok || d != '{' {
		return nil, errors.New("객체가 아니다")
	}
	var keys []string
	for dec.More() {
		tok, err := dec.Token()
		if err != nil {
			return nil, err
		}
		key, ok := tok.(string)
		if !ok {
			return nil, errors.New("객체 키가 문자열이 아니다")
		}
		var skip json.RawMessage
		if err := dec.Decode(&skip); err != nil {
			return nil, err
		}
		if !isComment(key) {
			keys = append(keys, key)
		}
	}
	return keys, nil
}
