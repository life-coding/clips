// 생성에 쓰는 값 풀. 시작할 때 한 번 만들고 그 뒤로는 읽기만 한다.
//
// 관련 문서: docs/plan/tasks/B1.md §산출물(분포), docs/coding-rules.md §3.5.
package gen

import (
	"fmt"
	"math/rand/v2"
	"strconv"
)

// DefaultCountries는 국가 분포의 기본값이다. ISO 3166-1 alpha-2 대문자다
// (spec/journal/record.proto의 country 표기와 같다).
var DefaultCountries = []WeightedValue{
	{"KR", 40}, {"US", 20}, {"CN", 12}, {"JP", 8}, {"RU", 6},
	{"DE", 4}, {"FR", 3}, {"NL", 3}, {"VN", 2}, {"BR", 2},
}

// DefaultPorts는 포트 분포의 기본값이다. IANA 표준 포트이므로 장비별 지식이
// 아니다 (ADR-0009).
var DefaultPorts = []WeightedValue{
	{"443", 30}, {"80", 20}, {"53", 10}, {"22", 6}, {"3389", 5},
	{"445", 5}, {"25", 4}, {"8080", 4}, {"123", 3}, {"161", 3},
}

// DefaultProtoNumbers / DefaultProtoNames는 프로토콜 분포의 기본값이다.
// IANA 프로토콜 번호(6=TCP, 17=UDP, 1=ICMP, 47=GRE)다.
var (
	DefaultProtoNumbers = []WeightedValue{{"6", 55}, {"17", 35}, {"1", 8}, {"47", 2}}
	DefaultProtoNames   = []WeightedValue{{"TCP", 55}, {"UDP", 35}, {"ICMP", 8}, {"GRE", 2}}
)

// exampleDomain은 생성 도메인의 꼬리다. RFC 2606이 문서·예시용으로 예약한
// 이름이라 실제 조직을 가리키지 않는다 (docs/coding-rules.md §3.5).
const exampleDomain = ".example.com"

// 생성 IP가 쓰는 대역. **실제처럼 보이는 주소를 만들지 않기 위해 문서·사설용으로
// 예약된 대역만 쓴다** (docs/coding-rules.md §3.5).
//
//	RFC 5737  192.0.2.0/24, 198.51.100.0/24, 203.0.113.0/24  문서용(TEST-NET-1/2/3)
//	RFC 6598  100.64.0.0/10                                   CGNAT 공유 대역
//	RFC 1918  10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16       사설
//
// 공인처럼 보이게 쓸 수 있는 대역은 TEST-NET 3개(호스트 254개씩, 합 762개)뿐이다.
// 그보다 많은 고유 공인 주소가 필요하면 100.64.0.0/10에서 채운다. 저장소 비교에
// 필요한 것은 **고유값 수**이고 주소가 어느 대역인지는 영향이 없다.
var testNetPrefixes = [3][3]byte{
	{192, 0, 2},
	{198, 51, 100},
	{203, 0, 113},
}

const (
	// testNetHosts는 TEST-NET 한 대역에서 쓸 호스트 수다(.1 ~ .254).
	testNetHosts = 254
	// maxHostOctet은 마지막 옥텟에 쓸 값의 개수다. 0(네트워크)과 255(브로드캐스트)를 뺀다.
	maxHostOctet = 254
)

// pools는 여러 워커가 함께 읽는 **불변** 값 집합이다.
//
// 이벤트마다 문자열을 만들지 않기 위해 시작할 때 한 번만 만든다. 담긴 []byte는
// 생성 중에 절대 수정하지 않는다. 그래서 워커 여러 개가 락 없이 함께 읽어도 된다.
type pools struct {
	srcIP, dstIP *weighted // Zipf 가중치
	srcCC, dstCC [][]byte  // srcIP.values[i]에 붙은 국가. 같은 색인을 쓴다
	anyCC        *weighted
	ports        *weighted
	portRandom   float64 // 이 확률로 1024~65535 난수 포트를 쓴다
	users        *weighted
	domains      *weighted
	devIDs       [][]byte
	protoNum     *weighted
	protoName    *weighted
	actions      *weighted // 비어 있으면 스키마 example을 그대로 쓴다
	sessionSpace uint64
}

