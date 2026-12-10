// 카운터·상태 로그(장비가 주기적으로 보내는 통계) 생성기 (B5).
//
// 이벤트 로그(gen.Generator)는 EPS 비율로 모듈을 섞지만, 카운터 로그는 **장비·존·인터페이스마다
// 한 구간(Interval)에 한 줄**씩 와야 하고 칸끼리 맞아야 한다(total = 프로토콜 합, rx = tx + drop).
// 그래서 줄 하나가 아니라 **구간(tick) 하나**를 단위로 만든다: 구간마다 장비별 트래픽 상태를 한 번
// 계산하고, 모듈마다 그 상태를 자기 칸 이름으로 옮겨 적는다. 공격 구간(Attack_Start~Attack_End)에는
// 그 존의 인바운드 트래픽과 drop이 함께 솟는다.
//
// 칸 이름은 log-schema.json에서 찾는다. 이 파일의 프로파일 표(counterProfiles)에 적은 칸이 모듈에
// 없으면 NewCounter가 실패한다 — 스키마가 바뀌었는데 조용히 예시값으로 떨어지지 않게
// (docs/spec/security-content.md §5.3 "칸마다 명시 목록").
//
// 성능 규칙 (AGENTS.md §5.6): 계획·이름·버퍼는 NewCounter에서 한 번 만든다. AppendTick은 호출자의
// 버퍼에 append만 하고 할당하지 않는다(TestCounterAppendTickNoAlloc).
//
// 관련 문서: docs/plan/tasks/B5.md, docs/spec/security-content.md §5.3·§5.4.
package gen

import (
	"fmt"
	"math"
	"math/rand/v2"
	"strconv"
	"time"

	"github.com/life-coding/clips/tools/internal/logschema"
)

// DeltaUnit은 delta_time 칸에 적는 구간 길이의 단위다.
//
// 로그 정의의 설명은 둘 다 ms 기준 공식이지만 예시는 bridgePort 10, physicalPort 10008로 어긋난다
// (security-content.md §5.3 주의점). 수신 쪽 매핑은 이 칸에 기대지 않기로 했으므로(bps = 합 × 8 ÷ 버킷 초)
// 기본은 초로 두고, 어플라이언스에서 ms로 확인되면 바꿀 수 있게 남긴다.
type DeltaUnit string

const (
	DeltaSeconds DeltaUnit = "s"
	DeltaMillis  DeltaUnit = "ms"
)

// CounterModules는 카운터 생성기가 아는 모듈 키다. 순서는 security-content.md §5.4·§6의 우선순위이고,
// 모듈을 고르지 않았을 때의 기본 구성이자 한 구간 안에서 줄이 나오는 순서다.
var CounterModules = []string{
	"Attack_Start", "Attack_End",
	"bridgePort", "physicalPort", "dpxStatus", "NMS_Performance_Data",
	"stat_interface", "stat_allow_deny_traffic", "stat_system",
	"Aips_Interface", "Aips_Securityzone", "Aips_System_Resource",
}

// CounterConfig는 카운터 생성 설정이다. NewCounter가 복사해서 보관한다.
type CounterConfig struct {
	// Devices는 장비 유형마다 만들 장비 수다. 장비 이름은 "<유형>-01"부터다(B4 씨앗 장비와 같은 규칙).
	Devices int
	// Zones는 장비 하나의 존(DDOS)·인터페이스(NGFW·IPS)·보안 존(IPS) 수다.
	Zones int
	// Interval은 카운터 한 줄이 덮는 구간 길이이자 송출 주기다. 초 단위로 떨어져야 한다.
	Interval time.Duration
	// DeltaUnit은 delta_time 칸의 단위다.
	DeltaUnit DeltaUnit
	// BaseBps는 존 하나의 평상시 인바운드 트래픽(bit/s)이다. 존·장비·시각마다 이 값을 흔든다.
	BaseBps int64
	// AttackEvery는 장비 하나에서 공격이 시작하는 평균 간격이다. 0이면 공격을 만들지 않는다.
	// 공격은 Attack_Start·Attack_End 모듈이 있는 장비 유형에만 생긴다.
	AttackEvery time.Duration
	// AttackMin·AttackMax는 공격 하나의 길이 범위다.
	AttackMin, AttackMax time.Duration
	// AttackFactor는 공격 중 그 존의 인바운드 트래픽이 평상시의 몇 배가 되는지다.
	AttackFactor float64
}

