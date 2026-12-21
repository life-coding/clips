package recv

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net"
	"net/netip"
	"os"
	"sync"
	"time"

	"github.com/life-coding/clips/services/ingest/go/internal/pipeline"
)

// maxOctetCountDigits는 RFC 6587 octet-counting MSG-LEN의 자릿수 상한이다. 메시지 상한이
// 1MiB(7자리) 이하이므로 넉넉하고, 이보다 길면 프레임이 아니다.
const maxOctetCountDigits = 10

// tcpReadChunk는 읽기 한 번의 크기다. 읽기 한 번에 들어온 완성 메시지들이 배치 하나가 된다.
const tcpReadChunk = 64 << 10

// TCP는 Syslog TCP 수신기다 (RFC 6587).
//
// 프레이밍은 메시지마다 판별한다: '숫자열 SP'로 시작하면 octet-counting(§3.4.1), 아니면
// 줄바꿈(non-transparent, §3.4.2). 한 연결에서 섞여 와도 따라간다(isOctetCounted).
//
// 역압: 배치를 파이프라인에 넘기는 Submit이 막히면 이 연결은 다음 Read를 하지 않는다.
// 커널 수신 버퍼가 차면 TCP 창이 닫혀 송신자가 느려진다 (docs/architecture.md §4.1).
type TCP struct {
	ep     *Endpoint
	ln     net.Listener
	log    *slog.Logger
	connWG sync.WaitGroup

	mu    sync.Mutex
	conns map[net.Conn]struct{}
	// drain은 정상 종료 때 연결에 남은 것을 비우는 상태다(drain.go).
	drain drainer
}

// ListenTCP는 소켓을 연다.
func ListenTCP(ep *Endpoint, log *slog.Logger) (*TCP, error) {
	ln, err := net.Listen("tcp", net.JoinHostPort(ep.Config.Bind, fmt.Sprint(ep.Config.Port)))
	if err != nil {
		return nil, fmt.Errorf("리스너 %s 열기: %w", ep.Config.ID, err)
	}
	ep.Metrics.Port = ln.Addr().(*net.TCPAddr).Port //nolint:errcheck // tcp 리스너의 주소는 항상 *TCPAddr이다
	return &TCP{ep: ep, ln: ln, log: log, conns: map[net.Conn]struct{}{}}, nil
}

// Addr는 실제로 묶인 주소다.
func (t *TCP) Addr() net.Addr { return t.ln.Addr() }

// Close는 새 연결을 막고, 열린 연결은 커널 수신 버퍼가 빌 때까지 더 읽은 뒤(drain.go, 최대 drainMax) 닫고, 연결 고루틴이
// 끝날 때까지 기다린다. 읽은 완성 메시지는 파이프라인에 넘긴 뒤 끝난다.
//
// 예전에는 열린 연결의 읽기를 바로 끊어, 커널이 이미 ACK한(송신자가 보냈다고 센) 데이터를 버렸다(ST-K3, C8 §4.1).
func (t *TCP) Close() error {
	err := t.ln.Close()
	t.drain.start(time.Now())
	t.mu.Lock()
	for c := range t.conns {
		// 읽기를 비우기 시한으로 깨운다. 연결 고루틴이 버퍼가 빌 때까지 읽고 남은 배치를 넘긴 뒤 스스로 닫는다.
		t.drain.wake(c)
	}
	t.mu.Unlock()
	t.connWG.Wait()
	return err
}

// Serve는 리스너가 닫힐 때까지 연결을 받는다.
func (t *TCP) Serve(ctx context.Context) error {
	for {
		c, err := t.ln.Accept()
		if err != nil {
			if errors.Is(err, net.ErrClosed) || ctx.Err() != nil {
				return nil
			}
			return fmt.Errorf("리스너 %s accept: %w", t.ep.Config.ID, err)
		}
		if t.ep.Metrics.Connections.Add(1) > int64(t.ep.Settings.TCPMaxConnections) {
			// 연결 수 상한(자원 고갈 방지). 세고 바로 닫는다.
			t.ep.Metrics.Connections.Add(-1)
			t.ep.Metrics.ConnRejected.Add(1)
			_ = c.Close() //nolint:errcheck // 거절하는 연결이다. 닫기 실패로 잃을 것이 없다
			continue
		}
		t.mu.Lock()
		t.conns[c] = struct{}{}
		t.mu.Unlock()
		t.connWG.Add(1)
		go t.serveConn(ctx, c)
	}
}

