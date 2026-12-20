//go:build !linux

// Linux가 아닌 OS(개발·테스트용 macOS 등)의 지속성 연산.
// 운영 대상은 Linux 어플라이언스이므로 여기서는 이식성을 택하고 성능을 포기한다.
package journal

import (
	"fmt"
	"os"
)

// osDatasync는 fdatasync가 없는 OS에서 fsync로 내려간다.
//
// 메타데이터까지 쓰므로 Linux보다 느리다. 개발 머신에서만 쓰는 경로이고,
// 성능 측정값은 Linux 기준으로 읽어야 한다는 뜻이기도 하다.
func osDatasync(f *os.File) error {
	if err := f.Sync(); err != nil {
		return fmt.Errorf("fsync 실패: %w", err)
	}
	return nil
}

// preallocate는 ftruncate로 파일 크기를 늘린다.
//
// fallocate가 없으므로 희소 파일(sparse)이 된다. 블록을 **덮어쓰지 않은 영역을
// 읽으면 0이 나오는** 성질은 그대로이므로 형식이 요구하는 "쓰지 않은 영역은 0"을
// 만족한다 (segment-format.md §4.5). 다만 쓰는 중 ENOSPC를 만날 수 있다 —
// 그 경우 writer가 쓰기를 실패시키고 조용히 버리지 않는다.
func preallocate(f *os.File, size int64) error {
	if err := f.Truncate(size); err != nil {
		return fmt.Errorf("ftruncate(%d) 실패: %w", size, err)
	}
	return nil
}
