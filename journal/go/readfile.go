package journal

import (
	"errors"
	"io"
	"os"
)

// readFile은 os.ReadFile과 같되 openFile로 연다(Windows에서 읽는 동안에도 writer가 rename으로 덮을 수 있게, fileopen_windows.go).
func readFile(path string) ([]byte, error) {
	f, err := openFile(path, os.O_RDONLY, 0)
	if err != nil {
		return nil, err
	}
	b, rerr := io.ReadAll(f)
	return b, errors.Join(rerr, f.Close())
}