func (t *TCP) serveConn(ctx context.Context, c net.Conn) {
	defer t.connWG.Done()
	defer func() {
		t.mu.Lock()
		delete(t.conns, c)
		t.mu.Unlock()
		t.ep.Metrics.Connections.Add(-1)
		_ = c.Close() //nolint:errcheck // 읽기 전용 연결이다. 닫기 실패로 잃을 데이터가 없다
	}()
	var src netip.Addr
	if ap, err := netip.ParseAddrPort(c.RemoteAddr().String()); err == nil {
		src = ap.Addr().Unmap().WithZone("")
	}
	fr := newFramer(t.ep, src)
	fr.drain = &t.drain
	if err := fr.run(ctx, c); err != nil {
		t.log.Warn("TCP 연결을 끝냈다", "listener", t.ep.Config.ID, "err", err)
	}
}

// framer는 연결 하나의 RFC 6587 프레임 해석 상태다.
type framer struct {
	ep   *Endpoint
	src  netip.Addr // 연결의 출발지. 장비는 파싱 일꾼이 정한다
	now  int64      // 이번 읽기의 수신 시각. 읽기 한 번에 들어온 메시지는 같은 시각을 쓴다
	max  int
	buf  []byte // [r, w)가 아직 처리하지 않은 바이트
	r, w int

	skip    int  // octet-counting 상한 초과 프레임의 남은 바이트(버린다)
	discard bool // 줄바꿈 프레이밍 상한 초과 줄을 다음 LF까지 버리는 중

	// drain은 리스너의 비우기 상태다. 비우는 중이면 읽기 시한이 유휴 시간 대신 비우기 시한이 된다. nil이면 쓰지 않는다(시험).
	drain *drainer
}

func newFramer(ep *Endpoint, src netip.Addr) *framer {
	maxMsg := ep.Settings.SyslogMaxMessageBytes
	return &framer{ep: ep, src: src, max: maxMsg, buf: make([]byte, maxMsg+maxOctetCountDigits+1+tcpReadChunk)}
}

func (f *framer) run(ctx context.Context, c net.Conn) error {
	ep := f.ep
	for {
		if err := f.setDeadline(c, time.Now().Add(ep.Settings.TCPIdleTimeout)); err != nil {
			return err
		}
		if f.w == len(f.buf) {
			// 처리하지 못한 바이트가 버퍼를 다 채웠다. 프레임 상한 + 머리보다 크게 잡았으므로
			// 여기 오면 구현 실수다.
			return fmt.Errorf("프레임 버퍼가 찼다")
		}
		n, rerr := c.Read(f.buf[f.w:])
		f.now = time.Now().UnixMicro()
		f.w += n
		ep.Registry.Recv.Bytes.Add(uint64(n))
		b := ep.Pipeline.NewBatch(ep.Metrics)
		ferr := f.frames(b)
		if b.Len() > 0 {
			ep.Registry.Recv.Batches.Add(1)
			if err := ep.Pipeline.Submit(ctx, b); err != nil {
				return err
			}
		} else {
			ep.Pipeline.Release(b)
		}
		if ferr != nil {
			return ferr
		}
		// 남은 조각을 앞으로 당긴다.
		copy(f.buf, f.buf[f.r:f.w])
		f.w -= f.r
		f.r = 0
		if rerr != nil {
			if f.w > 0 || f.skip > 0 {
				// 연결이 프레임 중간에서 끊겼다. 잘린 메시지는 넣지 않고 센다.
				ep.Metrics.Truncated.Add(1)
			}
			// 시한 초과: 평소에는 유휴 연결, 비우는 중에는 버퍼가 비었거나 비우기 상한에 닿았다는 뜻이다. 어느 쪽이든 닫는다.
			if errors.Is(rerr, io.EOF) || errors.Is(rerr, os.ErrDeadlineExceeded) || errors.Is(rerr, net.ErrClosed) {
				return nil
			}
			return rerr
		}
	}
}

