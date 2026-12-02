//go:build !windows

package app

import (
	"errors"
	"syscall"
)

// isAddrInUse는 바인드 오류가 "주소 사용 중"인지 본다(409로 답한다).
func isAddrInUse(err error) bool { return errors.Is(err, syscall.EADDRINUSE) }

// bindReason은 바인드 오류를 사람이 읽는 이유로 줄인다(422 detail). 모르는 오류는 빈 문자열이다.
func bindReason(err error) string {
	switch {
	case errors.Is(err, syscall.EACCES), errors.Is(err, syscall.EPERM):
		return "권한이 없다(특권 포트 등)"
	case errors.Is(err, syscall.EADDRNOTAVAIL):
		return "이 호스트에 없는 바인드 주소다"
	}
	return ""
}