// DefaultCounterConfig는 화면을 채우기에 알맞은 기본값이다. 10초 주기는 security-content.md §5.4
// ("장비·존마다 10초에 한 줄")를 따른다.
func DefaultCounterConfig() CounterConfig {
	return CounterConfig{
		Devices:      1,
		Zones:        4,
		Interval:     10 * time.Second,
		DeltaUnit:    DeltaSeconds,
		BaseBps:      200_000_000,
		AttackEvery:  15 * time.Minute,
		AttackMin:    2 * time.Minute,
		AttackMax:    6 * time.Minute,
		AttackFactor: 8,
	}
}

// 설정 상한. 줄 수가 (장비 × 존 × 모듈)로 곱해지므로 실수로 큰 값을 주어 수백만 줄이 되지 않게 한다.
const (
	MaxCounterDevices  = 64
	MaxCounterZones    = 32
	maxCounterInterval = time.Hour
	minBaseBps         = 1_000
	maxBaseBps         = 100_000_000_000 // 100 Gbps
	maxAttackFactor    = 100
)

func (c *CounterConfig) validate() error {
	switch {
	case c.Devices < 1 || c.Devices > MaxCounterDevices:
		return fmt.Errorf("장비 수는 1~%d이다: %d", MaxCounterDevices, c.Devices)
	case c.Zones < 1 || c.Zones > MaxCounterZones:
		return fmt.Errorf("존 수는 1~%d이다: %d", MaxCounterZones, c.Zones)
	case c.Interval < time.Second || c.Interval > maxCounterInterval || c.Interval%time.Second != 0:
		return fmt.Errorf("주기는 1초~1시간의 초 단위여야 한다: %s", c.Interval)
	case c.DeltaUnit != DeltaSeconds && c.DeltaUnit != DeltaMillis:
		return fmt.Errorf("delta_time 단위는 s 또는 ms다: %q", c.DeltaUnit)
	case c.BaseBps < minBaseBps || c.BaseBps > maxBaseBps:
		return fmt.Errorf("기준 bps는 %d~%d이다: %d", minBaseBps, int64(maxBaseBps), c.BaseBps)
	case c.AttackEvery < 0:
		return fmt.Errorf("공격 간격은 0(없음) 이상이다: %s", c.AttackEvery)
	}
	if c.AttackEvery == 0 {
		return nil
	}
	switch {
	case c.AttackEvery < c.Interval:
		return fmt.Errorf("공격 간격(%s)은 주기(%s) 이상이어야 한다", c.AttackEvery, c.Interval)
	case c.AttackMin < c.Interval || c.AttackMax < c.AttackMin:
		return fmt.Errorf("공격 길이는 주기 ≤ 최소(%s) ≤ 최대(%s)여야 한다", c.AttackMin, c.AttackMax)
	case c.AttackFactor < 1 || c.AttackFactor > maxAttackFactor:
		return fmt.Errorf("공격 배수는 1~%d이다: %v", maxAttackFactor, c.AttackFactor)
	}
	return nil
}

// 프로토콜 색인. bridgePort의 칸 순서(tcp, udp, icmp, icmpv6, etc)와 같다.
const (
	protoTCP = iota
	protoUDP
	protoICMP
	protoICMPv6
	protoEtc
	numProto
)

// 방향 색인.
const (
	dirIn = iota
	dirOut
	numDir
)

// 평상시 프로토콜 비율과 평균 패킷 크기(바이트). 업계 일반 관찰값(TCP가 대부분, ICMP는 작다)으로 잡은
// 어림값이다 — 화면의 모양을 그럴듯하게 하려는 것이지 측정값이 아니다.
var (
	protoShare   = [numProto]float64{0.72, 0.17, 0.035, 0.005, 0.07}
	protoPktSize = [numProto]float64{820, 480, 98, 110, 300}
)

