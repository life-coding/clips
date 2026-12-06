//go:build linux && (amd64 || arm64)

// UDP 데이터그램 여러 개를 시스템 호출 하나(sendmmsg(2))로 보낸다 (B3).
//
// B1 측정에서 UDP가 TCP의 1/3이었던 이유는 데이터그램마다 write 하나였기 때문이다. WSL에서는 그 차이가 더
// 커서 워커 하나로 10만 EPS를 채우지 못했다(약 9.9만에서 밀림이 쌓였다). 배치 하나(기본 256)를 한 번에
// 넘기면 시스템 호출 수가 1/256이 된다. 데이터그램 경계·순서는 그대로다(RFC 5426 §3.1: 메시지 하나 =
// 데이터그램 하나). 새 의존성 없이 표준 syscall만 쓰고, 구조체 모양이 확인된 64비트 리눅스에서만 켠다.
package send

import (
	"errors"
	"net"
	"syscall"
	"unsafe"
)

// mmsghdr는 struct mmsghdr다(64비트 리눅스: msghdr 56바이트 + msg_len 4 + 정렬 4).
type mmsghdr struct {
	hdr syscall.Msghdr
	n   uint32
	_   [4]byte
}

// maxMMsg는 sendmmsg 한 번에 넘기는 상한이다(커널 UIO_MAXIOV = 1024).
const maxMMsg = 1024

// mmsgBatch는 sendmmsg용 재사용 버퍼다. Sink 하나(goroutine 하나) 전용이라 스레드 안전하지 않다.
type mmsgBatch struct {
	raw  syscall.RawConn
	hdrs []mmsghdr
	iovs []syscall.Iovec
}

func newMMsgBatch(conn *net.UDPConn) *mmsgBatch {
	raw, err := conn.SyscallConn()
	if err != nil {
		return nil // 데이터그램마다 write로 보낸다
	}
	return &mmsgBatch{raw: raw}
}

// send는 frames를 순서대로 보낸다. 돌려주는 값은 끝까지 나간 데이터그램 수와 바이트다.
// 이벤트마다 할당하지 않는다: 머리·iovec 슬라이스는 배치 크기만큼 한 번 늘린 뒤 재사용한다.
func (b *mmsgBatch) send(frames [][]byte) (int, int64, error) {
	if cap(b.hdrs) < len(frames) {
		b.hdrs = make([]mmsghdr, len(frames))
		b.iovs = make([]syscall.Iovec, len(frames))
	}
	hdrs, iovs := b.hdrs[:len(frames)], b.iovs[:len(frames)]
	var empty byte
	for i, f := range frames {
		if len(f) == 0 {
			iovs[i].Base = &empty
		} else {
			iovs[i].Base = &f[0]
		}
		iovs[i].Len = uint64(len(f))
		hdrs[i] = mmsghdr{}
		hdrs[i].hdr.Iov = &iovs[i]
		hdrs[i].hdr.Iovlen = 1
	}
	sent := 0
	var total int64
	var opErr error
	for sent < len(frames) && opErr == nil {
		chunk := hdrs[sent:]
		if len(chunk) > maxMMsg {
			chunk = chunk[:maxMMsg]
		}
		var n int
		werr := b.raw.Write(func(fd uintptr) bool {
			// mmsghdr 배열의 주소를 커널에 넘긴다. chunk는 이 호출 동안 살아 있다(b.hdrs가 잡고 있다).
			r, _, e := syscall.Syscall6(sysSendmmsg, fd, uintptr(unsafe.Pointer(&chunk[0])), uintptr(len(chunk)), 0, 0, 0) //nolint:gosec // 위 주석: sendmmsg(2) 인자 전달에 필요하다
			switch {
			case e == syscall.EAGAIN:
				return false // 송신 버퍼가 찼다. 쓸 수 있을 때까지 기다린다(Go 폴러)
			case e == syscall.EINTR:
				return false
			case e != 0:
				opErr = e
				return true
			}
			n = int(r)
			return true
		})
		if werr != nil {
			return sent, total, werr
		}
		for i := 0; i < n; i++ {
			total += int64(chunk[i].n)
		}
		sent += n
		if n == 0 && opErr == nil {
			opErr = errors.New("sendmmsg가 아무것도 보내지 않았다")
		}
	}
	return sent, total, opErr
}
