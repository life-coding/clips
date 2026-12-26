package app

import (
	"context"
	"errors"
	"fmt"
	"net"
	"strconv"
	"sync"
	"sync/atomic"
	"time"

	"github.com/life-coding/clips/services/ingest/go/internal/config"
	"github.com/life-coding/clips/services/ingest/go/internal/confsync"
	"github.com/life-coding/clips/services/ingest/go/internal/recv"
)

// reconcileCloseTimeout은 설정 교체로 리스너를 닫을 때 연결 고루틴을 기다리는 상한이다. 역압 중이면 Submit이 막혀
// 오래 걸릴 수 있다. 넘으면 그 리스너의 수신 ctx를 끊는다(closeListener). 시험이 줄인다.
var reconcileCloseTimeout = 30 * time.Second

// closeCancelGrace는 수신 ctx를 끊은 뒤 수신 고루틴이 끝나기를 더 기다리는 상한이다. 끊으면 Submit은 바로 풀리고 읽기는
// 비우기 시한(drainMax) 안에 끝나므로 보통 바로 끝난다. 그래도 끝나지 않으면 기다리지 않고 넘어간다 — 리스너 교체 전체를
// 붙잡지 않는 것이 고루틴 하나를 잃는 것보다 낫다.
const closeCancelGrace = 10 * time.Second

// liveListener는 리스너 하나다. 만든 뒤에는 바꾸지 않는다(닫으면 집합에서 뺀다). 열지 못한 리스너도 err와 함께 둔다 —
// 목록에서 status error로 보인다(ops-metrics.yaml ListenerStatus).
type liveListener struct {
	cfg   config.Listener
	ep    *recv.Endpoint
	addr  net.Addr
	since time.Time
	err   string
	// close는 새 입력을 막는다. Serve 고루틴은 이미 읽은 메시지를 파이프라인에 넘긴 뒤 끝나고 done을 닫는다.
	close func(ctx context.Context) error
	done  chan struct{}
	// cancel은 이 리스너의 수신 ctx(Serve·Submit)를 끊는다. 닫기가 시한을 넘을 때와 다 닫은 뒤에 부른다.
	cancel context.CancelFunc
}

// listenerSet은 리스너 집합이다.
//
// 잠금이 둘인 이유: 바꾸기(설정 교체·종료)는 ops 하나로 줄 세운다. 닫기는 연결 고루틴이 남은 배치를 넘길 때까지
// 기다리므로 역압 중에는 오래 걸릴 수 있다. 그동안에도 목록 조회는 mu만 잡고 바로 답한다.
type listenerSet struct {
	ops sync.Mutex // 교체·종료를 줄 세운다. mu보다 먼저 잡는다
	// stopping은 Stop이 ops를 잡은 채 세운다. 그 뒤로 리스너를 열지 않는다.
	stopping atomic.Bool

	mu    sync.RWMutex
	byID  map[string]*liveListener
	order []string // 목록 순서(연 순서)
}

func (s *listenerSet) init() { s.byID = map[string]*liveListener{} }

func (s *listenerSet) get(id string) *liveListener {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return s.byID[id]
}

// list는 연 순서대로 돌려준다.
func (s *listenerSet) list() []*liveListener {
	s.mu.RLock()
	defer s.mu.RUnlock()
	out := make([]*liveListener, 0, len(s.order))
	for _, id := range s.order {
		out = append(out, s.byID[id])
	}
	return out
}

func (s *listenerSet) put(l *liveListener) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if _, ok := s.byID[l.cfg.ID]; !ok {
		s.order = append(s.order, l.cfg.ID)
	}
	s.byID[l.cfg.ID] = l
}

func (s *listenerSet) remove(id string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	delete(s.byID, id)
	for i, x := range s.order {
		if x == id {
			s.order = append(s.order[:i:i], s.order[i+1:]...)
			break
		}
	}
}

// sameTransport는 소켓을 다시 열지 않아도 되는가다(이름만 바뀌었다).
func sameTransport(a, b config.Listener) bool {
	return a.Protocol == b.Protocol && a.Bind == b.Bind && a.Port == b.Port && a.RecvBufferBytes == b.RecvBufferBytes &&
		a.TLSProfile == b.TLSProfile
}

