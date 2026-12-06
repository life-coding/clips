//go:build !(linux && (amd64 || arm64))

package send

import "net"

// mmsgBatch는 sendmmsg가 없는 플랫폼의 자리다. newMMsgBatch가 nil을 돌려주면 데이터그램마다
// write 하나로 보낸다(mmsg_linux.go 참고).
type mmsgBatch struct{}

func newMMsgBatch(*net.UDPConn) *mmsgBatch { return nil }

func (*mmsgBatch) send([][]byte) (int, int64, error) { return 0, 0, nil }
