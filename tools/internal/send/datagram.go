// UDP 전송 (RFC 5426). 데이터그램 하나에 메시지 하나를 담는다.
package send

import (
	"context"
	"errors"
	"fmt"
	"net"
)

// udpWriteBufferBytes는 커널 송신 버퍼 크기다.
//
// 기본값(보통 수십 KB)으로 2만 eps를 보내면 ENOBUFS가 자주 난다. 4MB는
// 로컬 왕복 측정에서 ENOBUFS가 사라진 값이다.
const udpWriteBufferBytes = 4 << 20

type datagramSink struct {
	conn *net.UDPConn
	cfg  Config
	// batch는 여러 데이터그램을 시스템 호출 하나로 보내는 길이다(리눅스 sendmmsg). 없으면 nil이고
	// 데이터그램마다 write 하나로 보낸다.
	batch *mmsgBatch
}

// openDatagram은 연결형 UDP 소켓을 연다.
//
// 연결하면 목적지를 매번 넘기지 않아도 되고 커널이 경로를 한 번만 찾는다.
func openDatagram(ctx context.Context, cfg Config) (Sink, error) {
	var d net.Dialer
	d.Timeout = cfg.Timeout
	if ip := net.ParseIP(cfg.LocalAddr); ip != nil {
		d.LocalAddr = &net.UDPAddr{IP: ip}
	}
	c, err := d.DialContext(ctx, "udp", cfg.address())
	if err != nil {
		return nil, fmt.Errorf("UDP %s 연결: %w", cfg.address(), err)
	}
	conn, ok := c.(*net.UDPConn)
	if !ok {
		// 쓸 수 없는 소켓을 되돌리는 중이다. 보낸 것이 없으니 닫기 실패로
		// 사라질 이벤트도 없다.
		_ = c.Close() //nolint:errcheck // 위 주석 참고
		return nil, fmt.Errorf("UDP %s: 소켓 종류가 예상과 다르다", cfg.address())
	}
	if err := conn.SetWriteBuffer(udpWriteBufferBytes); err != nil {
		// 권한이 없거나 커널 상한이 낮으면 실패한다. 전송 자체는 가능하므로
		// 계속한다. 상한에 걸리면 ENOBUFS가 send_errors_total로 보인다.
		_ = err
	}
	return &datagramSink{conn: conn, cfg: cfg, batch: newMMsgBatch(conn)}, nil
}

// SendBatch는 프레임마다 데이터그램 하나를 보낸다.
//
// UDP는 데이터그램 경계가 메시지 경계이므로 프레이밍을 붙이지 않는다
// (RFC 5426 §3.1). 커널 버퍼가 차서 나는 ENOBUFS는 재시도하지 않고 오류로
// 센다 — 그 수가 곧 생성기의 상한이다.
func (s *datagramSink) SendBatch(ctx context.Context, frames [][]byte) (int, int64, error) {
	if s.batch != nil {
		if err := ctx.Err(); err != nil {
			return 0, 0, err
		}
		sent, total, err := s.batch.send(frames)
		if err != nil {
			return sent, total, fmt.Errorf("UDP 쓰기(sendmmsg): %w", err)
		}
		return sent, total, nil
	}
	sent, total := 0, int64(0)
	for _, f := range frames {
		if err := ctx.Err(); err != nil {
			return sent, total, err
		}
		n, err := s.conn.Write(f)
		if err != nil {
			return sent, total, fmt.Errorf("UDP 쓰기: %w", err)
		}
		sent++
		total += int64(n)
	}
	return sent, total, nil
}

func (s *datagramSink) Close() error {
	err := s.conn.Close()
	if err != nil && !errors.Is(err, net.ErrClosed) {
		return fmt.Errorf("UDP 닫기: %w", err)
	}
	return nil
}
