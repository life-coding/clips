package app

import (
	"errors"
	"syscall"
)

// Winsock 오류 번호. syscall 패키지의 EADDRINUSE 등은 Windows에서 Winsock 값과 다른 가짜 번호라
// errors.Is로 맞지 않는다.
const (
	wsaeacces        = syscall.Errno(10013)
	wsaeaddrinuse    = syscall.Errno(10048)
	wsaeaddrnotavail = syscall.Errno(10049)
)

// isAddrInUse는 바인드 오류가 "주소 사용 중"인지 본다(409로 답한다).
func isAddrInUse(err error) bool { return errors.Is(err, wsaeaddrinuse) }

// bindReason은 바인드 오류를 사람이 읽는 이유로 줄인다(422 detail). 모르는 오류는 빈 문자열이다.
func bindReason(err error) string {
	switch {
	case errors.Is(err, wsaeacces):
		return "권한이 없다(예약·제외된 포트이거나 다른 프로세스가 독점한다)"
	case errors.Is(err, wsaeaddrnotavail):
		return "이 호스트에 없는 바인드 주소다"
	}
	return ""
}
