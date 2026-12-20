//go:build linux

// Linux용 지속성 연산. 운영 대상 OS다.
package journal

import (
	"fmt"
	"os"
	"syscall"
)

// osDatasync는 fdatasync(2)를 쓴다.
//
// fsync와 달리 메타데이터를 함께 쓰지 않는다. 세그먼트는 **사전 할당**되어 있어
// 블록을 추가해도 파일 크기가 바뀌지 않으므로 메타데이터를 지속시킬 이유가 없다.
// SATA HDD RAID 5에서 이 차이가 크다 (docs/architecture.md §4.3).
func osDatasync(f *os.File) error {
	if err := syscall.Fdatasync(int(f.Fd())); err != nil {
		return fmt.Errorf("fdatasync 실패: %w", err)
	}
	return nil
}

// preallocate는 fallocate(2)로 size 바이트를 미리 잡는다.
//
// 사전 할당은 두 가지를 준다: 쓰는 중에 ENOSPC를 만나지 않고, 블록을 추가할 때
// 파일 크기가 바뀌지 않아 fdatasync로 끝낼 수 있다 (segment-format.md §4).
//
// fallocate를 지원하지 않는 파일시스템(tmpfs의 일부 설정 등)에서는 ftruncate로
// 내려간다. 구멍(hole)을 읽으면 0이 나오므로 형식이 요구하는 "쓰지 않은 영역은
// 0"을 그대로 만족한다. 다만 그 경우 사전 할당의 ENOSPC 보호는 사라진다.
func preallocate(f *os.File, size int64) error {
	err := syscall.Fallocate(int(f.Fd()), 0, 0, size)
	switch err {
	case nil:
		return nil
	case syscall.EOPNOTSUPP, syscall.ENOSYS:
		if terr := f.Truncate(size); terr != nil {
			return fmt.Errorf("fallocate 미지원 후 ftruncate(%d) 실패: %w", size, terr)
		}
		return nil
	default:
		return fmt.Errorf("fallocate(%d) 실패: %w", size, err)
	}
}