// Reconcile은 열린 리스너를 want에 맞춘다(docs/spec/ingest-config.md §4.6): 뺄 것과 바꿀 것을 먼저 닫고, 더할 것과
// 바꿀 것을 연다. 같은 포트의 설정을 바꾸면 닫고 다시 연다 — 그 짧은 빈틈의 UDP는 커널이 버리고 udp_dropped_total로
// 센다(IC-N2의 예외). 열지 못한 리스너는 error 상태로 남기고 돌려준다 — 스냅샷 실패가 아니다.
//
// confsync.Client 고루틴 하나에서만 불린다(Target).
func (a *App) Reconcile(ctx context.Context, want []config.Listener) []confsync.ListenerError {
	a.listeners.ops.Lock()
	defer a.listeners.ops.Unlock()
	if a.listeners.stopping.Load() {
		return nil
	}
	if maxN := a.cfg.Ingest.ListenersMax; len(want) > maxN {
		a.log.Warn("켜진 리스너가 상한을 넘어 뒤의 것은 열지 않는다", "want", len(want), "max", maxN)
	}
	wantByID := map[string]config.Listener{}
	for i, l := range want {
		if i >= a.cfg.Ingest.ListenersMax {
			break
		}
		wantByID[l.ID] = l
	}
	// 1. 뺄 것·바꿀 것을 닫는다(같은 포트를 새 설정으로 열 수 있게 먼저).
	for _, ll := range a.listeners.list() {
		w, keep := wantByID[ll.cfg.ID]
		if keep && ll.err == "" && sameTransport(ll.cfg, w) {
			continue
		}
		if ll.err != "" {
			a.listeners.remove(ll.cfg.ID)
			continue
		}
		cctx, cancel := context.WithTimeout(ctx, reconcileCloseTimeout)
		if err := a.closeListener(cctx, ll); err != nil {
			a.log.Error("설정 교체 중 리스너를 닫다가 오류가 났다", "id", ll.cfg.ID, "err", err)
		}
		cancel()
	}
	// 2. 더할 것·바꿀 것을 연다(want 순서대로).
	var errs []confsync.ListenerError
	for i, l := range want {
		if i >= a.cfg.Ingest.ListenersMax {
			errs = append(errs, confsync.ListenerError{ListenerID: l.ID,
				Error: fmt.Sprintf("리스너 수 상한 %d(%s)을 넘어 열지 않았다", a.cfg.Ingest.ListenersMax, config.KeyListenersMax)})
			continue
		}
		if cur := a.listeners.get(l.ID); cur != nil {
			if cur.cfg.Name != l.Name {
				nl := *cur
				nl.cfg.Name = l.Name
				a.listeners.put(&nl)
			}
			continue
		}
		if _, err := a.openListener(l); err != nil {
			msg := openError(l, err)
			a.log.Warn("리스너를 열지 못했다", "id", l.ID, "protocol", l.Protocol, "port", l.Port, "err", err)
			a.listeners.put(&liveListener{cfg: l, err: msg})
			errs = append(errs, confsync.ListenerError{ListenerID: l.ID, Error: msg})
		}
	}
	return errs
}

func openError(l config.Listener, err error) string {
	where := l.Protocol + " " + net.JoinHostPort(l.Bind, strconv.Itoa(l.Port))
	switch {
	case l.Protocol == "tls":
		return "tls 리스너는 단계 2 범위다(IC-D9)"
	case isAddrInUse(err):
		return where + ": 포트를 다른 프로세스가 쓰고 있다"
	}
	if reason := bindReason(err); reason != "" {
		return where + ": " + reason
	}
	return where + ": 소켓을 열지 못했다"
}

