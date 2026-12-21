// Package transport는 전송 대상에 연결하고 프레임 묶음을 쓴다(forwarding.md §4.4: UDP RFC 5426, TCP RFC 6587, TLS RFC 5425).
//
// TLS 서버 인증서 검증은 **늘 켠다**(FW-D9, docs/coding-rules.md §3.6). 끄는 설정·코드가 없다. 자체 서명 인증서는 CA로 올린다.
// 쓰기 시간 제한(10초)을 넘기면 끊김으로 본다 — 느린 대상이 forwarder를 무한정 잡지 않게(§4.4 TCP).
package transport

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"errors"
	"fmt"
	"net"
	"strconv"
	"time"
)

// 시간 상한 (forwarding.md §4.4).
const (
	DialTimeout  = 10 * time.Second
	WriteTimeout = 10 * time.Second
	keepAlive    = 30 * time.Second
)

// 실패 분류 (forwarding.yaml ForwardTestResult.category, ops-metrics.yaml ForwardRuleMetrics.last_error와 같은 값 공간).
const (
	CategoryDNS            = "dns"
	CategoryConnectRefused = "connect_refused"
	CategoryTimeout        = "timeout"
	CategoryTLS            = "tls"
	CategoryWriteFailed    = "write_failed"
)

// Dest는 컴파일된 대상이다. TLSConfig는 protocol이 tls일 때만 있다.
type Dest struct {
	TLSConfig *tls.Config
	Host      string
	Protocol  string // udp·tcp·tls
	Port      int
}

// Addr는 host:port다(로그·감사용. 비밀 값이 없다).
func (d *Dest) Addr() string { return net.JoinHostPort(d.Host, strconv.Itoa(d.Port)) }

// Equal은 연결을 다시 맺어야 할 만큼 대상이 바뀌었는지 본다. TLS 자료는 컴파일 결과를 비교할 수 없어 호출자가 원본으로 비교한다.
func (d *Dest) Equal(o *Dest) bool {
	return d.Host == o.Host && d.Port == o.Port && d.Protocol == o.Protocol
}

// TLSMaterial은 규칙의 TLS 자료(PEM)다. ClientKeyPEM은 비밀이다 — 오류 문장에 넣지 않는다.
type TLSMaterial struct {
	CAPEM         string
	ClientCertPEM string
	ClientKeyPEM  string
	ServerName    string
}

// BuildTLSConfig는 TLS 설정을 만든다. CA가 없으면 시스템 CA로 검증한다. 오류 문장에 PEM 내용을 넣지 않는다.
func BuildTLSConfig(host string, m TLSMaterial) (*tls.Config, error) {
	cfg := &tls.Config{MinVersion: tls.VersionTLS12, ServerName: m.ServerName}
	if cfg.ServerName == "" {
		cfg.ServerName = host
	}
	if m.CAPEM != "" {
		pool := x509.NewCertPool()
		if !pool.AppendCertsFromPEM([]byte(m.CAPEM)) {
			return nil, errors.New("CA 인증서(ca_pem)를 읽을 수 없다")
		}
		cfg.RootCAs = pool
	}
	switch {
	case m.ClientCertPEM != "" && m.ClientKeyPEM != "":
		cert, err := tls.X509KeyPair([]byte(m.ClientCertPEM), []byte(m.ClientKeyPEM))
		if err != nil {
			// err에 키 바이트는 들어 있지 않지만 문장을 고정해 둔다(FW-N9).
			return nil, errors.New("클라이언트 인증서와 키를 읽을 수 없거나 짝이 맞지 않다")
		}
		cfg.Certificates = []tls.Certificate{cert}
	case m.ClientCertPEM != "" || m.ClientKeyPEM != "":
		return nil, errors.New("mTLS에는 클라이언트 인증서와 키가 함께 있어야 한다")
	}
	return cfg, nil
}

// Conn은 대상 연결 하나다. 고루틴 하나에서만 쓴다.
type Conn struct {
	c        net.Conn
	datagram bool
}

// Dial은 대상에 연결한다. 이름은 연결할 때마다 다시 푼다(§4.4 "이름 풀이" — 캐시는 OS).
// TLS면 핸드셰이크(인증서 검증 포함)까지 끝낸다. 실패하면 *Error다.
func Dial(ctx context.Context, d *Dest) (*Conn, error) {
	dialer := net.Dialer{Timeout: DialTimeout, KeepAlive: keepAlive}
	switch d.Protocol {
	case "udp":
		c, err := dialer.DialContext(ctx, "udp", d.Addr())
		if err != nil {
			return nil, classify(err, false)
		}
		return &Conn{c: c, datagram: true}, nil
	case "tcp":
		c, err := dialer.DialContext(ctx, "tcp", d.Addr())
		if err != nil {
			return nil, classify(err, false)
		}
		return &Conn{c: c}, nil
	case "tls":
		if d.TLSConfig == nil {
			return nil, &Error{Category: CategoryTLS, Msg: "TLS 설정이 없다"}
		}
		td := tls.Dialer{NetDialer: &dialer, Config: d.TLSConfig}
		c, err := td.DialContext(ctx, "tcp", d.Addr())
		if err != nil {
			return nil, classify(err, false)
		}
		return &Conn{c: c}, nil
	}
	return nil, &Error{Category: CategoryWriteFailed, Msg: fmt.Sprintf("모르는 프로토콜 %q", d.Protocol)}
}

