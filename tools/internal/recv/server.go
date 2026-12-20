// 수신 서버. UDP/TCP/TLS/HTTP를 받는다.
package recv

import (
	"context"
	"crypto/tls"
	"errors"
	"fmt"
	"math/rand/v2"
	"net"
	"net/http"
	"sync"
	"sync/atomic"
	"time"

	"github.com/life-coding/clips/tools/internal/ingestapi"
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
	// FailRate는 이 비율로 실패를 흉내낸다. HTTP는 FailStatus(기본 503), 스트림은 연결 끊기다.
	FailRate float64
	// FailFirst는 처음 이만큼의 요청·연결을 실패로 흉내낸다. 재시도 경로를 정해진
	// 순서로 시험하려는 것이다(FailRate는 무작위다).
	FailFirst int

	// HTTPPath가 비어 있으면 모든 경로를 받는다.
	HTTPPath string
	// HTTPLimits는 수집 상한이다. 0인 필드는 명세 기본값이다 (ingestapi.Limits).
	HTTPLimits ingestapi.Limits
	// FailStatus는 HTTP 실패 흉내의 상태다. 429 또는 503(기본)이다.
	FailStatus int
	// PartialFirst는 처음 이만큼의 HTTP 200 응답에서 줄의 앞 절반만 처리하고
	// unprocessed_from_line을 돌려준다(처리 도중 역압 흉내).
	PartialFirst int
	// RetryAfter는 실패·부분 처리 응답의 Retry-After다. 초 단위로 내림하고 최소 1초다.
	RetryAfter time.Duration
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

	// failDone·partialDone은 FailFirst·PartialFirst를 얼마나 썼는지다.
	failDone    atomic.Int64
	partialDone atomic.Int64
}

// NewServer는 수신 서버를 만든다.
func NewServer(cfg Config, counter *Counter) (*Server, error) {
	if cfg.Framing == "" {
		cfg.Framing = FramingAuto
	}
	if cfg.FailRate < 0 || cfg.FailRate > 1 {
		return nil, fmt.Errorf("fail-rate는 0~1이어야 한다: %v", cfg.FailRate)
	}
	switch cfg.FailStatus {
	case 0:
		cfg.FailStatus = http.StatusServiceUnavailable
	case http.StatusTooManyRequests, http.StatusServiceUnavailable:
	default:
		return nil, fmt.Errorf("fail-status는 429 또는 503이어야 한다: %d", cfg.FailStatus)
	}
	if cfg.FailFirst < 0 || cfg.PartialFirst < 0 {
		return nil, fmt.Errorf("fail-first·partial-first는 0 이상이어야 한다")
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
		// HTTP는 ctx 취소 때 http.Server.Close가 리스너를 먼저 닫는다. 이미 닫힌 것은
		// 정상 종료 경로다.
		if cerr := ln.Close(); cerr != nil && !errors.Is(cerr, net.ErrClosed) {
			err = cerr
		}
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
	if s.cfg.FailFirst > 0 && s.failDone.Add(1) <= int64(s.cfg.FailFirst) {
		return true
	}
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
