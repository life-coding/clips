package app

import (
	"context"
	"errors"
	"fmt"
	"net"
	"sync"
	"sync/atomic"
	"time"

	"github.com/life-coding/clips/services/ingest/go/internal/config"
	"github.com/life-coding/clips/services/ingest/go/internal/recv"
)

// liveListener는 열려 있는 리스너 하나다. 만든 뒤에는 바꾸지 않는다(닫으면 집합에서 뺀다).
type liveListener struct {
	cfg   config.Listener
	ep    *recv.Endpoint
	addr  net.Addr
	since time.Time
	// close는 새 입력을 막는다. Serve 고루틴은 이미 읽은 메시지를 파이프라인에 넘긴 뒤 끝나고 done을 닫는다.
	close func(ctx context.Context) error
	done  chan struct{}
}

// listenerSet은 열린 리스너 집합이다.
//
// 잠금이 둘인 이유: 추가·중지는 ops 하나로 줄 세운다(같은 포트를 두 요청이 동시에 열지 않게,
// ops-metrics.yaml POST /internal/listeners "동시성"). 중지는 연결 고루틴이 남은 배치를 넘길 때까지
// 기다리므로 역압 중에는 오래 걸릴 수 있다. 그동안에도 목록 조회는 mu만 잡고 바로 답한다.
type listenerSet struct {
	ops sync.Mutex // 추가·중지·종료를 줄 세운다. mu보다 먼저 잡는다
	// stopping은 Stop이 ops를 잡은 채 세운다. 그 뒤로 리스너를 열지 않는다. 값 검사 전에 잠금 없이도
	// 읽으므로(503을 먼저 내려고) 원자 값이다.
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

func (s *listenerSet) count() int {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return len(s.order)
}

func (s *listenerSet) add(l *liveListener) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.byID[l.cfg.ID] = l
	s.order = append(s.order, l.cfg.ID)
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

// openListener는 소켓을 열고 받기 시작한다. 호출자는 listeners.ops를 잡고 있거나(API) 기동 중이다.
// 실패하면 아무것도 남기지 않는다(열린 소켓·카운터·집합 항목 없음).
func (a *App) openListener(l config.Listener) (*liveListener, error) {
	ep, err := recv.NewEndpoint(a.catalog, l, a.cfg.Ingest, a.cfg.Devices, a.registry, a.pipe)
	if err != nil {
		return nil, err
	}
	ll := &liveListener{cfg: l, ep: ep, done: make(chan struct{})}
	var serve func() error
	switch l.Protocol {
	case "udp":
		u, err := recv.ListenUDP(ep)
		if err != nil {
			return nil, err
		}
		ll.addr, ll.close = u.Addr(), func(context.Context) error { return u.Close() }
		serve = func() error { return u.Serve(a.serveCtx) }
	case "tcp":
		t, err := recv.ListenTCP(ep, a.log)
		if err != nil {
			return nil, err
		}
		ll.addr, ll.close = t.Addr(), func(context.Context) error { return t.Close() }
		serve = func() error { return t.Serve(a.serveCtx) }
	case "http":
		h, err := recv.ListenHTTP(ep, a.log)
		if err != nil {
			return nil, err
		}
		ll.addr, ll.close = h.Addr(), h.Close
		serve = h.Serve
	default:
		// config.Parse와 리스너 API가 먼저 거른다. 여기 오면 구현 실수다.
		return nil, fmt.Errorf("리스너 %s: 지원하지 않는 protocol %q", l.ID, l.Protocol)
	}
	ll.since = time.Now().UTC()
	a.goServe(func() error {
		defer close(ll.done)
		return serve()
	})
	a.registry.AddListener(ep.Metrics)
	a.listeners.add(ll)
	a.log.Info("리스너를 열었다", "id", l.ID, "protocol", l.Protocol, "addr", ll.addr.String(), "device_type", l.DeviceType)
	return ll, nil
}

// closeListener는 리스너를 닫고 Serve가 이미 읽은 메시지를 파이프라인에 넘길 때까지(ctx까지) 기다린 뒤
// 집합과 지표에서 뺀다. 호출자는 listeners.ops를 잡고 있다.
func (a *App) closeListener(ctx context.Context, ll *liveListener) error {
	err := ll.close(ctx)
	select {
	case <-ll.done:
	case <-ctx.Done():
		err = errors.Join(err, fmt.Errorf("리스너 %s: 수신 고루틴이 끝나기를 기다리다 멈췄다: %w", ll.cfg.ID, ctx.Err()))
	}
	a.listeners.remove(ll.cfg.ID)
	a.registry.RemoveListener(ll.ep.Metrics)
	a.log.Info("리스너를 닫았다", "id", ll.cfg.ID, "protocol", ll.cfg.Protocol, "addr", ll.addr.String())
	return err
}

// closeAllListeners는 종료 때 모든 리스너를 닫고, 그 뒤로 리스너 API가 새로 열지 못하게 한다.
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