// Datagram은 UDP 연결인지 알려 준다.
func (c *Conn) Datagram() bool { return c.datagram }

// Write는 프레임 묶음을 쓴다. 스트림(TCP·TLS)은 buf 전체를 한 번에, UDP는 bounds로 나눈 메시지마다 데이터그램 하나씩 쓴다.
// bounds[i]는 i번째 메시지의 끝 위치(배타)다. 스트림이면 bounds를 보지 않는다.
//
// 스트림 쓰기가 실패하면 일부가 나갔을 수 있다 — 호출자는 연결을 버리고 마지막 확정 위치부터 다시 보낸다(최소 1회, FW-D3).
// UDP는 실패한 데이터그램 수를 돌려주고 나머지를 계속 쓴다(최선 노력).
func (c *Conn) Write(buf []byte, bounds []int) (failed int, err error) {
	if err := c.c.SetWriteDeadline(time.Now().Add(WriteTimeout)); err != nil {
		return 0, classify(err, true)
	}
	if !c.datagram {
		if _, err := c.c.Write(buf); err != nil {
			return 0, classify(err, true)
		}
		return 0, nil
	}
	var lastErr error
	start := 0
	for _, end := range bounds {
		if end < start || end > len(buf) {
			return failed, &Error{Category: CategoryWriteFailed, Msg: "메시지 경계가 버퍼를 벗어났다"}
		}
		if _, werr := c.c.Write(buf[start:end]); werr != nil {
			failed++
			lastErr = werr
		}
		start = end
	}
	if lastErr != nil {
		return failed, classify(lastErr, true)
	}
	return 0, nil
}

// Close는 연결을 닫는다.
func (c *Conn) Close() error { return c.c.Close() }

// Error는 분류된 전송 실패다. Msg는 사람이 읽는 한 줄이고 대상의 응답·비밀 값을 담지 않는다(forwarding.md §4.11).
type Error struct {
	Err      error
	Category string
	Msg      string
}

func (e *Error) Error() string { return e.Category + ": " + e.Msg }
func (e *Error) Unwrap() error { return e.Err }

// classify는 오류를 분류한다. write가 true면 쓰기 단계다(분류를 모르면 write_failed).
func classify(err error, write bool) *Error {
	var dnsErr *net.DNSError
	var certErr *tls.CertificateVerificationError
	var hostErr x509.HostnameError
	var authErr x509.UnknownAuthorityError
	var invalidErr x509.CertificateInvalidError
	var alertErr tls.AlertError
	var recordErr tls.RecordHeaderError
	var netErr net.Error
	switch {
	case errors.As(err, &dnsErr):
		return &Error{Err: err, Category: CategoryDNS, Msg: "대상 이름을 풀 수 없습니다"}
	case errors.As(err, &hostErr):
		return &Error{Err: err, Category: CategoryTLS, Msg: "인증서의 이름이 대상과 다릅니다"}
	case errors.As(err, &authErr):
		return &Error{Err: err, Category: CategoryTLS, Msg: "인증서를 발급한 CA를 믿을 수 없습니다"}
	case errors.As(err, &invalidErr):
		return &Error{Err: err, Category: CategoryTLS, Msg: "인증서가 유효하지 않습니다(만료·용도)"}
	case errors.As(err, &certErr), errors.As(err, &alertErr), errors.As(err, &recordErr):
		return &Error{Err: err, Category: CategoryTLS, Msg: "TLS 연결을 맺지 못했습니다"}
	case isConnRefused(err):
		return &Error{Err: err, Category: CategoryConnectRefused, Msg: "대상이 연결을 거부했습니다"}
	case errors.As(err, &netErr) && netErr.Timeout(), errors.Is(err, context.DeadlineExceeded):
		return &Error{Err: err, Category: CategoryTimeout, Msg: "대상이 시간 안에 응답하지 않았습니다"}
	case write:
		return &Error{Err: err, Category: CategoryWriteFailed, Msg: "대상에 쓰지 못했습니다(연결이 끊겼습니다)"}
	}
	// 연결 단계의 그 밖의 실패(경로 없음 등)는 거부와 같은 행동(대상 주소·방화벽 확인)을 권하므로 같은 분류로 둔다.
	return &Error{Err: err, Category: CategoryConnectRefused, Msg: "대상에 연결하지 못했습니다"}
}

// Category는 오류의 분류다. 분류되지 않은 오류는 write_failed다.
func Category(err error) string {
	var e *Error
	if errors.As(err, &e) {
		return e.Category
	}
	return CategoryWriteFailed
}
