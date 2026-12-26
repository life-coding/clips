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
//
// 닫기: Close는 새 연결을 막고 비우기를 시작할 뿐 기다리지 않는다. Serve는 연결 고루틴이 모두 끝난 뒤 돌아온다. 역압으로 Submit이
// 막혀 끝나지 않으면 부르는 쪽이 Serve의 ctx를 끊는다 — 막힌 Submit과 읽기가 풀려 연결이 끝난다(그 연결의 남은 배치는 잃는다).
// 예전에는 Close가 연결 고루틴을 시한 없이 기다려, 역압 중 설정 교체·종료가 끝나지 않았다.
type TCP struct {
	ep  *Endpoint
	ln  net.Listener
	log *slog.Logger
	lim *connLimiter
	// connWG는 연결 고루틴이다. Add는 Serve 고루틴만 하고 Wait도 Serve가 돌아오기 전에 하므로 둘이 겹치지 않는다.
	connWG sync.WaitGroup
	// closing은 Close가 닫는다. Accept 오류 뒤 쉬는 Serve를 깨운다.
	closing chan struct{}

	mu     sync.Mutex
	closed bool
	conns  map[net.Conn]struct{}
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
	return newTCP(ep, ln, log), nil
}

func newTCP(ep *Endpoint, ln net.Listener, log *slog.Logger) *TCP {
	return &TCP{ep: ep, ln: ln, log: log, lim: newConnLimiter(ep.Settings.TCPMaxConnections, ep.Settings.TCPMaxConnectionsPerSource),
		closing: make(chan struct{}), conns: map[net.Conn]struct{}{}}
}

// Addr는 실제로 묶인 주소다.
func (t *TCP) Addr() net.Addr { return t.ln.Addr() }

// Close는 새 연결을 막고, 열린 연결이 커널 수신 버퍼가 빌 때까지 더 읽은 뒤(drain.go, 최대 drainMax) 닫게 한다. 기다리지 않는다 —
// 연결이 다 끝나면 Serve가 돌아온다. 두 번 불러도 된다.
//
// 열린 연결의 읽기를 바로 끊지 않는 이유: 커널이 이미 ACK한(송신자가 보냈다고 센) 데이터를 버리게 된다(ST-K3, C8 §4.1).
func (t *TCP) Close() error {
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.closed {
		return nil
	}
	t.closed = true
	close(t.closing)
	err := t.ln.Close()
	t.drain.start(time.Now())
	for c := range t.conns {
		// 읽기를 비우기 시한으로 깨운다. 연결 고루틴이 버퍼가 빌 때까지 읽고 남은 배치를 넘긴 뒤 스스로 닫는다.
		t.drain.wake(c)
	}
	return err
}

// Serve는 리스너가 닫힐 때까지 연결을 받고, 연결 고루틴이 모두 끝난 뒤 돌아온다. ctx가 끝나면 연결 고루틴의 Submit과 읽기가
// 풀린다. 고루틴 하나에서 한 번 부른다.
//
// Accept가 실패하면(fd 한도 EMFILE 같은 일시 오류) 리스너를 끝내지 않고 쉬었다 다시 받는다. 그동안 리스너는 오류 상태로
// 보인다(Endpoint.AcceptError). 예전에는 Serve가 그냥 끝나 리스너가 listening으로 보이면서 조용히 멈췄다.
func (t *TCP) Serve(ctx context.Context) error {
	defer t.connWG.Wait()
	var backoff time.Duration
	for {
		c, err := t.ln.Accept()
		if err != nil {
			if errors.Is(err, net.ErrClosed) || ctx.Err() != nil {
				return nil
			}
			backoff = acceptBackoff(t.ep, t.log, backoff, err)
			timer := time.NewTimer(backoff)
			select {
			case <-timer.C:
				continue
			case <-t.closing:
			case <-ctx.Done():
			}
			timer.Stop()
			return nil
		}
		if backoff != 0 {
			backoff = 0
			acceptRecovered(t.ep, t.log)
		}
		src := remoteAddr(c)
		if !t.admit(c, src) {
			_ = c.Close() //nolint:errcheck // 거절하는 연결이다. 닫기 실패로 잃을 것이 없다
			continue
		}
		go t.serveConn(ctx, c, src)
	}
}

