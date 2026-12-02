//go:build windows

package journal

import (
	"fmt"
	"math"
	"syscall"
	"unsafe"
)

// usage는 GetDiskFreeSpaceExW로 볼륨 사용량을 본다.
//
// Windows는 개발 PC용이다(운영은 Linux 어플라이언스). 의미는 statfs 쪽과 맞춘다: 사용량 =
// 전체 - **호출자가 쓸 수 있는** 여유(디스크 쿼터 반영). statfs에서 Bfree가 아니라 Bavail을
// 쓰는 것과 같은 이유다.
func (s filesystemSpace) usage() (used, capacity int64, err error) {
	path, err := syscall.UTF16PtrFromString(s.path)
	if err != nil {
		return 0, 0, fmt.Errorf("%s 경로 변환 실패: %w", s.path, err)
	}
	var freeToCaller, total, totalFree uint64
	r, _, callErr := procGetDiskFreeSpaceEx.Call(
		uintptr(unsafe.Pointer(path)),          //nolint:gosec // Win32 호출 규약
		uintptr(unsafe.Pointer(&freeToCaller)), //nolint:gosec // Win32 호출 규약
		uintptr(unsafe.Pointer(&total)),        //nolint:gosec // Win32 호출 규약
		uintptr(unsafe.Pointer(&totalFree)),    //nolint:gosec // Win32 호출 규약
	)
	if r == 0 {
		return 0, 0, fmt.Errorf("%s GetDiskFreeSpaceEx 실패: %w", s.path, callErr)
	}
	// int64를 넘으면 음수가 되어 사용률 판단이 뒤집힌다. 그런 볼륨은 없지만 막아 둔다.
	if total > math.MaxInt64 {
		total = math.MaxInt64
	}
	if freeToCaller > total {
		freeToCaller = total
	}
	return int64(total - freeToCaller), int64(total), nil
}
