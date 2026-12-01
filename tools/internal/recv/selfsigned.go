// 개발용 자체 서명 인증서 생성.
//
// TLS 수신을 시험하려면 인증서가 필요하다. 저장소에 키를 커밋하지 않고
// (docs/coding-rules.md §3.4), 보내는 쪽의 검증을 끄지도 않기 위해
// (§3.6) 실행할 때 만들어서 **공개 인증서만** 파일로 내보낸다. 보내는 쪽은
// 그 파일을 --tls-ca로 신뢰 목록에 넣는다.
package recv

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/pem"
	"fmt"
	"math/big"
	"net"
	"os"
	"time"
)

// selfSignedValidity는 만든 인증서의 유효 기간이다. 측정용이므로 짧게 둔다.
const selfSignedValidity = 24 * time.Hour

// selfSignedKeyFileMode는 인증서 파일 권한이다. 공개 인증서지만 넓게 열지 않는다.
const selfSignedKeyFileMode = 0o600

// generateSelfSigned은 자체 서명 인증서를 만든다.
//
// hosts가 비어 있으면 127.0.0.1과 localhost를 넣는다. certOutPath가 있으면
// 인증서(PEM)를 그 경로에 쓴다. 비밀 키는 메모리에만 둔다 — 파일로 쓰지 않는다.
func generateSelfSigned(hosts []string, certOutPath string) (tls.Certificate, error) {
	var zero tls.Certificate
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return zero, fmt.Errorf("자체 서명 키 생성: %w", err)
	}
	serial, err := rand.Int(rand.Reader, new(big.Int).Lsh(big.NewInt(1), 128))
	if err != nil {
		return zero, fmt.Errorf("인증서 일련번호 생성: %w", err)
	}

	if len(hosts) == 0 {
		hosts = []string{"127.0.0.1", "localhost"}
	}
	template := x509.Certificate{
		SerialNumber: serial,
		// 제품명을 쓰지 않는다 (ADR-0008). 개발용임이 이름에 드러나야 한다.
		Subject:               pkix.Name{CommonName: "logsink-dev-not-for-production"},
		NotBefore:             time.Now().Add(-time.Minute),
		NotAfter:              time.Now().Add(selfSignedValidity),
		KeyUsage:              x509.KeyUsageDigitalSignature | x509.KeyUsageCertSign,
		ExtKeyUsage:           []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
		BasicConstraintsValid: true,
		// 보내는 쪽이 이 인증서를 루트로 신뢰해야 하므로 CA여야 한다.
		IsCA: true,
	}
	for _, h := range hosts {
		if ip := net.ParseIP(h); ip != nil {
			template.IPAddresses = append(template.IPAddresses, ip)
			continue
		}
		template.DNSNames = append(template.DNSNames, h)
	}

	der, err := x509.CreateCertificate(rand.Reader, &template, &template, &key.PublicKey, key)
	if err != nil {
		return zero, fmt.Errorf("자체 서명 인증서 생성: %w", err)
	}
	if certOutPath != "" {
		pemBytes := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der})
		if err := os.WriteFile(certOutPath, pemBytes, selfSignedKeyFileMode); err != nil {
			return zero, fmt.Errorf("인증서 파일 %s 쓰기: %w", certOutPath, err)
		}
	}
	return tls.Certificate{Certificate: [][]byte{der}, PrivateKey: key}, nil
}
