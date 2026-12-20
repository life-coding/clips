// UDP 수신 (RFC 5426). 데이터그램 하나가 메시지 하나다.
package recv

import (
	"context"
	"errors"
	"fmt"
	"net"
	"time"
)

// udpReadBufferBytes는 커널 수신 버퍼 크기다.
//
// 기본값으로는 2만 eps에서 커널이 데이터그램을 버린다. 8MB는 로컬 왕복
// 측정에서 커널 drop이 사라진 값이다. 측정 대상이 생성기의 상한이지
// 커널 버퍼가 아니어야 한다.
const udpReadBufferBytes = 8 << 20

func (s *Server) startUDP(ctx context.Context) error {
	addr, err := net.ResolveUDPAddr("udp", s.cfg.Bind)
	if err != nil {
		return fmt.Errorf("UDP 주소 %q: %w", s.cfg.Bind, err)
	}
	conn, err := net.ListenUDP("udp", addr)
	if err != nil {
		return fmt.Errorf("UDP %s 바인드: %w", s.cfg.Bind, err)
	}
	if err := conn.SetReadBuffer(udpReadBufferBytes); err != nil {
		// 커널 상한(net.core.rmem_max)에 걸리면 실패한다. 수신 자체는
		// 가능하므로 계속한다. 모자라면 커널 drop으로 나타난다.
		_ = err
	}

	s.mu.Lock()
	s.udpConn, s.addr = conn, conn.LocalAddr().String()
	s.mu.Unlock()

	s.wg.Add(1)
	// ctx 취소나 Close(소켓 닫기)로 끝난다.
	go func() {
		defer s.wg.Done()
		s.readUDP(ctx, conn)
	}()
	return nil
}

func (s *Server) readUDP(ctx context.Context, conn *net.UDPConn) {
	buf := make([]byte, MaxDatagramBytes)
	for {
		if ctx.Err() != nil {
			return
		}
		// 읽기 제한 시간을 두어 ctx 취소를 주기적으로 확인한다.
		if err := conn.SetReadDeadline(time.Now().Add(udpPollInterval)); err != nil {
			return
		}
		n, _, err := conn.ReadFromUDP(buf)
		if n > 0 {
			s.applyDelay(ctx)
			s.counter.Observe(buf[:n], time.Now())
		}
		if err == nil {
			continue
		}
		var netErr net.Error
		if errors.As(err, &netErr) && netErr.Timeout() {
			continue // 제한 시간은 정상이다. ctx를 다시 본다
		}
		return // 소켓이 닫혔다
	}
}

// udpPollInterval은 ctx 취소를 확인하는 주기다.
const udpPollInterval = 200 * time.Millisecond
