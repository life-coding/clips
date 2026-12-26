package recv

import (
	"errors"
	"log/slog"
	"net"
	"net/netip"
	"sync"
	"time"
)

// 연결 받기의 공통 부분: 연결 수 상한(리스너 전체·출발지별)과 Accept 일시 오류 뒤 백오프. TCP syslog와 HTTP 수집이 같이 쓴다.
//
// 출발지별 상한을 따로 두는 이유: 전체 상한만 있으면 한 출발지가 연결을 다 채워 정상 장비의 연결이 모두 거절된다.

const (
	// acceptBackoffMin·Max는 Accept가 실패했을 때 쉬는 시간이다(net/http.Server와 같은 값). fd 한도(EMFILE) 같은 일시 오류는
	// 연결이 닫히면 풀리므로 리스너를 끝내지 않고 쉬었다 다시 받는다.
	acceptBackoffMin = 5 * time.Millisecond
	acceptBackoffMax = time.Second
)

// connLimiter는 리스너 하나의 열린 연결 수를 센다. 여러 고루틴이 함께 불러도 된다.
type connLimiter struct {
	total, perSource int

	mu    sync.Mutex
	open  int
	bySrc map[netip.Addr]int
}

func newConnLimiter(total, perSource int) *connLimiter {
	return &connLimiter{total: total, perSource: perSource, bySrc: map[netip.Addr]int{}}
}

// acquire는 src의 연결 하나를 받을 수 있으면 세고 true다. 상한에 닿았으면 false다.
func (l *connLimiter) acquire(src netip.Addr) bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	if l.open >= l.total || l.bySrc[src] >= l.perSource {
		return false
	}
	l.open++
	l.bySrc[src]++
	return true
}

// release는 acquire로 센 연결 하나를 뺀다.
func (l *connLimiter) release(src netip.Addr) {
	l.mu.Lock()
	defer l.mu.Unlock()
	l.open--
	if n := l.bySrc[src] - 1; n > 0 {
		l.bySrc[src] = n
	} else {
		delete(l.bySrc, src)
	}
}

// remoteAddr는 연결의 출발지 IP다(IPv4-mapped IPv6는 IPv4로). 모르면 빈 값이다 — 빈 값끼리 한 출발지로 센다.
func remoteAddr(c net.Conn) netip.Addr {
	if ap, err := netip.ParseAddrPort(c.RemoteAddr().String()); err == nil {
		return ap.Addr().Unmap().WithZone("")
	}
	return netip.Addr{}
}

// acceptBackoff는 Accept 오류 하나를 다룬다: 리스너 상태에 오류를 걸고(처음이면 로그) 다음 쉴 시간을 돌려준다.
func acceptBackoff(ep *Endpoint, log *slog.Logger, prev time.Duration, err error) time.Duration {
	next := acceptBackoffMin
	if prev > 0 {
		next = min(prev*2, acceptBackoffMax)
	}
	if ep.setAcceptError(err) {
		log.Error("리스너가 연결을 받지 못하고 있다. 쉬었다 다시 받는다", "listener", ep.Config.ID, "err", err)
	}
	return next
}

// acceptRecovered는 Accept가 다시 성공했을 때 부른다.
func acceptRecovered(ep *Endpoint, log *slog.Logger) {
	if ep.clearAcceptError() {
		log.Info("리스너가 다시 연결을 받는다", "listener", ep.Config.ID)
	}
}

// limitListener는 HTTP 수집 리스너의 연결 수 상한이다. 상한을 넘는 연결은 받자마자 닫고 센다(TCP syslog와 같다).
// Accept 오류는 리스너 상태에 반영한다. 백오프는 http.Server가 한다(일시 오류면 쉬었다 다시 Accept를 부른다).
type limitListener struct {
	net.Listener
	ep  *Endpoint
	lim *connLimiter
	log *slog.Logger
}

func (l *limitListener) Accept() (net.Conn, error) {
	for {
		c, err := l.Listener.Accept()
		if err != nil {
			if !errors.Is(err, net.ErrClosed) {
				acceptBackoff(l.ep, l.log, 0, err)
			}
			return nil, err
		}
		acceptRecovered(l.ep, l.log)
		src := remoteAddr(c)
		if !l.lim.acquire(src) {
			l.ep.Metrics.ConnRejected.Add(1)
			_ = c.Close() //nolint:errcheck // 거절하는 연결이다. 닫기 실패로 잃을 것이 없다
			continue
		}
		return &limitConn{Conn: c, lim: l.lim, src: src}, nil
	}
}

// limitConn은 닫힐 때 한 번만 상한 수를 돌려준다(http.Server가 Close를 여러 번 부를 수 있다).
type limitConn struct {
	net.Conn
	lim  *connLimiter
	src  netip.Addr
	once sync.Once
}

func (c *limitConn) Close() error {
	err := c.Conn.Close()
	c.once.Do(func() { c.lim.release(c.src) })
	return err
}