// flow는 한 구간·한 방향·한 프로토콜의 양이다. 통과(tx)는 rx − drop으로 정한다 — 그래야 어느 모듈에서도
// rx ≥ tx + drop이 성립한다.
type flow struct {
	rxBytes, rxPkts     int64
	dropBytes, dropPkts int64
}

func (f flow) txBytes() int64 { return f.rxBytes - f.dropBytes }
func (f flow) txPkts() int64  { return f.rxPkts - f.dropPkts }

func (f *flow) add(o flow) {
	f.rxBytes += o.rxBytes
	f.rxPkts += o.rxPkts
	f.dropBytes += o.dropBytes
	f.dropPkts += o.dropPkts
}

// zoneTraffic은 존(인터페이스) 하나의 한 구간 트래픽이다.
type zoneTraffic struct {
	dir [numDir][numProto]flow
}

// sum은 한 방향의 프로토콜 합이다.
func (z *zoneTraffic) sum(d int) flow {
	var f flow
	for p := 0; p < numProto; p++ {
		f.add(z.dir[d][p])
	}
	return f
}

// attackState는 장비 하나의 공격 상태다. 장비마다 한 번에 공격 하나만 둔다.
type attackState struct {
	active     bool
	zone       int
	proto      int
	startTick  int64
	endTick    int64 // 이 구간부터 공격이 없다
	nextTick   int64 // 다음 공격을 시작할 수 있는 구간
	id         [36]byte
	started    bool  // 이번 구간에 시작했다(Attack_Start를 낸다)
	ended      bool  // 이번 구간에 끝났다(Attack_End를 낸다)
	durationMS int64 // 끝난 공격의 길이
}

// counterGroup은 장비 유형 하나(모듈의 device 값)에 속한 장비들의 상태다.
type counterGroup struct {
	typeName  string
	devOffset int // pools.devIDs에서 이 유형이 쓰는 첫 색인. 유형끼리 장비 ID가 겹치지 않게
	attacks   bool

	traffic [][]zoneTraffic // [장비][존]
	total   []zoneTraffic   // [장비] 존 합
	attack  []attackState   // [장비]
	load    []float64       // [장비] 처리 용량 대비 부하(0~). 자원 칸(cpu 등)이 따라간다
}

// CounterGenerator는 카운터·상태 로그를 구간 단위로 만든다.
//
// **스레드 안전하지 않다.** 공격 상태가 구간마다 이어지므로 생성기 하나를 goroutine 하나가 처음부터
// 끝까지 순서대로 쓴다. 같은 Seed·같은 설정·같은 시각 열이면 같은 바이트가 나온다.
type CounterGenerator struct {
	cfg      CounterConfig
	secs     float64        // Interval(초)
	wallZone *time.Location // 시간대 없는 시각 칸의 시간대(Options.DeviceTZ)
	rng      *rand.Rand
	ctx      evctx
	pools    *pools
	groups   []*counterGroup
	modules  []*counterModule
	tick     int64
	maxLines int

	attacksStarted int64
}

