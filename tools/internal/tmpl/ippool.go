package tmpl

import (
	"fmt"
	"math/big"
	"math/rand/v2"
	"net/netip"
)

// DefaultIPv4CIDRs는 cidr을 주지 않았을 때 쓰는 대역이다. **문서·공유용으로 예약된 대역만**
// 쓴다 — 실제 고객 주소처럼 보이지 않게(AGENTS.md §8, docs/coding-rules.md §3.5).
// 순서대로 채운다: TEST-NET 세 개(RFC 5737, 762개)가 먼저 차고, 넘치면 RFC 6598에서.
// 원본 gen의 규칙과 같다(B1 §6).
var DefaultIPv4CIDRs = []string{"192.0.2.0/24", "198.51.100.0/24", "203.0.113.0/24", "100.64.0.0/10"}

// buildIPPool은 cidrs에서 서로 다른 주소 want개를 고른다(대역이 작으면 그만큼만).
//
// 대역을 **순서대로** 채운다(앞 대역이 먼저 찬다). Zipf로 고르면 풀의 앞쪽이 자주 나오므로
// 앞 대역 주소가 "많이 보이는 주소"가 된다. r은 이 생성기 전용 난수원이다 — 같은 seed와
// 같은 설정이면 같은 풀이 나와야 재현된다.
func buildIPPool(cidrs []string, want int, r *rand.Rand) ([][]byte, error) {
	if len(cidrs) == 0 {
		cidrs = DefaultIPv4CIDRs
	}
	out := make([][]byte, 0, want)
	for _, c := range cidrs {
		if len(out) >= want {
			break
		}
		p, err := netip.ParsePrefix(c)
		if err != nil {
			return nil, fmt.Errorf("CIDR %q: %w", c, err)
		}
		p = p.Masked()
		addrs := samplePrefix(p, want-len(out), r)
		for _, a := range addrs {
			out = append(out, a.AppendTo(nil))
		}
	}
	if len(out) == 0 {
		return nil, fmt.Errorf("CIDR %v에서 쓸 수 있는 주소가 없다", cidrs)
	}
	return out, nil
}

// samplePrefix는 대역 p에서 서로 다른 호스트 주소를 최대 n개 고른다.
// IPv4 /30보다 넓으면 네트워크·브로드캐스트 주소를 뺀다.
func samplePrefix(p netip.Prefix, n int, r *rand.Rand) []netip.Addr {
	hostBits := p.Addr().BitLen() - p.Bits()
	skipEnds := p.Addr().Is4() && hostBits >= 2
	// 호스트 수. IPv6 /64는 2^64라 big으로 센다.
	size := new(big.Int).Lsh(big.NewInt(1), uint(hostBits))
	if skipEnds {
		size.Sub(size, big.NewInt(2))
	}
	if size.Sign() <= 0 {
		return nil
	}
	if size.IsInt64() && size.Int64() <= int64(n)*2 {
		// 작은 대역은 전부 펼쳐 섞는다(뽑기를 되풀이하면 끝에서 오래 걸린다).
		total := int(size.Int64())
		idx := r.Perm(total)
		if len(idx) > n {
			idx = idx[:n]
		}
		out := make([]netip.Addr, 0, len(idx))
		for _, i := range idx {
			off := uint64(i)
			if skipEnds {
				off++
			}
			out = append(out, addOffset(p.Addr(), off))
		}
		return out
	}
	seen := make(map[netip.Addr]struct{}, n)
	out := make([]netip.Addr, 0, n)
	for len(out) < n {
		a := randomHost(p, hostBits, skipEnds, size, r)
		if _, dup := seen[a]; dup {
			continue
		}
		seen[a] = struct{}{}
		out = append(out, a)
	}
	return out
}

func randomHost(p netip.Prefix, hostBits int, skipEnds bool, size *big.Int, r *rand.Rand) netip.Addr {
	if hostBits <= 62 {
		off := r.Uint64N(uint64(size.Int64()))
		if skipEnds {
			off++
		}
		return addOffset(p.Addr(), off)
	}
	// 64비트를 넘는 IPv6 호스트 공간: 낮은 64비트만 무작위로 채운다(그래도 2^64개다).
	b := p.Addr().As16()
	v := r.Uint64()
	for i := 0; i < 8; i++ {
		b[15-i] = byte(v >> (8 * i))
	}
	return netip.AddrFrom16(b)
}

// addOffset은 a에 off를 더한 주소다(낮은 64비트 안에서).
func addOffset(a netip.Addr, off uint64) netip.Addr {
	if a.Is4() {
		b := a.As4()
		v := uint64(b[0])<<24 | uint64(b[1])<<16 | uint64(b[2])<<8 | uint64(b[3])
		v += off
		return netip.AddrFrom4([4]byte{byte(v >> 24), byte(v >> 16), byte(v >> 8), byte(v)})
	}
	b := a.As16()
	carry := off
	for i := 15; i >= 0 && carry > 0; i-- {
		s := uint64(b[i]) + (carry & 0xff)
		b[i] = byte(s)
		carry = (carry >> 8) + (s >> 8)
	}
	return netip.AddrFrom16(b)
}
