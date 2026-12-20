// Package allow는 보낼 대상의 허용 목록이다 (B3 §결정 2).
//
// 도구는 임의 주소로 대량 트래픽을 보내므로 화면을 가진 사람이 아무 곳이나 겨누지 못하게
// 시작 옵션(`--allow-target`)으로 정한 대상만 받는다. 목록이 없으면 루프백만 된다.
// 이름은 **실행 시작 때 한 번** 풀고, 푼 주소를 검사한 뒤 그 주소로 연결한다 — 이름을 다시
// 풀어 다른 주소로 바꿔치기하는 것(DNS 리바인딩)을 막는다.
package allow

import (
	"context"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"strconv"
	"strings"
	"time"
)

// ErrNotAllowed는 대상이 허용 목록 밖이라는 뜻이다(이름 풀기 실패와 구분한다).
var ErrNotAllowed = errors.New("허용되지 않은 대상")

// Rule 종류 (spec AllowRule.kind).
const (
	KindCIDR     = "cidr"
	KindHost     = "host"
	KindHostPort = "host_port"
	KindCIDRPort = "cidr_port"
)

// Rule은 허용 규칙 하나다.
type Rule struct {
	Kind  string `json:"kind"`
	Value string `json:"value"`

	prefix netip.Prefix
	host   string
	port   int // 0이면 모든 포트
}

// List는 허용 목록이다. 만든 뒤에는 읽기 전용이라 여러 goroutine이 함께 써도 된다.
type List struct {
	rules    []Rule
	resolver func(ctx context.Context, host string) ([]netip.Addr, error)
}

// MaxRules는 규칙 수 상한이다.
const MaxRules = 256

// Parse는 쉼표로 나눈 규칙을 읽는다. 예: "10.0.0.0/24,192.0.2.10:5514,ingest.lab:6514,10.1.0.0/16:6514".
// IP 하나는 /32(/128)로 본다. 빈 문자열이면 빈 목록(루프백만)이다.
func Parse(spec string) (*List, error) {
	l := &List{resolver: defaultResolve}
	for _, raw := range strings.Split(spec, ",") {
		raw = strings.TrimSpace(raw)
		if raw == "" {
			continue
		}
		r, err := parseRule(raw)
		if err != nil {
			return nil, fmt.Errorf("허용 대상 %q: %w", raw, err)
		}
		l.rules = append(l.rules, r)
		if len(l.rules) > MaxRules {
			return nil, fmt.Errorf("허용 대상은 %d개까지다", MaxRules)
		}
	}
	return l, nil
}

func parseRule(raw string) (Rule, error) {
	// CIDR:포트 — IPv6 CIDR은 [2001:db8::/32]:514처럼 괄호로 쓴다.
	hostPart, portPart := raw, ""
	if strings.HasPrefix(raw, "[") {
		end := strings.Index(raw, "]")
		if end < 0 {
			return Rule{}, fmt.Errorf("닫는 ]가 없다")
		}
		hostPart = raw[1:end]
		rest := raw[end+1:]
		if rest != "" {
			if !strings.HasPrefix(rest, ":") {
				return Rule{}, fmt.Errorf("] 뒤에는 :포트만 온다")
			}
			portPart = rest[1:]
		}
	} else if strings.Count(raw, ":") == 1 {
		i := strings.LastIndex(raw, ":")
		hostPart, portPart = raw[:i], raw[i+1:]
	}
	port := 0
	if portPart != "" {
		p, err := strconv.Atoi(portPart)
		if err != nil || p < 1 || p > 65535 {
			return Rule{}, fmt.Errorf("포트가 1~65535가 아니다")
		}
		port = p
	}
	if pfx, err := netip.ParsePrefix(hostPart); err == nil {
		k := KindCIDR
		if port > 0 {
			k = KindCIDRPort
		}
		return Rule{Kind: k, Value: raw, prefix: pfx.Masked(), port: port}, nil
	}
	if a, err := netip.ParseAddr(hostPart); err == nil {
		k := KindCIDR
		if port > 0 {
			k = KindCIDRPort
		}
		return Rule{Kind: k, Value: raw, prefix: netip.PrefixFrom(a, a.BitLen()), port: port}, nil
	}
	if !validHostname(hostPart) {
		return Rule{}, fmt.Errorf("IP·CIDR·호스트 이름이 아니다")
	}
	k := KindHost
	if port > 0 {
		k = KindHostPort
	}
	return Rule{Kind: k, Value: raw, host: strings.ToLower(hostPart), port: port}, nil
}