// NewCounter는 카운터 생성기를 만든다. mods는 CounterModules에 있는 모듈이어야 하고 줄은 mods 순서로
// 나온다. opt의 Seed·Syslog 설정을 쓴다(장비 수는 cfg가 정한다).
func NewCounter(mods []*logschema.Module, cfg CounterConfig, opt Options) (*CounterGenerator, error) {
	if len(mods) == 0 {
		return nil, fmt.Errorf("생성할 카운터 모듈이 없다")
	}
	if err := cfg.validate(); err != nil {
		return nil, fmt.Errorf("카운터 설정: %w", err)
	}
	g := &CounterGenerator{cfg: cfg, secs: cfg.Interval.Seconds(), wallZone: opt.wallZone()}

	// 장비 유형별 무리를 먼저 정해야 장비 ID 풀의 크기를 안다.
	byType := map[string]*counterGroup{}
	kinds := make([]counterKind, len(mods))
	for i, m := range mods {
		k, ok := counterProfiles[m.Key]
		if !ok {
			return nil, fmt.Errorf("모듈 %s는 카운터 모듈이 아니다 (쓸 수 있는 값: %v)", m.Key, CounterModules)
		}
		kinds[i] = k
		typeName := devicePrefix(m)
		grp := byType[typeName]
		if grp == nil {
			grp = &counterGroup{typeName: typeName, devOffset: len(g.groups) * cfg.Devices}
			byType[typeName] = grp
			g.groups = append(g.groups, grp)
		}
		if (k == kindAttackStart || k == kindAttackEnd) && cfg.AttackEvery > 0 {
			grp.attacks = true
		}
	}

	opt.DeviceCardinality = len(g.groups) * cfg.Devices
	if err := opt.normalize(); err != nil {
		return nil, fmt.Errorf("생성 설정: %w", err)
	}
	g.rng = rand.New(rand.NewPCG(opt.Seed, counterStream)) //nolint:gosec // 시험 데이터 분포. 암호학적 난수가 필요하지 않다 (docs/coding-rules.md §3.6)
	g.ctx.rng = g.rng
	b := &builder{pools: buildPools(opt), opt: opt}
	g.pools = b.pools

	for _, grp := range g.groups {
		grp.traffic = make([][]zoneTraffic, cfg.Devices)
		for d := range grp.traffic {
			grp.traffic[d] = make([]zoneTraffic, cfg.Zones)
		}
		grp.total = make([]zoneTraffic, cfg.Devices)
		grp.attack = make([]attackState, cfg.Devices)
		grp.load = make([]float64, cfg.Devices)
		if grp.attacks {
			for d := range grp.attack {
				// 첫 공격은 평균 간격의 절반 안에 시작한다 — 짧게 돌려도 공격 구간이 하나는 보이게.
				grp.attack[d].nextTick = g.rng.Int64N(g.ticksOf(cfg.AttackEvery)/2 + 1)
			}
		}
	}

	names := newCounterNames(cfg.Zones)
	for i, m := range mods {
		cm, err := newCounterModule(b, m, kinds[i], byType[devicePrefix(m)], names, &g.cfg)
		if err != nil {
			return nil, fmt.Errorf("모듈 %s: %w", m.Key, err)
		}
		g.modules = append(g.modules, cm)
		g.maxLines += cm.maxRows()
	}
	return g, nil
}

// counterStream은 카운터 생성기의 PCG 스트림 번호다. 이벤트 워커(0, 1, 2…)와 겹치지 않게 큰 값을 쓴다.
const counterStream = 1 << 40

// Interval은 구간 길이다.
func (g *CounterGenerator) Interval() time.Duration { return g.cfg.Interval }

// MaxLinesPerTick은 구간 하나가 낼 수 있는 최대 줄 수다(공격 시작·끝 줄 포함). 버퍼 크기를 잡는 데 쓴다.
func (g *CounterGenerator) MaxLinesPerTick() int { return g.maxLines }

// Ticks는 지금까지 만든 구간 수다.
func (g *CounterGenerator) Ticks() int64 { return g.tick }

// AttacksStarted는 지금까지 시작한 공격 수다.
func (g *CounterGenerator) AttacksStarted() int64 { return g.attacksStarted }

// ticksOf는 시간을 구간 수로 바꾼다(최소 1).
func (g *CounterGenerator) ticksOf(d time.Duration) int64 {
	n := int64(d / g.cfg.Interval)
	if n < 1 {
		n = 1
	}
	return n
}

// AppendTick은 시각 t에 끝나는 구간 하나의 줄을 전부 dst 뒤에 붙인다. offs에는 줄마다 dst 안의 시작
// 위치를 붙인다(줄 경계. 개행은 붙이지 않는다 — 프레이밍은 전송 계층이 정한다).
//
// 호출할 때마다 다음 구간으로 넘어간다. t는 호출자가 정한다(과거 구간 채우기면 과거 시각). 보통
// 직전 t + Interval이다. 할당하지 않는다 — dst·offs의 용량이 모자랄 때만 append가 늘린다.
func (g *CounterGenerator) AppendTick(dst []byte, offs []int, t time.Time) ([]byte, []int) {
	g.advanceAttacks()
	g.computeTraffic(t)
	c := &g.ctx
	c.time = t
	c.wall = t.In(g.wallZone)
	c.seq = uint64(g.tick)
	for _, m := range g.modules {
		for dev := 0; dev < g.cfg.Devices; dev++ {
			c.devIdx = dev
			rows := m.rows(dev)
			for r := 0; r < rows; r++ {
				m.fill(g, dev, r)
				offs = append(offs, len(dst))
				dst = m.appendRow(dst, c)
			}
		}
	}
	g.tick++
	return dst, offs
}

