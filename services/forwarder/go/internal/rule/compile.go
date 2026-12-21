// Package rule은 전송 규칙 하나를 돌린다: Journal 소비자 forward-<rule_id> 하나로 읽고 → 범위 → 형식 → 대상에 쓰고 → 위치를 확정한다
// (forwarding.md §4.1 "규칙 = 대상 하나 = 소비자 하나", §4.3 전달 보장, §4.4 프로토콜).
//
// 규칙끼리 버퍼·연결을 공유하지 않는다 — 느린 대상 하나가 나머지를 잡지 않게(FW-N5).
package rule

import (
	"crypto/sha256"
	"errors"
	"fmt"
	"unicode/utf8"

	"github.com/life-coding/clips/services/forwarder/go/internal/msgfmt"
	"github.com/life-coding/clips/services/forwarder/go/internal/scope"
	"github.com/life-coding/clips/services/forwarder/go/internal/snapshot"
	"github.com/life-coding/clips/services/forwarder/go/internal/transport"
)

// 규칙 칸 상한 (forwarding.yaml SnapshotForwardRule).
const (
	minMessageBytes = 480
	maxMessageBytes = 1 << 20
	maxHostLen      = 253
	maxPEMBytes     = 64 << 10
)

// Compiled는 검증·컴파일된 규칙이다. 러너 하나가 쓴다(Filter·Encoder는 고루틴 하나 전용이다).
type Compiled struct {
	Filter  *scope.Filter
	Encoder *msgfmt.Encoder
	Rule    snapshot.Rule
	Dest    transport.Dest
	Framer  msgfmt.Framer
	// tlsSum은 TLS 자료의 지문이다. 바뀌면 연결을 다시 맺는다. 키 자체를 들고 있지 않으려고 해시만 둔다.
	tlsSum [32]byte
}

// Compile은 스냅샷 규칙 하나를 검증하고 컴파일한다. 오류 문장은 사람이 읽는 이유이고 비밀 값·원본을 담지 않는다
// (forwarding.yaml ForwardingApplyReport.rules[].reason).
func Compile(r snapshot.Rule, tables *msgfmt.Tables, names *scope.Names) (*Compiled, error) {
	c := &Compiled{Rule: r}
	if r.RuleID < 1 {
		return nil, errors.New("rule_id가 1보다 작다")
	}
	if r.Stream != "received" && r.Stream != "event" {
		return nil, fmt.Errorf("모르는 스트림 %q", clip(r.Stream))
	}
	if err := c.compileDest(r); err != nil {
		return nil, err
	}
	framing, ok := msgfmt.ParseFraming(r.Dest.Protocol, r.Framing)
	if !ok {
		return nil, errors.New("framing이 프로토콜과 맞지 않다(udp는 null, tcp·tls는 lf 또는 octet)")
	}
	if r.MaxMessageBytes < minMessageBytes || r.MaxMessageBytes > maxMessageBytes {
		return nil, fmt.Errorf("max_message_bytes %d가 %d~%d 밖이다", r.MaxMessageBytes, minMessageBytes, maxMessageBytes)
	}
	if r.CatchupMaxEPS < 0 {
		return nil, errors.New("catchup_max_eps가 음수다")
	}
	c.Framer = msgfmt.Framer{Framing: framing, Max: r.MaxMessageBytes}
	opt, err := formatOptions(r)
	if err != nil {
		return nil, err
	}
	c.Encoder = msgfmt.NewEncoder(opt, tables)
	c.Filter, err = scope.Compile(r.Scope, names)
	if err != nil {
		return nil, err
	}
	return c, nil
}

func (c *Compiled) compileDest(r snapshot.Rule) error {
	d := r.Dest
	if d.Host == "" || len(d.Host) > maxHostLen {
		return errors.New("대상 호스트가 비었거나 253자를 넘는다")
	}
	if d.Port < 1 || d.Port > 65535 {
		return fmt.Errorf("대상 포트 %d가 1~65535 밖이다", d.Port)
	}
	c.Dest = transport.Dest{Host: d.Host, Port: d.Port, Protocol: d.Protocol}
	switch d.Protocol {
	case "udp", "tcp":
		if d.TLS != nil {
			return fmt.Errorf("%s에는 TLS 자료를 둘 수 없다", d.Protocol)
		}
		return nil
	case "tls":
	default:
		return fmt.Errorf("모르는 프로토콜 %q", clip(d.Protocol))
	}
	var m transport.TLSMaterial
	if d.TLS != nil {
		m = transport.TLSMaterial{
			CAPEM: deref(d.TLS.CAPEM), ClientCertPEM: deref(d.TLS.ClientCertPEM), ClientKeyPEM: deref(d.TLS.ClientKeyPEM),
			ServerName: d.TLS.ServerName,
		}
	}
	if len(m.CAPEM) > maxPEMBytes || len(m.ClientCertPEM) > maxPEMBytes || len(m.ClientKeyPEM) > maxPEMBytes {
		return errors.New("PEM 하나가 64 KiB를 넘는다")
	}
	cfg, err := transport.BuildTLSConfig(d.Host, m)
	if err != nil {
		return err
	}
	c.Dest.TLSConfig = cfg
	h := sha256.New()
	for _, s := range []string{m.CAPEM, m.ClientCertPEM, m.ClientKeyPEM, m.ServerName} {
		h.Write([]byte(s))
		h.Write([]byte{0})
	}
	copy(c.tlsSum[:], h.Sum(nil))
	return nil
}

func formatOptions(r snapshot.Rule) (msgfmt.Options, error) {
	kind, ok := msgfmt.ParseKind(r.Format.Kind)
	if !ok {
		return msgfmt.Options{}, fmt.Errorf("모르는 형식 %q", clip(r.Format.Kind))
	}
	opt := msgfmt.Options{Kind: kind, Stream: r.Stream, Facility: 16}
	if s := r.Format.Syslog; s != nil {
		switch s.RFC {
		case "", "5424":
		case "3164":
			opt.RFC3164 = true
		default:
			return opt, fmt.Errorf("모르는 syslog rfc %q", clip(s.RFC))
		}
		if s.Facility != nil {
			if *s.Facility < 0 || *s.Facility > 23 {
				return opt, fmt.Errorf("syslog facility %d가 0~23 밖이다", *s.Facility)
			}
			opt.Facility = *s.Facility
		}
	}
	if j := r.Format.JSON; j != nil {
		opt.IncludeRaw = j.IncludeRaw
	}
	return opt, nil
}

// sameConnection은 연결을 그대로 써도 되는지 본다(대상·TLS 자료가 같다).
func (c *Compiled) sameConnection(o *Compiled) bool {
	return c.Dest.Equal(&o.Dest) && c.tlsSum == o.tlsSum
}

func deref(s *string) string {
	if s == nil {
		return ""
	}
	return *s
}

func clip(s string) string {
	n := 32
	if len(s) <= n {
		return s
	}
	for n > 0 && !utf8.RuneStart(s[n]) {
		n--
	}
	return s[:n] + "…"
}
