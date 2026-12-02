// catalog_files.go — bench catalog이 명령줄로 받은 경로의 파일을 읽고 쓴다.
//
// 경로 조작 방지(AGENTS.md §5.7, docs/coding-rules.md §3.1): 경로를 filepath.Clean으로 정리하고
// safepath로 빈 값·NUL을 거절한 뒤, 그 부모 디렉터리를 os.Root로 열어 **그 디렉터리 안의 이름 하나**만
// 연다. os.Root는 ".."나 바깥을 가리키는 심볼릭 링크로 디렉터리를 벗어나는 접근을 거절한다.
package main

import (
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"

	"github.com/life-coding/clips/tools/internal/safepath"
)

// catalogFileLimit은 읽는 파일 크기 상한이다. 목록(queries.json)은 수십 KB, 결과 CSV는 수십 MB라
// 넉넉히 두되 잘못 준 큰 파일이 메모리를 다 쓰지 않게 막는다.
const catalogFileLimit = 512 << 20

// splitConfined는 경로를 (부모 디렉터리, 파일 이름)으로 나눈다. 이름이 비거나 "."·".."이면 거절한다 —
// 파일이 아니라 디렉터리를 가리키는 경로다.
func splitConfined(path string) (dir, name string, err error) {
	abs, err := safepath.Validate(filepath.Clean(path))
	if err != nil {
		return "", "", err
	}
	dir, name = filepath.Split(abs)
	if name == "" || name == "." || name == ".." {
		return "", "", fmt.Errorf("파일 경로가 아니다: %q", path)
	}
	return dir, name, nil
}

// openConfined는 path의 부모 디렉터리를 os.Root로 열고 그 안의 파일 이름을 연다.
// 호출자는 돌려받은 파일과 Root를 모두 닫는다(closeBoth).
func openConfined(path string) (*os.Root, *os.File, error) {
	dir, name, err := splitConfined(path)
	if err != nil {
		return nil, nil, err
	}
	root, err := os.OpenRoot(dir)
	if err != nil {
		return nil, nil, fmt.Errorf("디렉터리 %s를 열지 못했다: %w", dir, err)
	}
	f, err := root.Open(name)
	if err != nil {
		_ = root.Close() //nolint:errcheck // 열기 실패 경로. 원래 오류를 돌려준다
		return nil, nil, fmt.Errorf("%s를 열지 못했다: %w", path, err)
	}
	return root, f, nil
}

func closeBoth(root *os.Root, f *os.File) error {
	return errors.Join(f.Close(), root.Close())
}

// readConfined는 파일 전체를 읽는다(상한 catalogFileLimit).
func readConfined(path string) ([]byte, error) {
	root, f, err := openConfined(path)
	if err != nil {
		return nil, err
	}
	b, err := io.ReadAll(io.LimitReader(f, catalogFileLimit+1))
	if cerr := closeBoth(root, f); err == nil {
		err = cerr
	}
	if err != nil {
		return nil, fmt.Errorf("%s 읽기: %w", path, err)
	}
	if len(b) > catalogFileLimit {
		return nil, fmt.Errorf("%s가 %d바이트 상한을 넘는다", path, catalogFileLimit)
	}
	return b, nil
}

// writeConfined는 path의 부모 디렉터리(이미 있어야 한다) 안에 파일을 만든다(있으면 덮어쓴다).
func writeConfined(path string, data []byte, perm os.FileMode) error {
	dir, name, err := splitConfined(path)
	if err != nil {
		return err
	}
	root, err := os.OpenRoot(dir)
	if err != nil {
		return fmt.Errorf("디렉터리 %s를 열지 못했다: %w", dir, err)
	}
	werr := root.WriteFile(name, data, perm)
	if cerr := root.Close(); werr == nil {
		werr = cerr
	}
	if werr != nil {
		return fmt.Errorf("%s 쓰기: %w", path, werr)
	}
	return nil
}
