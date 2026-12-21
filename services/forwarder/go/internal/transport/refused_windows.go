package transport

import (
	"errors"
	"syscall"
)

// wsaeconnrefused는 Winsock의 "연결 거부"다. syscall.ECONNREFUSED는 Windows에서 Winsock 값과 다른 번호라
// errors.Is로 맞지 않는다(services/ingest/go/internal/app/sockerr_windows.go와 같은 이유).
const wsaeconnrefused = syscall.Errno(10061)

func isConnRefused(err error) bool {
	return errors.Is(err, wsaeconnrefused) || errors.Is(err, syscall.ECONNREFUSED)
}
