// 공유 Journal 설정 파일(/etc/clips/journal.json) 로더.
// Journal을 쓰는 쪽(ingest)과 읽는 쪽(forwarder, realtime)이 같은 파일 하나를 읽게 해 모드를 바꿀 때 값이 갈라지지 않게 한다
// (docs/spec/operations.md §4.4 1단계, 작업 OP1 T8). 모드 바꾸기 명령(clips-ctl journal set-mode)이 이 파일만 고친다.
package journal

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"sort"
	"strings"
)

// maxSharedFileBytes는 공유 파일 상한이다. data.journal.* 키 수십 개면 수 KB다 — 큰 파일을 통째로 읽지 않는다
// (docs/coding-rules.md §3.1 자원 고갈).
const maxSharedFileBytes = 64 << 10

// LoadSharedSettings는 공유 Journal 설정 파일을 읽고 검증한다.
//
// 형식은 다른 프로세스 설정 파일과 같은 {"settings": {...}}이고 data.journal.* 키만 둘 수 있다. 모르는 data.journal.* 키,
// 다른 앞머리의 키, 모르는 최상위 칸은 오류다(오타가 조용히 기본값이 되지 않게). 값의 뜻(기간·바이트 형식)은 각 프로세스가
// LoadConfig로 다시 검사한다.
//
// 오류에는 파일 경로와 키 이름만 들어가고 값은 들어가지 않는다. 동시에 불러도 안전하다(파일만 읽는다).
func LoadSharedSettings(path string) (map[string]string, error) {
	f, err := os.Open(path) //nolint:gosec // 운영자가 플래그로 준 설정 파일 경로다
	if err != nil {
		return nil, fmt.Errorf("journal: 공유 설정 파일 열기 실패: %w", err)
	}
	body, readErr := io.ReadAll(io.LimitReader(f, maxSharedFileBytes+1))
	if joined := errors.Join(readErr, f.Close()); joined != nil {
		return nil, fmt.Errorf("journal: 공유 설정 파일 %s 읽기 실패: %w", path, joined)
	}
	if len(body) > maxSharedFileBytes {
		return nil, fmt.Errorf("journal: 공유 설정 파일 %s가 상한 %d바이트를 넘는다", path, maxSharedFileBytes)
	}
	settings, err := ParseSharedSettings(body)
	if err != nil {
		return nil, fmt.Errorf("journal: 공유 설정 파일 %s: %w", path, err)
	}
	return settings, nil
}

// ParseSharedSettings는 공유 설정 본문을 해석한다. 규칙은 LoadSharedSettings와 같다.
func ParseSharedSettings(body []byte) (map[string]string, error) {
	var shape struct {
		Settings map[string]string `json:"settings"`
	}
	dec := json.NewDecoder(bytes.NewReader(body))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&shape); err != nil {
		return nil, fmt.Errorf("모양이 맞지 않다: %w", err)
	}
	if dec.More() {
		return nil, errors.New("JSON 값 뒤에 내용이 더 있다")
	}
	if shape.Settings == nil {
		return nil, errors.New("settings가 없다")
	}
	for _, key := range sortedKeys(shape.Settings) {
		if !strings.HasPrefix(key, KeyPrefix) {
			// 공유 파일에 다른 도메인 키가 있으면 어느 프로세스의 값인지 모호해진다 — 각자 자기 파일에 둔다.
			return nil, fmt.Errorf("%s 밖의 키 %q는 둘 수 없다", KeyPrefix, key)
		}
	}
	// 스트림 이름은 검사에 영향이 없다(스트림별 키는 정의된 모든 스트림에 대해 받는다).
	if err := checkUnknownKeys("received", shape.Settings); err != nil {
		return nil, err
	}
	return shape.Settings, nil
}

// MergeSharedSettings는 공유 Journal 설정을 프로세스 자기 설정 앞에 합친다.
//
// 같은 키가 양쪽에 있으면 오류다(operations.md §4.4: 두 값이 갈라지지 않게 기동을 거절한다). shared가 nil이면 own을 그대로
// 돌려준다(공유 파일을 쓰지 않는 개발 실행). 돌려준 맵은 새 맵이라 두 입력을 바꾸지 않는다.
func MergeSharedSettings(shared, own map[string]string) (map[string]string, error) {
	if shared == nil {
		return own, nil
	}
	merged := make(map[string]string, len(shared)+len(own))
	for k, v := range own {
		merged[k] = v
	}
	var dup []string
	for k, v := range shared {
		if _, ok := own[k]; ok {
			dup = append(dup, k)
			continue
		}
		merged[k] = v
	}
	if len(dup) > 0 {
		sort.Strings(dup)
		return nil, fmt.Errorf("journal: %s 키가 공유 설정 파일과 자기 설정 파일에 함께 있다 — 공유 파일에만 둔다", strings.Join(dup, ", "))
	}
	return merged, nil
}

func sortedKeys(m map[string]string) []string {
	keys := make([]string, 0, len(m))
	for k := range m {
		keys = append(keys, k)
	}
	sort.Strings(keys)
	return keys
}