// openListener는 소켓을 열고 받기 시작한다. 호출자는 listeners.ops를 잡고 있다.
// 실패하면 아무것도 남기지 않는다(열린 소켓·카운터·집합 항목 없음).
func (a *App) openListener(l config.Listener) (*liveListener, error) {
	ep := recv.NewEndpoint(l, a.cfg.Ingest, a.registry, a.pipe)
	// 리스너마다 수신 ctx를 따로 둔다: 역압으로 닫기가 끝나지 않을 때 이 리스너의 Submit만 끊는다(다른 리스너는 계속 받는다).
	rctx, cancel := context.WithCancel(a.recvCtx)
	ll := &liveListener{cfg: l, ep: ep, done: make(chan struct{}), cancel: cancel}
	var serve func() error
	switch l.Protocol {
	case "udp":
		u, err := recv.ListenUDP(ep)
		if err != nil {
			cancel()
			return nil, err
		}
		ll.addr, ll.close = u.Addr(), func(context.Context) error { return u.Close() }
		serve = func() error { return u.Serve(rctx) }
	case "tcp":
		t, err := recv.ListenTCP(ep, a.log)
		if err != nil {
			cancel()
			return nil, err
		}
		ll.addr, ll.close = t.Addr(), func(context.Context) error { return t.Close() }
		serve = func() error { return t.Serve(rctx) }
	case "http":
		h, err := recv.ListenHTTP(ep, a.log)
		if err != nil {
			cancel()
			return nil, err
		}
		ll.addr, ll.close = h.Addr(), h.Close
		serve = h.Serve
	default:
		cancel()
		return nil, fmt.Errorf("리스너 %s: 지원하지 않는 protocol %q", l.ID, l.Protocol)
	}
	ll.since = time.Now().UTC()
	a.goServe(func() error {
		defer close(ll.done)
		return serve()
	})
	a.registry.AddListener(ep.Metrics)
	a.listeners.put(ll)
	a.log.Info("리스너를 열었다", "id", l.ID, "protocol", l.Protocol, "addr", ll.addr.String())
	return ll, nil
}

// closeListener는 리스너를 닫고 Serve가 이미 읽은 메시지를 파이프라인에 넘길 때까지(ctx까지) 기다린 뒤
// 집합과 지표에서 뺀다. 호출자는 listeners.ops를 잡고 있다.
//
// ctx가 먼저 끝나면(역압으로 파이프라인이 받지 못한다) 이 리스너의 수신 ctx를 끊는다 — 넘기지 못한 배치는 잃지만 설정 교체와
// 종료가 끝없이 멈추지 않는다. TCP는 송신자가 보냈다고 센 데이터일 수 있어 오류로 남긴다.
func (a *App) closeListener(ctx context.Context, ll *liveListener) error {
	if ll.close == nil { // 열지 못한 리스너
		a.listeners.remove(ll.cfg.ID)
		return nil
	}
	err := ll.close(ctx)
	select {
	case <-ll.done:
	case <-ctx.Done():
		ll.cancel()
		err = errors.Join(err, fmt.Errorf("리스너 %s: 시한 안에 수신을 끝내지 못해 넘기지 못한 입력을 버리고 닫았다: %w", ll.cfg.ID, ctx.Err()))
		t := time.NewTimer(closeCancelGrace)
		select {
		case <-ll.done:
		case <-t.C:
			err = errors.Join(err, fmt.Errorf("리스너 %s: 수신을 끊은 뒤에도 수신 고루틴이 끝나지 않았다", ll.cfg.ID))
		}
		t.Stop()
	}
	ll.cancel()
	a.listeners.remove(ll.cfg.ID)
	a.registry.RemoveListener(ll.ep.Metrics)
	a.log.Info("리스너를 닫았다", "id", ll.cfg.ID, "protocol", ll.cfg.Protocol, "addr", ll.addr.String())
	return err
}

// closeAllListeners는 종료 때 모든 리스너를 닫고, 그 뒤로 설정 교체가 새로 열지 못하게 한다.
func (a *App) closeAllListeners(ctx context.Context) error {
	a.listeners.ops.Lock()
	defer a.listeners.ops.Unlock()
	a.listeners.stopping.Store(true)
	var errs []error
	for _, ll := range a.listeners.list() {
		errs = append(errs, a.closeListener(ctx, ll))
	}
	return errors.Join(errs...)
}

// isLoopback은 주소가 루프백 IP에 묶였는지 본다. 모든 인터페이스(0.0.0.0, ::)는 루프백이 아니다.
func isLoopback(addr net.Addr) bool {
	tcp, ok := addr.(*net.TCPAddr)
	return ok && tcp.IP.IsLoopback()
}