// admit은 연결 수 상한(리스너 전체·출발지별, 자원 고갈 방지) 안이면 연결을 등록한다. 넘으면 세고 false다.
func (t *TCP) admit(c net.Conn, src netip.Addr) bool {
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.closed {
		return false // Close와 Accept가 겹쳤다. 비우기 대상이 아니므로 받지 않는다
	}
	if !t.lim.acquire(src) {
		t.ep.Metrics.ConnRejected.Add(1)
		return false
	}
	t.ep.Metrics.Connections.Add(1)
	t.conns[c] = struct{}{}
	t.connWG.Add(1)
	return true
}

func (t *TCP) serveConn(ctx context.Context, c net.Conn, src netip.Addr) {
	defer t.connWG.Done()
	defer func() {
		t.mu.Lock()
		delete(t.conns, c)
		t.mu.Unlock()
		t.lim.release(src)
		t.ep.Metrics.Connections.Add(-1)
		_ = c.Close() //nolint:errcheck // 읽기 전용 연결이다. 닫기 실패로 잃을 데이터가 없다
	}()
	// ctx가 끝나면 막힌 읽기를 깨운다(Submit은 ctx로 풀린다). 연결마다 한 번이지 메시지마다가 아니다.
	stop := context.AfterFunc(ctx, func() {
		_ = c.SetReadDeadline(time.Now()) //nolint:errcheck // 이미 닫힌 연결이면 읽기도 이미 끝났다
	})
	defer stop()
	fr := newFramer(t.ep, src)
	fr.drain = &t.drain
	if err := fr.run(ctx, c); err != nil && ctx.Err() == nil {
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

	// lastFrame은 마지막으로 프레임 하나를 끝낸 시각(처음에는 연결 시각)이다. 읽기 시한은 이 시각 + 유휴 시간이다 — 바이트가
	// 와도 프레임이 끝나지 않으면 시한이 늦춰지지 않는다(조금씩 보내 연결을 붙잡는 것을 막는다). framed는 이번 읽기에서
	// 프레임이 하나라도 끝났는가다(상한 초과로 버린 프레임 포함).
	lastFrame time.Time
	framed    bool

	// drain은 리스너의 비우기 상태다. 비우는 중이면 읽기 시한이 유휴 시간 대신 비우기 시한이 된다. nil이면 쓰지 않는다(시험).
	drain *drainer
}

func newFramer(ep *Endpoint, src netip.Addr) *framer {
	maxMsg := ep.Settings.SyslogMaxMessageBytes
	return &framer{ep: ep, src: src, max: maxMsg, buf: make([]byte, maxMsg+maxOctetCountDigits+1+tcpReadChunk)}
}

func (f *framer) run(ctx context.Context, c net.Conn) error {
	ep := f.ep
	f.lastFrame = time.Now()
	for {
		if err := f.setDeadline(c, f.lastFrame.Add(ep.Settings.TCPIdleTimeout)); err != nil {
			return err
		}
		// 시한을 건 뒤에 본다: 그 사이 ctx가 끝났으면 여기서 끝내고, 이 뒤에 끝나면 serveConn의 AfterFunc가 건 시한이 위의
		// 시한을 덮어 읽기가 깨어난다.
		if ctx.Err() != nil {
			return nil
		}
		if f.w == len(f.buf) {
			// 처리하지 못한 바이트가 버퍼를 다 채웠다. 프레임 상한 + 머리보다 크게 잡았으므로
			// 여기 오면 구현 실수다.
			return fmt.Errorf("프레임 버퍼가 찼다")
		}
		n, rerr := c.Read(f.buf[f.w:])
		now := time.Now()
		f.now = now.UnixMicro()
		f.w += n
		ep.Registry.Recv.Bytes.Add(uint64(n))
		b := ep.Pipeline.NewBatch(ep.Metrics)
		ferr := f.frames(b)
		if f.framed {
			f.lastFrame, f.framed = now, false
		}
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
			// 시한 초과: 평소에는 유휴 연결(완성 프레임 없이 유휴 시간이 지났다), 비우는 중에는 버퍼가 비었거나 비우기 상한에 닿았다는 뜻이다. 어느 쪽이든 닫는다.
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
			f.framed = f.framed || f.skip == 0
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
			f.framed = true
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
		f.framed = true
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
	f.framed = true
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