// setDeadline은 읽기 시한을 건다. 비우는 중이면 비우기 시한이다(drainer.apply).
func (f *framer) setDeadline(c net.Conn, idle time.Time) error {
	if f.drain == nil {
		return c.SetReadDeadline(idle)
	}
	return f.drain.apply(c, idle)
}

// frames는 버퍼의 완성 프레임을 배치에 넣는다. 프레이밍 오류(되돌릴 수 없는 상태)면 오류다.
func (f *framer) frames(b *pipeline.Batch) error {
	for f.r < f.w {
		if f.skip > 0 {
			n := min(f.skip, f.w-f.r)
			f.skip -= n
			f.r += n
			continue
		}
		data := f.buf[f.r:f.w]
		if f.discard {
			i := bytes.IndexByte(data, '\n')
			if i < 0 {
				f.r = f.w
				return nil
			}
			f.r += i + 1
			f.discard = false
			continue
		}
		octet, more := isOctetCounted(data)
		if more {
			return nil // 길이 칸인지 아직 알 수 없다
		}
		if octet {
			consumed, need, err := f.octet(b, data)
			if err != nil {
				return err
			}
			if need {
				return nil
			}
			f.r += consumed
			continue
		}
		i := bytes.IndexByte(data, '\n')
		if i < 0 {
			if len(data) > f.max {
				f.ep.Metrics.Oversize.Add(1)
				f.discard = true
				f.r = f.w
			}
			return nil // 줄이 아직 끝나지 않았다
		}
		if i > f.max {
			f.ep.Metrics.Oversize.Add(1) // 한 번에 다 온 긴 줄. 세고 버린다
		} else {
			f.emit(b, data[:i])
		}
		f.r += i + 1
	}
	return nil
}

// isOctetCounted는 프레임이 octet-counting('MSG-LEN SP')으로 시작하는지 본다. 첫 바이트가
// 숫자인 것만으로는 판별하지 않는다 — 줄바꿈 프레이밍으로 오는 CSV 본문(DPX)이 숫자로
// 시작한다('3`0`...'). 1~9로 시작하는 숫자열 바로 뒤에 SP가 와야 octet-counting이다.
// more가 true면 숫자만 왔고 바이트가 더 와야 판별할 수 있다.
func isOctetCounted(data []byte) (octet, more bool) {
	if data[0] < '1' || data[0] > '9' {
		return false, false
	}
	for i := 1; i < len(data) && i <= maxOctetCountDigits; i++ {
		c := data[i]
		if c == ' ' {
			return true, false
		}
		if c < '0' || c > '9' {
			return false, false
		}
	}
	return false, len(data) <= maxOctetCountDigits
}

// octet은 'MSG-LEN SP MSG' 하나를 읽는다. need가 true면 바이트가 더 와야 한다.
func (f *framer) octet(b *pipeline.Batch, data []byte) (consumed int, need bool, err error) {
	sp := bytes.IndexByte(data[:min(len(data), maxOctetCountDigits+1)], ' ')
	if sp < 0 {
		if len(data) > maxOctetCountDigits {
			return 0, false, fmt.Errorf("octet-counting 길이 칸이 %d자리를 넘는다", maxOctetCountDigits)
		}
		return 0, true, nil
	}
	length := 0
	for _, c := range data[:sp] {
		if c < '0' || c > '9' {
			return 0, false, fmt.Errorf("octet-counting 길이 칸에 숫자가 아닌 바이트가 있다")
		}
		length = length*10 + int(c-'0')
	}
	if length > f.max {
		// 상한을 넘는 프레임은 길이를 아니까 건너뛰고 다음 프레임부터 계속 읽는다.
		f.ep.Metrics.Oversize.Add(1)
		f.skip = length
		return sp + 1, false, nil
	}
	if len(data) < sp+1+length {
		return 0, true, nil
	}
	f.emit(b, data[sp+1:sp+1+length])
	return sp + 1 + length, false, nil
}

func (f *framer) emit(b *pipeline.Batch, msg []byte) {
	msg = trimEOL(msg)
	if len(msg) == 0 {
		return
	}
	f.ep.Metrics.Events.Add(1)
	f.ep.Metrics.Bytes.Add(uint64(len(msg)))
	f.ep.Registry.Recv.Events.Add(1)
	b.Add(msg, f.src, f.now)
}
