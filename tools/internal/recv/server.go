// 수신 서버. UDP/TCP/TLS/HTTP를 받는다.
package recv

import (
	"context"
	"crypto/tls"
	"fmt"
	"math/rand/v2"
	"net"
	"sync"
	"time"

	"github.com/life-coding/clips/tools/internal/opsapi"
)

// Framing은 TCP·TLS 프레이밍이다. FramingAuto는 첫 바이트로 판별한다
// (RFC 6587: octet-counting은 숫자로 시작한다).
type Framing string

const (
	FramingAuto          Framing = "auto"
	FramingOctetCounting Framing = "octet-counting"
	FramingNewline       Framing = "newline"
)

// Framings는 Framing의 값 전부다.
var Framings = []Framing{FramingAuto, FramingOctetCounting, FramingNewline}

// Config는 수신 설정이다.
type Config struct {
	Protocol opsapi.Protocol
	Bind     string // host:port
	Framing  Framing

	// TLSCertFile/TLSKeyFile이 비어 있으면 자체 서명 인증서를 만들어 쓴다.
	TLSCertFile string
	TLSKeyFile  string
	// SelfSignedCertOut이 있으면 만든 인증서를 PEM으로 저장한다. 클라이언트가
	// 이 파일을 신뢰 목록에 넣어 쓴다(검증을 끄지 않는다).
	SelfSignedCertOut string
	// SelfSignedHosts는 자체 서명 인증서에 넣을 이름이다.
	SelfSignedHosts []string

	// Delay는 응답·읽기를 늦춘다. 느린 대상 흉내(forwarder 테스트)다.
	Delay time.Duration
	// FailRate는 이 비율로 실패를 흉내낸다. HTTP는 503, 스트림은 연결 끊기다.
	FailRate float64

	// HTTPPath가 비어 있으면 모든 경로를 받는다.
	HTTPPath string
}

// Server는 수신 서버 하나다.
//
// Start로 시작하고 Close로 멈춘다. Counter는 스레드 안전하므로 돌고 있는 동안
// 읽어도 된다.
type Server struct {
	cfg     Config
	counter *Counter

	mu       sync.Mutex
	listener net.Listener
	udpConn  *net.UDPConn
	addr     string

	wg   sync.WaitGroup
	rng  *rand.Rand
	rngM sync.Mutex
}

// NewServer는 수신 서버를 만든다.
func NewServer(cfg Config, counter *Counter) (*Server, error) {
	if cfg.Framing == "" {
		cfg.Framing = FramingAuto
	}
	if cfg.FailRate < 0 || cfg.FailRate > 1 {
		return nil, fmt.Errorf("fail-rate는 0~1이어야 한다: %v", cfg.FailRate)
	}
	// 실패 흉내는 통계용이라 암호학적 난수가 필요 없다 (docs/coding-rules.md §3.6).
	//nolint:gosec // 실패 흉내용 분포. 암호학적 난수가 필요하지 않다 (docs/coding-rules.md §3.6)
	return &Server{cfg: cfg, counter: counter, rng: rand.New(rand.NewPCG(1, 1))}, nil
}

// Addr는 실제로 바인드된 주소다. Start 뒤에만 유효하다.
func (s *Server) Addr() string {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.addr
}

// Start는 수신을 시작한다.
//
// 돌아온 뒤에도 goroutine이 돈다. ctx가 끝나거나 Close를 부르면 끝난다.
func (s *Server) Start(ctx context.Context) error {
	switch s.cfg.Protocol {
	case opsapi.ProtocolUDP:
		return s.startUDP(ctx)
	case opsapi.ProtocolTCP:
		return s.startStream(ctx, nil)
	case opsapi.ProtocolTLS:
		conf, err := s.tlsConfig()
		if err != nil {
			return err
		}
		return s.startStream(ctx, conf)
	case opsapi.ProtocolHTTP:
		return s.startHTTP(ctx)
	default:
		return fmt.Errorf("수신 프로토콜 %q를 모른다 (쓸 수 있는 값: %v)", s.cfg.Protocol, opsapi.Protocols)
	}
}

// Close는 수신을 멈추고 goroutine이 끝날 때까지 기다린다.
func (s *Server) Close() error {
	s.mu.Lock()
	ln, udp := s.listener, s.udpConn
	s.listener, s.udpConn = nil, nil
	s.mu.Unlock()

	var err error
	if ln != nil {
		err = ln.Close()
	}
	if udp != nil {
		if cerr := udp.Close(); err == nil {
			err = cerr
		}
	}
	s.wg.Wait()
	if err != nil {
		return fmt.Errorf("수신 종료: %w", err)
	}
	return nil
}

// shouldFail은 이번 요청을 실패 처리할지 정한다.
func (s *Server) shouldFail() bool {
	if s.cfg.FailRate <= 0 {
		return false
	}
	s.rngM.Lock()
	defer s.rngM.Unlock()
	return s.rng.Float64() < s.cfg.FailRate
}

// applyDelay는 느린 대상을 흉내낸다. ctx가 끝나면 바로 돌아온다.
func (s *Server) applyDelay(ctx context.Context) {
	if s.cfg.Delay <= 0 {
		return
	}
	timer := time.NewTimer(s.cfg.Delay)
	defer timer.Stop()
	select {
	case <-ctx.Done():
	case <-timer.C:
	}
}

func (s *Server) tlsConfig() (*tls.Config, error) {
	if s.cfg.TLSCertFile != "" || s.cfg.TLSKeyFile != "" {
		if s.cfg.TLSCertFile == "" || s.cfg.TLSKeyFile == "" {
			return nil, fmt.Errorf("--tls-cert와 --tls-key는 함께 주어야 한다")
		}
		cert, err := tls.LoadX509KeyPair(s.cfg.TLSCertFile, s.cfg.TLSKeyFile)
		if err != nil {
			return nil, fmt.Errorf("TLS 인증서 읽기: %w", err)
		}
		return &tls.Config{Certificates: []tls.Certificate{cert}, MinVersion: tls.VersionTLS12}, nil
	}
	cert, err := generateSelfSigned(s.cfg.SelfSignedHosts, s.cfg.SelfSignedCertOut)
	if err != nil {
		return nil, err
	}
	// RFC 5425는 TLS 1.2 이상을 요구한다.
	return &tls.Config{Certificates: []tls.Certificate{cert}, MinVersion: tls.VersionTLS12}, nil
}
