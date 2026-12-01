package recv

import (
	"context"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"os"
	"time"

	"github.com/life-coding/clips/services/ingest/go/internal/metrics"
)

// udpFlushAfter는 배치의 첫 메시지 뒤 이만큼 지나면 덜 찬 배치도 넘긴다. 느린 송신에서
// 지연을 이 값으로 묶는다.
const udpFlushAfter = 5 * time.Millisecond

// UDP는 Syslog UDP 수신기다 (RFC 5426: 데이터그램 하나 = 메시지 하나).
//
// UDP에는 역압이 없다. 파이프라인이 막히면 이 고루틴이 멈추고 커널 소켓 버퍼가 차서 커널이
// 버린다. 그 수는 /proc/net/udp의 drops로 센다(udp_dropped_total, docs/architecture.md §4.1).
type UDP struct {
	ep   *Endpoint
	conn *net.UDPConn
}

// ListenUDP는 소켓을 연다. Serve로 받기 시작한다.
func ListenUDP(ep *Endpoint) (*UDP, error) {
	addr, err := net.ResolveUDPAddr("udp", net.JoinHostPort(ep.Config.Bind, fmt.Sprint(ep.Config.Port)))
	if err != nil {
		return nil, fmt.Errorf("리스너 %s 주소: %w", ep.Config.ID, err)
	}
	conn, err := net.ListenUDP("udp", addr)
	if err != nil {
		return nil, fmt.Errorf("리스너 %s 열기: %w", ep.Config.ID, err)
	}
	bufBytes := ep.Config.RecvBufferBytes
	if bufBytes == 0 {
		bufBytes = ep.Settings.UDPRecvBufferBytes
	}
	if bufBytes > 0 {
		// 커널이 rmem_max로 깎을 수 있다. 실패해도 받을 수는 있으므로 기동을 막지 않는다.
		_ = conn.SetReadBuffer(bufBytes) //nolint:errcheck // 위 주석
	}
	port := conn.LocalAddr().(*net.UDPAddr).Port //nolint:errcheck // ListenUDP의 주소는 항상 *UDPAddr이다
	ep.Metrics.Port = port
	ep.Metrics.KernelDrops = func() (uint64, bool) { return metrics.UDPKernelDrops(port) }
	return &UDP{ep: ep, conn: conn}, nil
}

// Addr는 실제로 묶인 주소다(포트 0으로 열었을 때 쓴다).
func (u *UDP) Addr() net.Addr { return u.conn.LocalAddr() }

// Close는 소켓을 닫는다. Serve가 돌아온다.
func (u *UDP) Close() error { return u.conn.Close() }

// Serve는 소켓이 닫히거나 ctx가 끝날 때까지 받는다. 고루틴 하나에서 부른다.
func (u *UDP) Serve(ctx context.Context) error {
	ep := u.ep
	maxMsg := ep.Settings.SyslogMaxMessageBytes
	pipe := ep.Pipeline
	b := pipe.NewBatch(ep.Metrics)
	var lastAddr netip.Addr
	src := ep.unknown

	flush := func() error {
		if b.Len() == 0 {
			return nil
		}
		ep.Registry.Recv.Batches.Add(1)
		if err := pipe.Submit(ctx, b); err != nil {
			return err
		}
		b = pipe.NewBatch(ep.Metrics)
		return u.conn.SetReadDeadline(time.Time{})
	}

	for {
		// 한 바이트 더 받을 자리를 준다: 상한보다 큰 데이터그램을 잘린 채 받아들이지 않고 알아본다.
		room := b.Reserve(maxMsg + 1)
		n, from, err := u.conn.ReadFromUDPAddrPort(room)
		if err != nil {
			if errors.Is(err, os.ErrDeadlineExceeded) {
				if ferr := flush(); ferr != nil {
					return ferr
				}
				continue
			}
			ferr := flush()
			if errors.Is(err, net.ErrClosed) || ctx.Err() != nil {
				return ferr
			}
			return fmt.Errorf("리스너 %s 읽기: %w", ep.Config.ID, err)
		}
		if n > maxMsg {
			ep.Metrics.Oversize.Add(1)
			continue
		}
		msg := trimEOL(room[:n])
		if len(msg) == 0 {
			continue // 빈 데이터그램. 보존할 내용이 없다
		}
		// 같은 송신자가 이어 보내는 것이 보통이라 직전 주소와 같으면 표를 다시 찾지 않는다.
		if addr := from.Addr(); addr != lastAddr {
			lastAddr, src = addr, ep.Source(addr)
		}
		ep.Metrics.Events.Add(1)
		ep.Metrics.Bytes.Add(uint64(n))
		ep.Registry.Recv.Events.Add(1)
		ep.Registry.Recv.Bytes.Add(uint64(n))
		if b.Len() == 0 {
			if err := u.conn.SetReadDeadline(time.Now().Add(udpFlushAfter)); err != nil {
				return err
			}
		}
		b.Commit(len(msg), src, time.Now().UnixMicro())
		if b.Len() >= ep.Settings.BatchMaxLines {
			if err := flush(); err != nil {
				return err
			}
		}
	}
}

// trimEOL은 끝의 줄바꿈(LF, CRLF)을 벗긴다. 많은 송신기가 데이터그램 끝에 LF를 붙인다.
func trimEOL(b []byte) []byte {
	for len(b) > 0 && (b[len(b)-1] == '\n' || b[len(b)-1] == '\r') {
		b = b[:len(b)-1]
	}
	return b
}
