// TCP·TLS 전송. 프레이밍은 RFC 6587(octet-counting / 줄바꿈), TLS는 RFC 5425다.
package send

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"errors"
	"fmt"
	"net"
	"os"
	"strconv"
	"time"
)

// streamSink는 연결 지향 전송이다.
//
// 배치 하나를 **한 번의 Write**로 보낸다. 프레임마다 쓰면 syscall 수가 이벤트
// 수와 같아져서(배치 256이면 256배) 로컬 측정에서 처리량이 절반 이하로 떨어졌다.
type streamSink struct {
	cfg  Config
	conn net.Conn
	// scratch는 배치 하나를 담는 재사용 버퍼다. 배치 크기가 커지면 자동으로
	// 늘어나고 줄어들지 않는다.
	scratch []byte
	tlsConf *tls.Config
}

func openStream(ctx context.Context, cfg Config) (Sink, error) {
	s := &streamSink{cfg: cfg}
	if cfg.Kind == KindTLS {
		conf, err := tlsConfig(cfg)
		if err != nil {
			return nil, err
		}
		s.tlsConf = conf
	}
	if err := s.dial(ctx); err != nil {
		return nil, err
	}
	return s, nil
}

// tlsConfig는 대상 검증 설정을 만든다.
//
// **InsecureSkipVerify를 쓰지 않는다** (docs/coding-rules.md §3.6). 자체 서명
// 인증서를 쓰는 환경은 그 인증서를 TLSCAFile로 주어 신뢰 목록에 넣는다.
func tlsConfig(cfg Config) (*tls.Config, error) {
	conf := &tls.Config{
		MinVersion: tls.VersionTLS12, // RFC 5425는 TLS 1.2 이상을 요구한다
		ServerName: cfg.TLSServerName,
	}
	if conf.ServerName == "" {
		conf.ServerName = cfg.Host
	}
	if cfg.TLSCAFile == "" {
		return conf, nil // 시스템 신뢰 저장소
	}
	pem, err := os.ReadFile(cfg.TLSCAFile)
	if err != nil {
		return nil, fmt.Errorf("TLS CA 파일 %s 읽기: %w", cfg.TLSCAFile, err)
	}
	pool := x509.NewCertPool()
	if !pool.AppendCertsFromPEM(pem) {
		return nil, fmt.Errorf("TLS CA 파일 %s: PEM 인증서를 찾지 못했다", cfg.TLSCAFile)
	}
	conf.RootCAs = pool
	return conf, nil
}

func (s *streamSink) dial(ctx context.Context) error {
	d := &net.Dialer{Timeout: s.cfg.Timeout}
	addr := s.cfg.address()
	if s.cfg.Kind == KindTLS {
		conn, err := (&tls.Dialer{NetDialer: d, Config: s.tlsConf}).DialContext(ctx, "tcp", addr)
		if err != nil {
			return fmt.Errorf("TLS %s 연결: %w", addr, err)
		}
		s.conn = conn
		return nil
	}
	conn, err := d.DialContext(ctx, "tcp", addr)
	if err != nil {
		return fmt.Errorf("TCP %s 연결: %w", addr, err)
	}
	s.conn = conn
	return nil
}

// SendBatch는 배치를 한 번에 보낸다. 연결이 끊겨 있으면 다시 연결한다.
func (s *streamSink) SendBatch(ctx context.Context, frames [][]byte) (int, int64, error) {
	if s.conn == nil {
		if err := s.dial(ctx); err != nil {
			return 0, 0, err
		}
	}

	s.scratch = s.scratch[:0]
	for _, f := range frames {
		s.scratch = appendFramed(s.scratch, f, s.cfg.Framing)
	}

	if err := s.conn.SetWriteDeadline(time.Now().Add(s.cfg.Timeout)); err != nil {
		return 0, 0, fmt.Errorf("쓰기 제한 시간 설정: %w", err)
	}
	n, err := s.conn.Write(s.scratch)
	if err != nil {
		// 끊긴 연결은 다음 배치에서 다시 연결한다. 여기서 재시도하면
		// 보낸 건수를 두 번 세게 된다. 쓰기가 이미 실패했으므로 닫기 오류는
		// 그 원인을 덮을 뿐이다.
		_ = s.conn.Close() //nolint:errcheck // 위 주석 참고
		s.conn = nil
		return 0, int64(n), fmt.Errorf("%s 쓰기: %w", s.cfg.Kind, err)
	}
	return len(frames), int64(n), nil
}

// appendFramed는 프레임 하나를 프레이밍 규칙에 맞게 붙인다.
func appendFramed(dst, msg []byte, framing Framing) []byte {
	if framing == FramingNewline {
		dst = append(dst, msg...)
		return append(dst, '\n')
	}
	dst = strconv.AppendInt(dst, int64(len(msg)), 10)
	dst = append(dst, ' ')
	return append(dst, msg...)
}

func (s *streamSink) Close() error {
	if s.conn == nil {
		return nil
	}
	err := s.conn.Close()
	s.conn = nil
	if err != nil && !errors.Is(err, net.ErrClosed) {
		return fmt.Errorf("%s 닫기: %w", s.cfg.Kind, err)
	}
	return nil
}