// advanceAttacks는 이번 구간에 끝나는 공격과 시작하는 공격을 정한다. 공격은 [startTick, endTick)
// 구간에 걸린다 — Attack_Start 구간부터 카운터가 솟고, Attack_End 구간에는 이미 평상시다.
func (g *CounterGenerator) advanceAttacks() {
	k := g.tick
	for _, grp := range g.groups {
		if !grp.attacks {
			continue
		}
		for d := range grp.attack {
			a := &grp.attack[d]
			a.started, a.ended = false, false
			switch {
			case a.active && k >= a.endTick:
				a.active, a.ended = false, true
				a.durationMS = (a.endTick - a.startTick) * g.cfg.Interval.Milliseconds()
				every := g.ticksOf(g.cfg.AttackEvery)
				a.nextTick = k + every/2 + g.rng.Int64N(every+1)
			case !a.active && k >= a.nextTick:
				g.startAttack(a)
			}
		}
	}
}

// 공격 프로토콜 비율. 볼륨 공격은 UDP(반사·증폭)와 TCP SYN이 대부분이다.
var attackProtoCum = [3]struct {
	cum   float64
	proto int
}{{0.5, protoUDP}, {0.85, protoTCP}, {1, protoICMP}}

func (g *CounterGenerator) startAttack(a *attackState) {
	k := g.tick
	minT, maxT := g.ticksOf(g.cfg.AttackMin), g.ticksOf(g.cfg.AttackMax)
	a.active, a.started = true, true
	a.zone = g.rng.IntN(g.cfg.Zones)
	u := g.rng.Float64()
	for _, p := range attackProtoCum {
		if u < p.cum {
			a.proto = p.proto
			break
		}
	}
	a.startTick = k
	a.endTick = k + minT + g.rng.Int64N(maxT-minT+1)
	fillUUID(&a.id, g.rng.Uint64(), g.rng.Uint64())
	g.attacksStarted++
}

const hexDigits = "0123456789abcdef"

// fillUUID는 버전 4 모양의 UUID 문자열(8-4-4-4-12)을 만든다. 공격 ID는 시험 데이터라 난수원이 PCG여도 된다.
func fillUUID(out *[36]byte, hi, lo uint64) {
	var raw [16]byte
	for i := 0; i < 8; i++ {
		raw[i] = byte(hi >> (8 * i))
		raw[8+i] = byte(lo >> (8 * i))
	}
	raw[6] = raw[6]&0x0f | 0x40 // 버전 4 (RFC 9562 §5.4)
	raw[8] = raw[8]&0x3f | 0x80 // variant 10
	j := 0
	for i, v := range raw {
		if i == 4 || i == 6 || i == 8 || i == 10 {
			out[j] = '-'
			j++
		}
		out[j] = hexDigits[v>>4]
		out[j+1] = hexDigits[v&0x0f]
		j += 2
	}
}

