package recv

import (
	"context"
	"errors"
	"fmt"
	"net"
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
	// drain은 정상 종료 때 커널 수신 버퍼를 비우는 상태다(drain.go). ST-K3은 UDP를 "커널에서 받은 뒤부터" 수신으로 센다.
	drain drainer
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

// Close는 비우기를 시작한다: Serve가 커널 수신 버퍼가 빌 때까지(최대 drainMax) 더 읽어 넘긴 뒤 소켓을 닫고 돌아온다.
// 예전에는 소켓을 바로 닫아 커널 버퍼(기본 8 MiB)에 남은 데이터그램을 버렸다. Serve를 띄운 뒤에 부른다(리스너 계약).
func (u *UDP) Close() error {
	u.drain.start(time.Now())
	u.drain.wake(u.conn)
	return nil
}

// Serve는 소켓이 닫히거나 ctx가 끝날 때까지 받는다. 고루틴 하나에서 부른다.
//
// 돌아올 때 소켓을 닫는다(정상 종료의 비우기가 끝났거나, 오류로 더 받을 수 없다).
func (u *UDP) Serve(ctx context.Context) (retErr error) {
	defer func() {
		if cerr := u.conn.Close(); cerr != nil && !errors.Is(cerr, net.ErrClosed) {
			retErr = errors.Join(retErr, cerr)
		}
	}()
	ep := u.ep
	maxMsg := ep.Settings.SyslogMaxMessageBytes
	pipe := ep.Pipeline
	b := pipe.NewBatch(ep.Metrics)

	flush := func() error {
		if b.Len() == 0 {
			return nil
		}
		ep.Registry.Recv.Batches.Add(1)
		if err := pipe.Submit(ctx, b); err != nil {
			return err
		}
		b = pipe.NewBatch(ep.Metrics)
		return u.drain.apply(u.conn, time.Time{})
	}

	for {
		// 한 바이트 더 받을 자리를 준다: 상한보다 큰 데이터그램을 잘린 채 받아들이지 않고 알아본다.
		room := b.Reserve(maxMsg + 1)
		n, from, err := u.conn.ReadFromUDPAddrPort(room)
		if err != nil {
			if errors.Is(err, os.ErrDeadlineExceeded) {
				// 비우는 중의 시한 초과는 버퍼가 비었거나 비우기 상한에 닿았다는 뜻이다. 모은 것을 넘기고 끝낸다.
				draining := u.drain.active()
				if ferr := flush(); ferr != nil || draining {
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
		// 장비는 파싱 일꾼이 그 배치의 설정 판으로 정한다(§4.6). 여기서는 출발지만 남긴다. Unmap: IPv4-mapped IPv6로 온
		// IPv4 송신자를 등록한 IPv4 주소와 같게 본다.
		src := from.Addr().Unmap().WithZone("")
		ep.Metrics.Events.Add(1)
		ep.Metrics.Bytes.Add(uint64(n))
		ep.Registry.Recv.Events.Add(1)
		ep.Registry.Recv.Bytes.Add(uint64(n))
		if b.Len() == 0 {
			if err := u.drain.apply(u.conn, time.Now().Add(udpFlushAfter)); err != nil {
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
