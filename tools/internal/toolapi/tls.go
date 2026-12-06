package toolapi

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/hex"
	"encoding/pem"
	"errors"
	"fmt"
	"io/fs"
	"math/big"
	"net"
	"os"
	"strings"
	"time"
)

// selfSignedValidity는 화면용 자체 서명 인증서의 유효 기간이다. 데이터 디렉터리에 두고 다시
// 쓰므로(브라우저 예외를 한 번만 승인하게, lead 결정 1) 브라우저가 받는 상한(398일) 안에서 길게 둔다.
const selfSignedValidity = 397 * 24 * time.Hour

// LoadOrCreateCert는 crt·key가 있으면 읽고, 없으면 자체 서명 인증서를 만들어 쓴다.
//
// 키 파일은 0600으로 쓴다(비밀). 만료됐거나 hosts에 없는 주소가 생기면 새로 만든다 — 그러면
// 브라우저 예외를 다시 승인해야 한다. 돌려주는 지문은 인증서 DER의 SHA-256(콜론 구분 16진)이다.
func LoadOrCreateCert(crtPath, keyPath string, hosts []string, now time.Time) (tls.Certificate, string, bool, error) {
	if cert, err := tls.LoadX509KeyPair(crtPath, keyPath); err == nil {
		if leaf, perr := x509.ParseCertificate(cert.Certificate[0]); perr == nil && now.Before(leaf.NotAfter) && covers(leaf, hosts) {
			return cert, Fingerprint(cert.Certificate[0]), false, nil
		}
	} else if !errors.Is(err, fs.ErrNotExist) && !strings.Contains(err.Error(), "no such file") {
		// 파일이 있는데 깨졌다. 덮어쓰지 않고 알린다(사람이 넣은 인증서일 수 있다).
		if _, statErr := os.Stat(crtPath); statErr == nil {
			return tls.Certificate{}, "", false, fmt.Errorf("인증서 %s를 읽지 못했다(지우면 새로 만든다): %w", crtPath, err)
		}
	}
	cert, err := createSelfSigned(crtPath, keyPath, hosts, now)
	if err != nil {
		return tls.Certificate{}, "", false, err
	}
	return cert, Fingerprint(cert.Certificate[0]), true, nil
}

func covers(leaf *x509.Certificate, hosts []string) bool {
	for _, h := range hosts {
		if leaf.VerifyHostname(h) != nil {
			return false
		}
	}
	return true
}

func createSelfSigned(crtPath, keyPath string, hosts []string, now time.Time) (tls.Certificate, error) {
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return tls.Certificate{}, fmt.Errorf("자체 서명 키 생성: %w", err)
	}
	serial, err := rand.Int(rand.Reader, new(big.Int).Lsh(big.NewInt(1), 128))
	if err != nil {
		return tls.Certificate{}, fmt.Errorf("인증서 일련번호 생성: %w", err)
	}
	tpl := x509.Certificate{
		SerialNumber: serial,
		// 제품명을 쓰지 않는다(ADR-0008). 시험 도구용임이 이름에 드러나게 한다.
		Subject:     pkix.Name{CommonName: "loggen-self-signed"},
		NotBefore:   now.Add(-time.Hour),
		NotAfter:    now.Add(selfSignedValidity),
		KeyUsage:    x509.KeyUsageDigitalSignature,
		ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
	}
	for _, h := range hosts {
		if ip := net.ParseIP(h); ip != nil {
			tpl.IPAddresses = append(tpl.IPAddresses, ip)
		} else if h != "" {
			tpl.DNSNames = append(tpl.DNSNames, h)
		}
	}
	der, err := x509.CreateCertificate(rand.Reader, &tpl, &tpl, &key.PublicKey, key)
	if err != nil {
		return tls.Certificate{}, fmt.Errorf("자체 서명 인증서 생성: %w", err)
	}
	keyDER, err := x509.MarshalECPrivateKey(key)
	if err != nil {
		return tls.Certificate{}, fmt.Errorf("키 직렬화: %w", err)
	}
	if err := os.WriteFile(keyPath, pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: keyDER}), 0o600); err != nil {
		return tls.Certificate{}, fmt.Errorf("키 파일 %s 쓰기: %w", keyPath, err)
	}
	if err := os.WriteFile(crtPath, pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der}), 0o644); err != nil { //nolint:gosec // 공개 인증서다
		return tls.Certificate{}, fmt.Errorf("인증서 파일 %s 쓰기: %w", crtPath, err)
	}
	return tls.Certificate{Certificate: [][]byte{der}, PrivateKey: key}, nil
}

// Fingerprint는 인증서 DER의 SHA-256 지문이다(브라우저가 보여 주는 것과 같은 모양).
func Fingerprint(der []byte) string {
	sum := sha256.Sum256(der)
	h := strings.ToUpper(hex.EncodeToString(sum[:]))
	var b strings.Builder
	for i := 0; i < len(h); i += 2 {
		if i > 0 {
			b.WriteByte(':')
		}
		b.WriteString(h[i : i+2])
	}
	return b.String()
}

// CertHosts는 인증서에 넣을 이름·주소다: 바인딩 주소, (모든 주소면) 이 기계의 주소 전부,
// localhost, 호스트 이름. 다른 PC 브라우저가 어느 주소로 들어와도 이름이 맞게 한다.
func CertHosts(listenHost string) []string {
	hosts := []string{"localhost", "127.0.0.1", "::1"}
	if listenHost != "" && listenHost != "0.0.0.0" && listenHost != "::" {
		hosts = append(hosts, listenHost)
	} else if addrs, err := net.InterfaceAddrs(); err == nil {
		for _, a := range addrs {
			if ipn, ok := a.(*net.IPNet); ok && !ipn.IP.IsLinkLocalUnicast() {
				hosts = append(hosts, ipn.IP.String())
			}
		}
	}
	if name, err := os.Hostname(); err == nil && name != "" {
		hosts = append(hosts, name)
	}
	return dedupe(hosts)
}

func dedupe(in []string) []string {
	seen := map[string]bool{}
	out := in[:0]
	for _, s := range in {
		if !seen[s] {
			seen[s] = true
			out = append(out, s)
		}
	}
	return out
}
