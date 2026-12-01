// Package safepath는 설정으로 받은 파일 경로를 검사한다.
//
// 이 저장소의 도구에서 파일 경로의 출처는 CLI 플래그와 시나리오 파일(운영자가
// 쓴다)뿐이다. **수신한 로그 내용으로 경로를 만드는 곳은 없다**
// (docs/coding-rules.md §3.1 경로 조작).
//
// 의존이 없는 잎 패키지로 둔다 — logschema도 cli도 함께 쓰는데 cli가
// logschema에 의존하므로 둘 중 어디에 두어도 순환이 생긴다.
package safepath

import (
	"fmt"
	"os"
	"path/filepath"
	"strings"
)

// Validate는 경로를 검사하고 절대 경로로 정리해 돌려준다.
//
// 빈 경로와 NUL 바이트는 거절한다 — NUL이 들어간 경로는 시스템 호출 계층에서
// 잘려서 의도하지 않은 파일을 가리킬 수 있다.
//
// 돌려준 경로를 os.Open·os.Create에 쓸 때 gosec G304를 nolint로 넘기고 이
// 함수를 근거로 적는다.
func Validate(path string) (string, error) {
	if path == "" {
		return "", fmt.Errorf("파일 경로가 비어 있다")
	}
	if strings.ContainsRune(path, 0) {
		return "", fmt.Errorf("파일 경로에 NUL 바이트가 있다")
	}
	abs, err := filepath.Abs(filepath.Clean(path))
	if err != nil {
		return "", fmt.Errorf("파일 경로 %q를 절대 경로로 바꿀 수 없다: %w", path, err)
	}
	return abs, nil
}

// ValidateExistingFile은 읽을 파일 경로를 검사한다.
//
// Validate에 더해 그 경로가 **보통 파일**인지 본다. 디렉터리나 장치 파일을
// 열면 읽기가 막히거나 끝나지 않는다.
func ValidateExistingFile(path string) (string, error) {
	abs, err := Validate(path)
	if err != nil {
		return "", err
	}
	info, err := os.Stat(abs)
	if err != nil {
		return "", fmt.Errorf("파일 %s: %w", abs, err)
	}
	if !info.Mode().IsRegular() {
		return "", fmt.Errorf("파일 %s는 보통 파일이 아니다", abs)
	}
	return abs, nil
}
