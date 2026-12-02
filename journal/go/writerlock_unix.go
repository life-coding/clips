//go:build !windows

package journal

import (
	"errors"
	"fmt"
	"io"
	"os"
	"syscall"
)

// lockFile은 파일 전체에 fcntl(F_SETLK, F_WRLCK) 잠금을 기다리지 않고 건다.
//
// Java FileChannel.tryLock()이 Linux·macOS에서 하는 것과 **같은 호출**이다(OpenJDK
// FileDispatcherImpl.lock0: F_SETLK, F_WRLCK, l_start=0, size가 Long.MAX_VALUE면 l_len=0 =
// 파일 끝까지). flock(2)이 아니라 fcntl인 이유가 이것이다. Linux에서 flock과 fcntl 잠금은
// 서로를 보지 못하므로 flock을 쓰면 Java writer를 막지 못한다.
func lockFile(f *os.File) error {
	lk := syscall.Flock_t{
		Type:   syscall.F_WRLCK,
		Whence: io.SeekStart,
		Start:  0,
		Len:    0, // 0 = 파일 끝까지(앞으로 커져도 포함)
	}
	err := syscall.FcntlFlock(f.Fd(), syscall.F_SETLK, &lk)
	switch {
	case err == nil:
		return nil
	// POSIX는 이미 잠긴 경우 EACCES 또는 EAGAIN을 허용한다. Linux는 EAGAIN, 일부 BSD는 EACCES다.
	case errors.Is(err, syscall.EAGAIN), errors.Is(err, syscall.EACCES):
		return errLockHeld
	default:
		return fmt.Errorf("fcntl(F_SETLK): %w", err)
	}
}