func validHostname(h string) bool {
	if h == "" || len(h) > 253 {
		return false
	}
	for i := 0; i < len(h); i++ {
		c := h[i]
		if !hostnameByte(c) {
			return false
		}
	}
	return true
}

// Rules는 규칙 목록이다(화면 표시용, 읽기 전용).
func (l *List) Rules() []Rule { return l.rules }

// Empty는 규칙이 없는가(= 루프백만)다.
func (l *List) Empty() bool { return len(l.rules) == 0 }

// SetResolver는 이름 풀기를 바꾼다(테스트용). 만든 직후에만 부른다.
func (l *List) SetResolver(f func(ctx context.Context, host string) ([]netip.Addr, error)) {
	l.resolver = f
}

func defaultResolve(ctx context.Context, host string) ([]netip.Addr, error) {
	addrs, err := net.DefaultResolver.LookupNetIP(ctx, "ip", host)
	if err != nil {
		return nil, err
	}
	out := make([]netip.Addr, len(addrs))
	for i, a := range addrs {
		out[i] = a.Unmap()
	}
	return out, nil
}

// resolveTimeout은 이름 풀기 한 번의 상한이다.
const resolveTimeout = 5 * time.Second

// Resolve는 host를 풀어 허용되는 주소를 고른다. 이름으로 허용된 규칙(host, host_port)은 이름이
// 같으면 푼 주소 전부를 허용한다. 그 밖은 푼 주소마다 CIDR 규칙을 본다. 허용된 첫 주소를
// 돌려준다 — 호출자는 **그 주소로** 연결한다.
func (l *List) Resolve(ctx context.Context, host string, port int) (netip.Addr, []netip.Addr, error) {
	host = strings.TrimSuffix(strings.ToLower(strings.TrimSpace(host)), ".")
	var addrs []netip.Addr
	if a, err := netip.ParseAddr(strings.Trim(host, "[]")); err == nil {
		addrs = []netip.Addr{a.Unmap()}
	} else {
		if !validHostname(host) {
			return netip.Addr{}, nil, fmt.Errorf("호스트 %q가 이름도 IP도 아니다", host)
		}
		rctx, cancel := context.WithTimeout(ctx, resolveTimeout)
		defer cancel()
		got, err := l.resolver(rctx, host)
		if err != nil {
			return netip.Addr{}, nil, fmt.Errorf("이름 %s를 풀지 못했다: %w", host, err)
		}
		addrs = got
	}
	for _, a := range addrs {
		if l.allowed(host, a, port) {
			return a, addrs, nil
		}
	}
	if l.Empty() {
		return netip.Addr{}, addrs, fmt.Errorf("%w: %s:%d는 루프백이 아니다. 허용 목록(--allow-target)이 없으면 루프백만 보낼 수 있다", ErrNotAllowed, host, port)
	}
	return netip.Addr{}, addrs, fmt.Errorf("%w: %s:%d는 허용 목록(--allow-target) 밖이다", ErrNotAllowed, host, port)
}

func (l *List) allowed(host string, a netip.Addr, port int) bool {
	if l.Empty() {
		return a.IsLoopback()
	}
	for _, r := range l.rules {
		if r.port != 0 && r.port != port {
			continue
		}
		switch r.Kind {
		case KindHost, KindHostPort:
			if r.host == host {
				return true
			}
		default:
			if r.prefix.Contains(a) {
				return true
			}
		}
	}
	return false
}

// hostnameByte는 이름에 쓸 수 있는 글자인지 본다(정규식 대신 바이트 비교).
func hostnameByte(c byte) bool {
	return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '-' || c == '.'
}
