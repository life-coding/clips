// Package testsink는 시험용 수신기(TCP·TLS·UDP)와 시험용 CA다. **시험 코드만** 쓴다.
//
// tools/logsink는 건수·EPS만 세고 프레임 내용을 돌려주지 않는다. 전송 시험은 "무엇이 몇 번 왔나"(중복 식별자, 순서)를 봐야
// 해서 프레임을 그대로 모으는 수신기를 여기 둔다. logsink와의 왕복은 cmd/forwarder의 통합 시험이 따로 한다.
package testsink

import (
	"bufio"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/pem"
	"errors"
	"io"
	"math/big"
	"net"
	"strconv"
	"sync"
	"time"
)

// Sink는 받은 메시지를 모은다.
type Sink struct {
	ln    net.Listener
	pc    net.PacketConn
	mu    sync.Mutex
	msgs  []string
	conns []net.Conn
	octet bool
	wg    sync.WaitGroup
	// Accepted는 받아들인 연결 수다.
	Accepted int
}

// StartTCP는 TCP 수신기를 띄운다. octet이면 길이 접두, 아니면 LF 구분으로 읽는다. tlsCfg가 있으면 TLS다.
func StartTCP(tlsCfg *tls.Config, octet bool) (*Sink, error) {
	return StartTCPAt(0, tlsCfg, octet)
}

// FreePort는 지금 비어 있는 TCP 포트다. 대상이 꺼진 채로 규칙을 시작하고, 나중에 StartTCPAt으로 그 포트에 대상을 띄운다
// ("대상 정지 → 복귀" 시험). 한 번도 연결을 받지 않은 포트라 TIME_WAIT 없이 다시 열 수 있다.
func FreePort() (int, error) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return 0, err
	}
	addr, _ := ln.Addr().(*net.TCPAddr) //nolint:errcheck // TCP 리스너다
	return addr.Port, ln.Close()
}

// StartTCPAt은 StartTCP와 같되 포트를 정한다(0이면 아무 포트).
func StartTCPAt(port int, tlsCfg *tls.Config, octet bool) (*Sink, error) {
	addr := net.JoinHostPort("127.0.0.1", strconv.Itoa(port))
	var ln net.Listener
	var err error
	if tlsCfg != nil {
		ln, err = tls.Listen("tcp", addr, tlsCfg)
	} else {
		ln, err = net.Listen("tcp", addr)
	}
	if err != nil {
		return nil, err
	}
	s := &Sink{ln: ln, octet: octet}
	s.wg.Add(1)
	go s.accept()
	return s, nil
}

// StartUDP는 UDP 수신기를 띄운다. 데이터그램 하나가 메시지 하나다.
func StartUDP() (*Sink, error) {
	pc, err := net.ListenPacket("udp", "127.0.0.1:0")
	if err != nil {
		return nil, err
	}
	s := &Sink{pc: pc}
	s.wg.Add(1)
	go func() {
		defer s.wg.Done()
		buf := make([]byte, 65536)
		for {
			n, _, err := pc.ReadFrom(buf)
			if err != nil {
				return
			}
			s.add(string(buf[:n]))
		}
	}()
	return s, nil
}

// Port는 수신 포트다.
func (s *Sink) Port() int {
	if s.ln != nil {
		addr, _ := s.ln.Addr().(*net.TCPAddr) //nolint:errcheck // TCP 리스너다
		return addr.Port
	}
	addr, _ := s.pc.LocalAddr().(*net.UDPAddr) //nolint:errcheck // UDP 소켓이다
	return addr.Port
}

func (s *Sink) accept() {
	defer s.wg.Done()
	for {
		c, err := s.ln.Accept()
		if err != nil {
			return
		}
		s.mu.Lock()
		s.conns = append(s.conns, c)
		s.Accepted++
		s.mu.Unlock()
		s.wg.Add(1)
		go s.read(c)
	}
}

func (s *Sink) read(c net.Conn) {
	defer s.wg.Done()
	r := bufio.NewReader(c)
	for {
		var msg string
		var err error
		if s.octet {
			msg, err = readOctet(r)
		} else {
			msg, err = r.ReadString('\n')
			if err == nil {
				msg = msg[:len(msg)-1]
			}
		}
		if err != nil {
			return
		}
		s.add(msg)
	}
}