// buildPools는 분포 설정에서 값 풀을 만든다.
//
// 결과는 Options.Seed에만 의존한다. 워커 수를 바꿔도 풀은 같다. 그래서
// --seed를 고정하면 같은 데이터셋이 나온다 (B1 완료 기준).
func buildPools(opt Options) *pools {
	// 통계용 분포이므로 암호학적 난수가 필요 없다 (docs/coding-rules.md §3.6).
	// 상수는 풀 전용 스트림을 시드와 분리하기 위한 값이다.
	const poolStream = 0x5eedc10c
	r := rand.New(rand.NewPCG(opt.Seed, poolStream)) //nolint:gosec // 부하 생성용 분포. 암호학적 난수가 필요하지 않다 (docs/coding-rules.md §3.6)

	cc := buildWeighted(opt.Countries)
	p := &pools{
		anyCC:        cc,
		ports:        buildWeighted(opt.Ports),
		portRandom:   opt.PortRandomRatio,
		protoNum:     buildWeighted(DefaultProtoNumbers),
		protoName:    buildWeighted(DefaultProtoNames),
		actions:      buildWeighted(opt.Actions),
		sessionSpace: uint64(opt.SessionCardinality),
	}

	srcIPs, srcCC := buildIPSet(r, opt.IPCardinality, cc, true)
	dstIPs, dstCC := buildIPSet(r, opt.IPCardinality, cc, false)
	p.srcIP, p.srcCC = newZipf(srcIPs, opt.ZipfS), srcCC
	p.dstIP, p.dstCC = newZipf(dstIPs, opt.ZipfS), dstCC

	users := make([][]byte, opt.UserCardinality)
	for i := range users {
		// 실제 사람 이름을 쓰지 않는다 (docs/coding-rules.md §3.5).
		users[i] = []byte("user" + strconv.Itoa(i+1))
	}
	p.users = newZipf(users, opt.ZipfS)

	domains := make([][]byte, opt.DomainCardinality)
	for i := range domains {
		domains[i] = []byte("host" + strconv.Itoa(i+1) + exampleDomain)
	}
	p.domains = newZipf(domains, opt.ZipfS)

	p.devIDs = make([][]byte, opt.DeviceCardinality)
	for i := range p.devIDs {
		p.devIDs[i] = []byte(hex6(r.Uint64()))
	}
	return p
}

// buildIPSet은 고유 IP n개와 각 IP에 붙은 국가를 만든다.
//
// privateMix가 true면 사설 대역을 섞는다(출발지가 내부망인 트래픽 로그를
// 재현한다). 사설 주소에는 국가를 비워 둔다 — GeoIP가 내부 주소를 못 찾는
// 상황이 실제로 흔하고, 조회 결과가 빈 필드도 저장소 비교에 포함되어야 한다.
//
// 돌려준 두 슬라이스는 길이가 같고 색인이 대응한다. 호출자는 수정하지 않는다.
func buildIPSet(r *rand.Rand, n int, cc *weighted, privateMix bool) ([][]byte, [][]byte) {
	const privateRatio = 0.6 // 트래픽 로그의 출발지는 대부분 내부망이다

	ips := make([][]byte, n)
	ccs := make([][]byte, n)
	publicSeen := 0
	for i := 0; i < n; i++ {
		if privateMix && r.Float64() < privateRatio {
			ips[i] = privateIP(r)
			ccs[i] = nil // 사설 주소: GeoIP 미해석
			continue
		}
		ips[i] = publicIP(r, publicSeen)
		ccs[i] = cc.pick(r)
		publicSeen++
	}
	return ips, ccs
}

// privateIP는 RFC 1918 대역에서 주소 하나를 만든다.
func privateIP(r *rand.Rand) []byte {
	switch r.IntN(3) {
	case 0:
		return ipv4Bytes(10, byte(r.IntN(256)), byte(r.IntN(256)), byte(1+r.IntN(maxHostOctet)))
	case 1:
		return ipv4Bytes(172, byte(16+r.IntN(16)), byte(r.IntN(256)), byte(1+r.IntN(maxHostOctet)))
	default:
		return ipv4Bytes(192, 168, byte(r.IntN(256)), byte(1+r.IntN(maxHostOctet)))
	}
}

// publicIP는 공인처럼 보이는 주소 하나를 만든다.
//
// nth번째 공인 주소는 TEST-NET 3개 대역을 먼저 순서대로 채운다. 762개를 넘으면
// RFC 6598 100.64.0.0/10에서 난수로 뽑는다.
func publicIP(r *rand.Rand, nth int) []byte {
	if nth < len(testNetPrefixes)*testNetHosts {
		p := testNetPrefixes[nth/testNetHosts]
		return ipv4Bytes(p[0], p[1], p[2], byte(1+nth%testNetHosts))
	}
	// 100.64.0.0/10 → 두 번째 옥텟은 64~127이다.
	return ipv4Bytes(100, byte(64+r.IntN(64)), byte(r.IntN(256)), byte(1+r.IntN(maxHostOctet)))
}

// ipv4Bytes는 점 표기 문자열을 바이트로 만든다. 생성 시작 때만 호출한다.
func ipv4Bytes(a, b, c, d byte) []byte {
	return []byte(fmt.Sprintf("%d.%d.%d.%d", a, b, c, d))
}

// hex6은 장비 ID 표기(log-schema의 example "4806bc")와 같은 6자리 16진수다.
func hex6(v uint64) string {
	const digits = "0123456789abcdef"
	var b [6]byte
	for i := 5; i >= 0; i-- {
		b[i] = digits[v&0xf]
		v >>= 4
	}
	return string(b[:])
}
