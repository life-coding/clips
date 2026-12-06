//go:build !windows

package journal

import "os"

// openFile은 os.OpenFile이다. 유닉스는 열린 파일도 지우고 rename으로 덮을 수 있어 따로 할 일이 없다.
func openFile(path string, flag int, perm os.FileMode) (*os.File, error) {
	return os.OpenFile(path, flag, perm) //nolint:gosec // 경로는 layout이 만든다(외부 입력이 아니다)
}