func readOctet(r *bufio.Reader) (string, error) {
	lenStr, err := r.ReadString(' ')
	if err != nil {
		return "", err
	}
	n, err := strconv.Atoi(lenStr[:len(lenStr)-1])
	if err != nil || n < 0 || n > 1<<20 {
		return "", errors.New("길이 접두가 틀렸다")
	}
	buf := make([]byte, n)
	if _, err := io.ReadFull(r, buf); err != nil {
		return "", err
	}
	return string(buf), nil
}

func (s *Sink) add(m string) {
	s.mu.Lock()
	s.msgs = append(s.msgs, m)
	s.mu.Unlock()
}

// Messages는 지금까지 받은 메시지의 사본이다.
func (s *Sink) Messages() []string {
	s.mu.Lock()
	defer s.mu.Unlock()
	return append([]string(nil), s.msgs...)
}

// WaitFor는 메시지가 n개 이상 될 때까지 기다린다.
func (s *Sink) WaitFor(n int, timeout time.Duration) []string {
	deadline := time.Now().Add(timeout)
	for {
		m := s.Messages()
		if len(m) >= n || time.Now().After(deadline) {
			return m
		}
		time.Sleep(10 * time.Millisecond)
	}
}

// DropConnections는 받아들인 연결을 모두 끊는다(대상이 끊긴 상황 흉내).
func (s *Sink) DropConnections() {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, c := range s.conns {
		_ = c.Close() //nolint:errcheck // 시험: 끊는 것이 목적이다
	}
	s.conns = nil
}

// Close는 수신기를 닫는다.
func (s *Sink) Close() {
	if s.ln != nil {
		_ = s.ln.Close() //nolint:errcheck // 시험 정리
	}
	if s.pc != nil {
		_ = s.pc.Close() //nolint:errcheck // 시험 정리
	}
	s.DropConnections()
	s.wg.Wait()
}

// CA는 시험용 CA와 그 CA가 서명한 127.0.0.1·localhost 서버 인증서다.
type CA struct {
	CAPEM     string
	ServerTLS *tls.Config
}

// NewCA는 시험용 CA를 만든다. 키는 메모리에만 있다.
func NewCA() (*CA, error) {
	caKey, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return nil, err
	}
	caTmpl := &x509.Certificate{
		SerialNumber: big.NewInt(1), Subject: pkix.Name{CommonName: "forwarder test CA"},
		NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().Add(24 * time.Hour),
		IsCA: true, BasicConstraintsValid: true, KeyUsage: x509.KeyUsageCertSign,
	}
	caDER, err := x509.CreateCertificate(rand.Reader, caTmpl, caTmpl, &caKey.PublicKey, caKey)
	if err != nil {
		return nil, err
	}
	caCert, err := x509.ParseCertificate(caDER)
	if err != nil {
		return nil, err
	}
	srvKey, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return nil, err
	}
	srvTmpl := &x509.Certificate{
		SerialNumber: big.NewInt(2), Subject: pkix.Name{CommonName: "localhost"},
		NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().Add(24 * time.Hour),
		DNSNames: []string{"localhost"}, IPAddresses: []net.IP{net.IPv4(127, 0, 0, 1)},
		KeyUsage: x509.KeyUsageDigitalSignature, ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
	}
	srvDER, err := x509.CreateCertificate(rand.Reader, srvTmpl, caCert, &srvKey.PublicKey, caKey)
	if err != nil {
		return nil, err
	}
	keyDER, err := x509.MarshalECPrivateKey(srvKey)
	if err != nil {
		return nil, err
	}
	pair, err := tls.X509KeyPair(
		pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: srvDER}),
		pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: keyDER}))
	if err != nil {
		return nil, err
	}
	return &CA{
		CAPEM:     string(pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: caDER})),
		ServerTLS: &tls.Config{Certificates: []tls.Certificate{pair}, MinVersion: tls.VersionTLS12},
	}, nil
}
