//go:build windows

package journal

import (
	"errors"
	"fmt"
	"os"
	"syscall"
	"unsafe"
)

// kernel32는 KnownDLLs라 실행 파일 옆의 같은 이름 DLL로 바꿔치기되지 않는다.
// golang.org/x/sys/windows를 들이지 않으려고 syscall로 직접 부른다(새 외부 의존성 없음, C5).
var (
	modKernel32            = syscall.NewLazyDLL("kernel32.dll")
	procLockFileEx         = modKernel32.NewProc("LockFileEx")
	procGetDiskFreeSpaceEx = modKernel32.NewProc("GetDiskFreeSpaceExW")
)

const (
	lockfileFailImmediately = 0x00000001
	lockfileExclusiveLock   = 0x00000002
	// errorLockViolation은 ERROR_LOCK_VIOLATION(33)이다. FAIL_IMMEDIATELY에서 이미 잠긴 경우다.
	errorLockViolation syscall.Errno = 33
)

// lockFile은 LockFileEx로 배타 잠금을 기다리지 않고 건다.
//
// 범위는 Java FileChannel.tryLock()이 Windows에서 거는 것과 같다: offset 0부터
// Long.MAX_VALUE 바이트(low 0xFFFFFFFF, high 0x7FFFFFFF, OpenJDK FileDispatcherImpl.lock0).
// Windows 바이트 범위 잠금은 겹치면 충돌하므로 범위를 맞추면 Go와 Java가 서로를 막는다.
// Windows 잠금은 핸들 단위라 같은 프로세스 안에서도 충돌하지만, 동작을 Unix와 맞추려고
// 프로세스 안 중복은 writerlock.go의 heldWriterLocks가 먼저 막는다.
func lockFile(f *os.File) error {
	var overlapped syscall.Overlapped // Offset=0, OffsetHigh=0: 잠금 시작 위치
	r, _, callErr := procLockFileEx.Call(
		f.Fd(),
		lockfileExclusiveLock|lockfileFailImmediately,
		0,
		0xFFFFFFFF,
		0x7FFFFFFF,
		uintptr(unsafe.Pointer(&overlapped)), //nolint:gosec // Win32 호출 규약. 호출 동안만 쓰인다
	)
	if r != 0 {
		return nil
	}
	if errors.Is(callErr, errorLockViolation) {
		return errLockHeld
	}
	return fmt.Errorf("LockFileEx: %w", callErr)
}