// computeTraffic은 이번 구간의 장비·존별 트래픽을 정한다. 모든 모듈이 이 값 하나에서 칸을 옮겨 적으므로
// 모듈끼리도 맞는다(예: stat_allow_deny_traffic의 허용 + 차단 = stat_interface의 수신 합).
func (g *CounterGenerator) computeTraffic(t time.Time) {
	// 하루 주기: 정오(UTC)에 가장 많고 자정에 가장 적다. 시각에서 정하므로 과거 구간 채우기도 같은 모양이다.
	day := float64(t.Unix()%86400) / 86400
	diurnal := 0.75 + 0.25*math.Sin(2*math.Pi*(day-0.25))
	capacity := float64(g.cfg.BaseBps) * float64(g.cfg.Zones) * 2

	for _, grp := range g.groups {
		for d := 0; d < g.cfg.Devices; d++ {
			devScale := 1 - 0.15*float64(d)/float64(g.cfg.Devices)
			a := &grp.attack[d]
			total := &grp.total[d]
			*total = zoneTraffic{}
			for z := 0; z < g.cfg.Zones; z++ {
				zw := 1 / (1 + 0.6*float64(z))
				inBytes := float64(g.cfg.BaseBps) / 8 * g.secs * devScale * zw * diurnal * g.jitter(0.15)
				outBytes := inBytes * 0.4 * g.jitter(0.2)
				zt := &grp.traffic[d][z]
				g.fillDir(&zt.dir[dirIn], inBytes, 0.002+0.008*g.rng.Float64())
				g.fillDir(&zt.dir[dirOut], outBytes, 0.0005+0.0015*g.rng.Float64())
				if a.active && a.zone == z {
					g.addAttack(&zt.dir[dirIn][a.proto], inBytes, a)
				}
				for dir := 0; dir < numDir; dir++ {
					for p := 0; p < numProto; p++ {
						total.dir[dir][p].add(zt.dir[dir][p])
					}
				}
			}
			inBps := float64(total.sum(dirIn).rxBytes) * 8 / g.secs
			grp.load[d] = inBps / capacity
		}
	}
}

// jitter는 1 ± r 범위의 배수다.
func (g *CounterGenerator) jitter(r float64) float64 { return 1 - r + 2*r*g.rng.Float64() }

// fillDir은 한 방향의 바이트를 프로토콜로 나누고 패킷·drop을 정한다.
func (g *CounterGenerator) fillDir(fs *[numProto]flow, bytes, dropRatio float64) {
	for p := 0; p < numProto; p++ {
		pb := bytes * protoShare[p] * g.jitter(0.1)
		size := protoPktSize[p] * g.jitter(0.08)
		pkts := round64(pb / size)
		drop := round64(float64(pkts) * dropRatio)
		fs[p] = flow{rxBytes: pkts * int64(size), rxPkts: pkts, dropPkts: drop, dropBytes: drop * int64(size)}
	}
}

// addAttack은 공격 트래픽을 더한다. 작은 패킷이 대부분이고 대부분 막힌다 — drop 칸이 솟는 이유다.
func (g *CounterGenerator) addAttack(f *flow, baseBytes float64, a *attackState) {
	ramp := 1.0
	if g.tick == a.startTick || g.tick == a.endTick-1 {
		ramp = 0.6 // 시작·끝 구간은 구간 일부만 공격이다
	}
	bytes := baseBytes * g.cfg.AttackFactor * ramp * g.jitter(0.1)
	size := 64 + float64(g.rng.IntN(64))
	pkts := round64(bytes / size)
	drop := round64(float64(pkts) * (0.9 + 0.08*g.rng.Float64()))
	f.add(flow{rxBytes: pkts * int64(size), rxPkts: pkts, dropPkts: drop, dropBytes: drop * int64(size)})
}

func round64(x float64) int64 {
	if x <= 0 {
		return 0
	}
	return int64(x + 0.5)
}

// perSecond는 구간 양을 초당 값으로 바꾼다(반올림).
func (g *CounterGenerator) perSecond(v int64) int64 { return round64(float64(v) / g.secs) }

// bitsPerSecond는 구간 바이트를 bps로 바꾼다.
func (g *CounterGenerator) bitsPerSecond(bytes int64) int64 {
	return round64(float64(bytes) * 8 / g.secs)
}

// deltaTime은 delta_time 칸 값이다.
func (g *CounterGenerator) deltaTime() int64 {
	if g.cfg.DeltaUnit == DeltaMillis {
		return g.cfg.Interval.Milliseconds()
	}
	return int64(g.secs)
}

// usage는 부하에 따른 사용률(%)이다. base에서 시작해 부하에 비례해 오르고 99.9를 넘지 않는다.
func (g *CounterGenerator) usage(base, perLoad, load float64) float64 {
	v := base + perLoad*load + (g.rng.Float64()-0.5)*4
	return math.Max(0.5, math.Min(99.9, v))
}

// appendFixed는 소수 dec자리로 적는다.
func appendFixed(dst []byte, v float64, dec int) []byte {
	return strconv.AppendFloat(dst, v, 'f', dec, 64)
}
