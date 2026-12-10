// 카운터 모듈별로 트래픽 상태를 칸에 옮겨 적는 부분 (B5).
//
// 모듈마다 "어느 칸에 무엇을 쓰는지"를 칸 이름 목록(slot)으로 적는다. 목록에 없는 칸은 이벤트 생성기와
// 같은 규칙(plan.go의 classify)으로 채운다 — 머리(날짜·시각·모듈 코드)·호스트 이름·펌웨어 버전 같은 것.
// 장비 유형 이름으로 분기하지 않고 **모듈 키 → 프로파일** 표 하나로 정한다. 도구의 시험 데이터 지식이고
// 데이터 엔진의 분기가 아니다(ADR-0009는 엔진 규칙).
//
// 관련 문서: docs/spec/security-content.md §5.3(모듈 → 칸 → 위젯), docs/plan/tasks/B5.md.
package gen

import (
	"fmt"
	"strconv"
	"strings"

	"github.com/life-coding/clips/tools/internal/logschema"
)

type counterKind int

const (
	kindAttackStart counterKind = iota
	kindAttackEnd
	kindBridgePort     // 존 × 방향 × 결과 × 프로토콜 (DDOS bridgePort)
	kindPhysicalPort   // 포트별 rx·tx 합계 (DDOS physicalPort)
	kindDeviceStatus   // 장비 자원 + 인/아웃 bps·pps (DDOS dpxStatus)
	kindDeviceMaxAvg   // 자원 최고·평균 (DDOS NMS_Performance_Data)
	kindIfaceRxTx      // 인터페이스 × 프로토콜 rx·tx (NGFW stat_interface)
	kindAllowDeny      // 허용·차단 합 (NGFW stat_allow_deny_traffic)
	kindSystemUsage    // 자원 (NGFW stat_system)
	kindIfaceInspect   // 인터페이스 × 프로토콜 검사 결과 (IPS Aips_Interface)
	kindZoneInspect    // 보안 존 × 방향 × 프로토콜 검사 결과 (IPS Aips_Securityzone)
	kindSystemResource // 자원 + 코어별 (IPS Aips_System_Resource)
)

// counterProfiles는 모듈 키 → 프로파일이다. CounterModules와 같은 집합이어야 한다(TestCounterProfilesComplete).
var counterProfiles = map[string]counterKind{
	"Attack_Start":            kindAttackStart,
	"Attack_End":              kindAttackEnd,
	"bridgePort":              kindBridgePort,
	"physicalPort":            kindPhysicalPort,
	"dpxStatus":               kindDeviceStatus,
	"NMS_Performance_Data":    kindDeviceMaxAvg,
	"stat_interface":          kindIfaceRxTx,
	"stat_allow_deny_traffic": kindAllowDeny,
	"stat_system":             kindSystemUsage,
	"Aips_Interface":          kindIfaceInspect,
	"Aips_Securityzone":       kindZoneInspect,
	"Aips_System_Resource":    kindSystemResource,
}

// 검사 장비(NGFW·IPS)의 프로토콜 네 갈래. ICMP는 ICMPv6를 합친다.
const (
	inspTCP = iota
	inspUDP
	inspICMP
	inspEtc
	numInsp
)

var inspProtoNames = [numInsp]string{"TCP", "UDP", "ICMP", "ETC"}

// inspFlow는 검사 장비 프로토콜 하나의 양이다.
func inspFlow(fs *[numProto]flow, q int) flow {
	switch q {
	case inspTCP:
		return fs[protoTCP]
	case inspUDP:
		return fs[protoUDP]
	case inspICMP:
		f := fs[protoICMP]
		f.add(fs[protoICMPv6])
		return f
	}
	return fs[protoEtc]
}

// ---- 칸 이름 목록(slot) ----

// bridgePort: {in,out}_{rx,tx,drop}_{tcp,udp,icmp,icmpv6,etc,total}_{bytes,pkts} 72칸 + 나머지.
var (
	bridgeDirs    = [numDir]string{"in", "out"}
	bridgeResults = [3]string{"rx", "tx", "drop"}
	bridgeProtos  = [numProto + 1]string{"tcp", "udp", "icmp", "icmpv6", "etc", "total"}
	bridgeUnits   = [2]string{"bytes", "pkts"}
	// bridgeAliases는 패턴을 벗어난 실제 칸 이름이다(log-schema.json bridgePort, security-content.md §5.3 주의점).
	bridgeAliases = map[string]string{"out_drop_icmpv6_pkts": "out_drop_icmp6_pkts"}
)

const bridgeFlowSlots = numDir * 3 * (numProto + 1) * 2

const (
	bsZoneName = bridgeFlowSlots + iota
	bsNifName
	bsNifTotal
	bsDeltaTime
	bsZoneType
	bsSummaryType
)

func bridgeSlot(dir, res, proto, unit int) int {
	return ((dir*3+res)*(numProto+1)+proto)*2 + unit
}

func bridgeSlotNames() []string {
	names := make([]string, bridgeFlowSlots, bridgeFlowSlots+6)
	for d := range bridgeDirs {
		for r := range bridgeResults {
			for p := range bridgeProtos {
				for u := range bridgeUnits {
					n := bridgeDirs[d] + "_" + bridgeResults[r] + "_" + bridgeProtos[p] + "_" + bridgeUnits[u]
					if a, ok := bridgeAliases[n]; ok {
						n = a
					}
					names[bridgeSlot(d, r, p, u)] = n
				}
			}
		}
	}
	return append(names, "zone_name", "nif_name", "nif_total", "delta_time", "zone_type", "summary_type")
}

const (
	ppZoneName = iota
	ppNifName
	ppNifTotal
	ppNifStatus
	ppDeltaTime
	ppRxBytes
	ppRxPkts
	ppRxDrop
	ppRxError
	ppRxJumbo
	ppTxBytes
	ppTxPkts
	ppTxDrop
	ppTxError
	ppTxJumbo
	ppZoneType
	ppSummaryType
	ppSpeed
	ppUse
	ppBypass
)

var physicalPortSlots = []string{
	"zone_name", "nif_name", "nif_total", "nif_status", "delta_time",
	"rx_total_bytes", "rx_total_pkts", "rx_drop_pkts", "rx_error_pkts", "rx_jumbo_pkts",
	"tx_total_bytes", "tx_total_pkts", "tx_drop_pkts", "tx_error_pkts", "tx_jumbo_pkts",
	"zone_type", "summary_type", "speed", "use", "bypass",
}

const (
	dsCPU = iota
	dsMemory
	dsHDD
	dsSession
	dsInData
	dsOutData
	dsInPkt
	dsOutPkt
	dsUptime
	dsDP0
	dsDP1
	dsCP
	dsTemp
	dsPsuUpper
	dsPsuLower
	dsPower
	dsFanCount
)

var deviceStatusSlots = []string{
	"cpu", "memory", "hdd", "session", "in_data", "out_data", "in_pkt", "out_pkt", "uptime",
	"dp0_core", "dp1_core", "cp_core", "cpu_temperature", "psu_upper", "psu_lower", "power_status", "fan_count",
}

var deviceMaxAvgSlots = []string{"cpu_max", "cpu_avg", "mem_max", "mem_avg", "hdd_max", "hdd_avg"}

const (
	atDuration = iota
	atZoneName
	atAttackID
	atZoneType
	atSummaryType
)

var attackSlots = []string{"duration", "zone_name", "attack_id", "zone_type", "summary_type"}

// stat_interface: 머리 9칸 + {tcp,udp,icmp,other,total}_{rx,tx}_{bytes,pkts,bps,pps} 40칸.
var (
	ifaceProtos = [numInsp + 1]string{"tcp", "udp", "icmp", "other", "total"}
	ifaceDirs   = [2]string{"rx", "tx"}
	ifaceUnits  = [4]string{"bytes", "pkts", "bps", "pps"}
)

const (
	ifInterface = iota
	ifZone
	ifType
	ifVlan
	ifRxErrors
	ifRxDropped
	ifTxErrors
	ifTxDropped
	ifCollisions
	ifFlowBase
)

func ifaceSlot(proto, dir, unit int) int { return ifFlowBase + (proto*2+dir)*4 + unit }

func ifaceSlotNames() []string {
	names := []string{"interface", "zone", "type", "vlan_id", "rx_errors", "rx_dropped", "tx_errors", "tx_dropped", "collisions"}
	names = append(names, make([]string, (numInsp+1)*2*4)...)
	for p := range ifaceProtos {
		for d := range ifaceDirs {
			for u := range ifaceUnits {
				names[ifaceSlot(p, d, u)] = ifaceProtos[p] + "_" + ifaceDirs[d] + "_" + ifaceUnits[u]
			}
		}
	}
	return names
}

var allowDenySlots = []string{"allow_bytes", "allow_pkts", "deny_bytes", "deny_pkts", "sessions"}

const (
	suCPU = iota
	suMemory
	suDisk
	suSession
	suCPUCount
	suTempPer
	suCPUPer
	suFanCount
)

var systemUsageSlots = []string{"cpu_usage", "memory_usage", "disk_usage", "session_usage", "cpu_count", "cpu_temperature_per", "cpu_usage_per", "fan_count"}

// 검사 결과(IPS): {rx,detect,block,allow,tx}_{pkts,pps,bytes,bps}. Aips_Securityzone에는 tx가 없다.
var (
	inspResults = [5]string{"rx", "detect", "block", "allow", "tx"}
	inspUnits   = [4]string{"pkts", "pps", "bytes", "bps"}
)

const (
	irRx = iota
	irDetect
	irBlock
	irAllow
	irTx
)

func inspSlot(base, res, unit int) int { return base + res*4 + unit }

const (
	iiInterface = iota
	iiProto
	iiRxDrop
	iiOversubPkts
	iiOversubBytes
	iiWQDropPkts
	iiWQDropBytes
	iiFlowBase
)

func ifaceInspectSlotNames() []string {
	names := []string{"interface", "proto", "rx_drop_pkts", "oversub_pkts", "oversub_bytes", "wq_drop_pkts", "wq_drop_bytes"}
	return appendInspNames(names, len(inspResults))
}

const (
	izDir = iota
	izZone
	izZoneGroup
	izProto
	izFlowBase
)

func zoneInspectSlotNames() []string {
	return appendInspNames([]string{"pkt_dir", "szone", "szone_group", "proto"}, irTx) // tx 없음
}

func appendInspNames(names []string, results int) []string {
	for r := 0; r < results; r++ {
		for u := range inspUnits {
			names = append(names, inspResults[r]+"_"+inspUnits[u])
		}
	}
	return names
}

// IPS 코어 수. log-schema.json Aips_System_Resource의 cpu0~cpu47, dp_count 예시 48.
const ipsCores = 48

const (
	srCPU = iota
	srDP
	srMemRes
	srMemUsage
	srMemUsed
	srDiskRes
	srDiskUsage
	srThreads
	srDPCount
	srCoreBase
)

func systemResourceSlotNames() []string {
	names := []string{"cpu_usage", "dp_usage", "mem_byte_resource", "mem_usage", "mem_byte_used", "disk_resource", "disk_usage", "thread_count", "dp_count"}
	for i := 0; i < ipsCores; i++ {
		names = append(names, "cpu"+strconv.Itoa(i))
	}
	return names
}

// slotNames는 프로파일의 칸 이름 목록이다.
func slotNames(k counterKind) []string {
	switch k {
	case kindAttackStart, kindAttackEnd:
		return attackSlots
	case kindBridgePort:
		return bridgeSlotNames()
	case kindPhysicalPort:
		return physicalPortSlots
	case kindDeviceStatus:
		return deviceStatusSlots
	case kindDeviceMaxAvg:
		return deviceMaxAvgSlots
	case kindIfaceRxTx:
		return ifaceSlotNames()
	case kindAllowDeny:
		return allowDenySlots
	case kindSystemUsage:
		return systemUsageSlots
	case kindIfaceInspect:
		return ifaceInspectSlotNames()
	case kindZoneInspect:
		return zoneInspectSlotNames()
	case kindSystemResource:
		return systemResourceSlotNames()
	}
	return nil
}

// ---- 이름 풀 ----

// counterNames는 존·인터페이스 이름이다. NewCounter에서 한 번 만들고 읽기만 한다.
type counterNames struct {
	ddosZones, bridgeNifs, ports [][]byte
	fwZones, ifaces              [][]byte
	ipsZones                     [][]byte
	ipsZoneGroup                 []byte
	totalZone, bridgeAll         []byte
	inspProtos                   [numInsp][]byte
	pktDirs                      [numDir][]byte
}

// 존 이름 예. 실제 고객 이름이 아닌 일반 용도 이름이다. 모자라면 "Zone09"처럼 번호를 붙인다.
var (
	ddosZoneNames = []string{"Web", "Mail", "DNS", "VPN", "Game", "Cloud", "Partner", "Branch"}
	fwZoneNames   = []string{"EXTERNAL", "INTERNAL", "DMZ", "SERVER", "GUEST", "MGMT"}
)

func nameList(n int, preset []string, format string) [][]byte {
	out := make([][]byte, n)
	for i := range out {
		if i < len(preset) {
			out[i] = []byte(preset[i])
		} else {
			out[i] = []byte(fmt.Sprintf(format, i+1))
		}
	}
	return out
}

func newCounterNames(zones int) *counterNames {
	n := &counterNames{
		ddosZones:    nameList(zones, ddosZoneNames, "Zone%02d"),
		bridgeNifs:   nameList(zones, nil, "br%d"),
		ports:        nameList(zones, nil, "eth%d"),
		fwZones:      nameList(zones, fwZoneNames, "ZONE%02d"),
		ifaces:       nameList(zones, nil, "eth%d"),
		ipsZones:     nameList(zones, nil, "Security Zone %d"),
		ipsZoneGroup: []byte("Security Zone Group 1"),
		// 합계 행 표기는 log-schema.json bridgePort·physicalPort의 example 그대로다.
		totalZone: []byte("TotalZone"),
		bridgeAll: []byte("bridgeall"),
		// pkt_dir: 설명의 EI(외부→내부)·IE(내부→외부)를 쓴다. 예시 "Inbound"와 어긋나는 것은 security-content.md §5.2 G2.
		pktDirs: [numDir][]byte{[]byte("EI"), []byte("IE")},
	}
	for q := range inspProtoNames {
		n.inspProtos[q] = []byte(inspProtoNames[q])
	}
	return n
}

// ---- 모듈 ----

type cmode uint8

const (
	modeDefault cmode = iota // 이벤트 생성기 규칙(fieldPlan)
	modeInt
	modeFloat
	modeText
)

// cval은 이번 줄에서 칸 하나에 쓸 값이다.
type cval struct {
	mode cmode
	dec  int8
	i    int64
	f    float64
	txt  []byte
}

// counterModule은 모듈 하나의 줄 계획 + 이번 줄의 값이다.
type counterModule struct {
	key   string
	kind  counterKind
	plan  *modulePlan
	grp   *counterGroup
	names *counterNames
	cfg   *CounterConfig

	vals    []cval // plan.fields와 같은 길이
	slots   []int  // 프로파일 칸 → plan.fields 색인
	devIDs  []int  // 장비 ID 칸(plan.fields 색인)
	scratch [2][]byte

	// 장비마다 이어지는 상태값(uptime 등)의 시작점
	uptimeBase []int64
}

// planFieldNames는 plan.fields와 같은 순서의 칸 이름이다(LEEF 머리 칸은 plan에 없다).
func planFieldNames(m *logschema.Module) []string {
	var names []string
	for _, f := range m.Fields {
		if m.Format.Kind == logschema.FormatLEEF2 && f.Section == "header" {
			continue
		}
		names = append(names, f.Name)
	}
	return names
}

func newCounterModule(b *builder, m *logschema.Module, k counterKind, grp *counterGroup, names *counterNames, cfg *CounterConfig) (*counterModule, error) {
	plan, err := b.buildModulePlan(m)
	if err != nil {
		return nil, err
	}
	cm := &counterModule{key: m.Key, kind: k, plan: plan, grp: grp, names: names, cfg: cfg}
	cm.vals = make([]cval, len(plan.fields))

	fieldNames := planFieldNames(m)
	index := make(map[string]int, len(fieldNames))
	for i, n := range fieldNames {
		if _, dup := index[n]; !dup {
			index[n] = i
		}
	}
	var missing []string
	for _, n := range slotNames(k) {
		i, ok := index[n]
		if !ok {
			missing = append(missing, n)
			continue
		}
		cm.slots = append(cm.slots, i)
	}
	if len(missing) > 0 {
		return nil, fmt.Errorf("log-schema에 없는 칸: %s", strings.Join(missing, ", "))
	}
	for _, f := range m.Fields {
		if m.Format.Kind == logschema.FormatLEEF2 && f.Section == "header" {
			continue
		}
		if classify(newField(f)) == roleDeviceID {
			cm.devIDs = append(cm.devIDs, index[f.Name])
		}
	}
	cm.uptimeBase = make([]int64, cfg.Devices)
	for d := range cm.uptimeBase {
		// 장비마다 다른 가동 시간에서 시작한다(3~40일).
		cm.uptimeBase[d] = int64(3+d*7%37) * 86400
	}
	return cm, nil
}

// maxRows는 구간 하나에서 장비 전체가 낼 수 있는 최대 줄 수다.
func (m *counterModule) maxRows() int {
	per := 0
	z := m.cfg.Zones
	switch m.kind {
	case kindBridgePort, kindPhysicalPort:
		per = z + 1
	case kindIfaceRxTx:
		per = z
	case kindIfaceInspect:
		per = z * numInsp
	case kindZoneInspect:
		per = z * numDir * numInsp
	default:
		per = 1
	}
	return per * m.cfg.Devices
}

// rows는 이번 구간에 장비 dev가 낼 줄 수다.
func (m *counterModule) rows(dev int) int {
	z := m.cfg.Zones
	switch m.kind {
	case kindAttackStart:
		return boolInt(m.grp.attacks && m.grp.attack[dev].started)
	case kindAttackEnd:
		return boolInt(m.grp.attacks && m.grp.attack[dev].ended)
	case kindBridgePort, kindPhysicalPort:
		return z + 1 // 존별 행 + 합계 행(summary_type=1)
	case kindIfaceRxTx:
		return z
	case kindIfaceInspect:
		return z * numInsp
	case kindZoneInspect:
		return z * numDir * numInsp
	}
	return 1
}

func boolInt(b bool) int {
	if b {
		return 1
	}
	return 0
}

func (m *counterModule) setInt(slot int, v int64) {
	c := &m.vals[m.slots[slot]]
	c.mode, c.i = modeInt, v
}

func (m *counterModule) setFloat(slot int, v float64, dec int8) {
	c := &m.vals[m.slots[slot]]
	c.mode, c.f, c.dec = modeFloat, v, dec
}

func (m *counterModule) setText(slot int, v []byte) {
	c := &m.vals[m.slots[slot]]
	c.mode, c.txt = modeText, v
}

// fill은 줄 r의 값을 정한다.
func (m *counterModule) fill(g *CounterGenerator, dev, r int) {
	for _, i := range m.devIDs {
		m.vals[i] = cval{mode: modeText, txt: g.pools.devIDs[m.grp.devOffset+dev]}
	}
	switch m.kind {
	case kindAttackStart, kindAttackEnd:
		m.fillAttack(dev)
	case kindBridgePort:
		m.fillBridge(g, dev, r)
	case kindPhysicalPort:
		m.fillPhysical(g, dev, r)
	case kindDeviceStatus:
		m.fillDeviceStatus(g, dev)
	case kindDeviceMaxAvg:
		m.fillMaxAvg(g, dev)
	case kindIfaceRxTx:
		m.fillIfaceRxTx(g, dev, r)
	case kindAllowDeny:
		m.fillAllowDeny(g, dev)
	case kindSystemUsage:
		m.fillSystemUsage(g, dev)
	case kindIfaceInspect:
		m.fillIfaceInspect(g, dev, r)
	case kindZoneInspect:
		m.fillZoneInspect(g, dev, r)
	case kindSystemResource:
		m.fillSystemResource(g, dev)
	}
}

func (m *counterModule) fillAttack(dev int) {
	a := &m.grp.attack[dev]
	if m.kind == kindAttackEnd {
		m.setInt(atDuration, a.durationMS) // 예시 1800000 = 30분(ms)
	} else {
		m.setText(atDuration, nil) // 시작 로그의 duration은 예시가 비어 있다
	}
	m.setText(atZoneName, m.names.ddosZones[a.zone])
	m.setText(atAttackID, a.id[:])
	m.setInt(atZoneType, 1)    // IPv4 개별 존
	m.setInt(atSummaryType, 0) // 개별 존
}

// zoneRow는 존별 행이면 그 존의 트래픽, 합계 행(r == Zones)이면 장비 합이다.
func (m *counterModule) zoneRow(dev, r int) (*zoneTraffic, bool) {
	if r >= m.cfg.Zones {
		return &m.grp.total[dev], true
	}
	return &m.grp.traffic[dev][r], false
}

func (m *counterModule) fillBridge(g *CounterGenerator, dev, r int) {
	zt, summary := m.zoneRow(dev, r)
	for d := 0; d < numDir; d++ {
		var total flow
		for p := 0; p < numProto; p++ {
			f := zt.dir[d][p]
			total.add(f)
			m.setBridgeFlow(d, p, f)
		}
		m.setBridgeFlow(d, numProto, total)
	}
	m.setInt(bsDeltaTime, g.deltaTime())
	if summary {
		m.setText(bsZoneName, m.names.totalZone)
		m.setText(bsNifName, m.names.bridgeAll)
		m.setInt(bsNifTotal, 1)
		m.setInt(bsZoneType, 0)
		m.setInt(bsSummaryType, 1)
		return
	}
	m.setText(bsZoneName, m.names.ddosZones[r])
	m.setText(bsNifName, m.names.bridgeNifs[r])
	m.setInt(bsNifTotal, 0)
	m.setInt(bsZoneType, 1)
	m.setInt(bsSummaryType, 0)
}

func (m *counterModule) setBridgeFlow(d, p int, f flow) {
	m.setInt(bridgeSlot(d, 0, p, 0), f.rxBytes)
	m.setInt(bridgeSlot(d, 0, p, 1), f.rxPkts)
	m.setInt(bridgeSlot(d, 1, p, 0), f.txBytes())
	m.setInt(bridgeSlot(d, 1, p, 1), f.txPkts())
	m.setInt(bridgeSlot(d, 2, p, 0), f.dropBytes)
	m.setInt(bridgeSlot(d, 2, p, 1), f.dropPkts)
}

// fillPhysical: 포트 하나가 존 하나의 양방향을 나른다고 본다. rx = 받은 전체, tx = 내보낸(통과) 전체,
// rx_drop = 막은 패킷. 오류·점보는 작은 값이고 rx_total ≥ drop + error가 되게 한다.
func (m *counterModule) fillPhysical(g *CounterGenerator, dev, r int) {
	zt, summary := m.zoneRow(dev, r)
	var all flow
	all.add(zt.sum(dirIn))
	all.add(zt.sum(dirOut))
	rxErr := g.rng.Int64N(all.rxPkts/100000 + 2)
	if rxErr > all.rxPkts-all.dropPkts {
		rxErr = 0
	}
	txPkts := all.txPkts()
	txErr := g.rng.Int64N(txPkts/200000 + 2)
	txDrop := g.rng.Int64N(txPkts/100000 + 2)
	if txErr+txDrop > txPkts {
		txErr, txDrop = 0, 0
	}
	m.setInt(ppDeltaTime, g.deltaTime())
	m.setInt(ppRxBytes, all.rxBytes)
	m.setInt(ppRxPkts, all.rxPkts)
	m.setInt(ppRxDrop, all.dropPkts)
	m.setInt(ppRxError, rxErr)
	m.setInt(ppRxJumbo, all.rxPkts/500)
	m.setInt(ppTxBytes, all.txBytes())
	m.setInt(ppTxPkts, txPkts)
	m.setInt(ppTxDrop, txDrop)
	m.setInt(ppTxError, txErr)
	m.setInt(ppTxJumbo, txPkts/500)
	m.setInt(ppNifStatus, 1) // link on
	m.setInt(ppSpeed, 10000) // Mbps
	m.setInt(ppUse, 1)
	m.setInt(ppBypass, 0)
	if summary {
		m.setText(ppZoneName, m.names.totalZone)
		m.setText(ppNifName, m.names.bridgeAll)
		m.setInt(ppNifTotal, 1)
		m.setInt(ppZoneType, 0)
		m.setInt(ppSummaryType, 1)
		return
	}
	m.setText(ppZoneName, m.names.ddosZones[r])
	m.setText(ppNifName, m.names.ports[r])
	m.setInt(ppNifTotal, 0)
	m.setInt(ppZoneType, 1)
	m.setInt(ppSummaryType, 0)
}

// uptime은 장비 가동 시간(초)이다. 구간마다 늘어난다.
func (m *counterModule) uptime(g *CounterGenerator, dev int) int64 {
	return m.uptimeBase[dev] + g.tick*int64(g.secs)
}

func (m *counterModule) fillDeviceStatus(g *CounterGenerator, dev int) {
	load := m.grp.load[dev]
	in, out := m.grp.total[dev].sum(dirIn), m.grp.total[dev].sum(dirOut)
	cpu := g.usage(8, 60, load)
	m.setFloat(dsCPU, cpu, 1)
	m.setFloat(dsMemory, g.usage(42, 10, load), 1)
	m.setInt(dsHDD, int64(12+dev%5))
	m.setInt(dsSession, g.perSecond(in.rxPkts)/4+g.rng.Int64N(500))
	m.setInt(dsInData, g.bitsPerSecond(in.rxBytes))
	m.setInt(dsOutData, g.bitsPerSecond(out.rxBytes))
	m.setInt(dsInPkt, g.perSecond(in.rxPkts))
	m.setInt(dsOutPkt, g.perSecond(out.rxPkts))
	m.setInt(dsUptime, m.uptime(g, dev))
	m.setFloat(dsDP0, g.usage(cpu, 5, load), 1)
	m.setFloat(dsDP1, g.usage(cpu-3, 5, load), 1)
	m.setFloat(dsCP, g.usage(10, 8, load), 1)
	m.setInt(dsTemp, int64(45+15*load)+g.rng.Int64N(3))
	m.setInt(dsPsuUpper, 0) // 정상. 예시(psu_lower 1 = 이상)를 그대로 두면 장비가 늘 고장으로 보인다
	m.setInt(dsPsuLower, 0)
	m.setInt(dsPower, 0)
	// 팬 수는 장비 사양이다. 이름에 count가 들어 이벤트 규칙으로는 난수가 되므로 예시값(3)으로 고정한다.
	m.setInt(dsFanCount, 3)
}

func (m *counterModule) fillMaxAvg(g *CounterGenerator, dev int) {
	load := m.grp.load[dev]
	cpuAvg := g.usage(10, 55, load)
	memAvg := g.usage(45, 8, load)
	hddAvg := float64(20 + dev%7)
	m.setFloat(0, cpuAvg+3+10*g.rng.Float64(), 1)
	m.setFloat(1, cpuAvg, 1)
	m.setFloat(2, memAvg+1+3*g.rng.Float64(), 1)
	m.setFloat(3, memAvg, 1)
	m.setFloat(4, hddAvg+0.5, 1)
	m.setFloat(5, hddAvg, 1)
	// 최고 ≥ 평균, 100 이하
	for s := 0; s < 6; s += 2 {
		c := &m.vals[m.slots[s]]
		if c.f > 100 {
			c.f = 100
		}
	}
}

func (m *counterModule) fillIfaceRxTx(g *CounterGenerator, dev, r int) {
	zt := &m.grp.traffic[dev][r]
	var rxTot, txTot flow
	for q := 0; q <= numInsp; q++ {
		var rx, tx flow
		if q < numInsp {
			rx = inspFlow(&zt.dir[dirIn], q)
			tx = inspFlow(&zt.dir[dirOut], q)
			rxTot.add(rx)
			txTot.add(tx)
		} else {
			rx, tx = rxTot, txTot
		}
		// 수신은 들어온 전체, 송신은 나간(통과한) 양이다.
		m.setIfaceFlow(g, q, 0, rx.rxBytes, rx.rxPkts)
		m.setIfaceFlow(g, q, 1, tx.txBytes(), tx.txPkts())
	}
	m.setText(ifInterface, m.names.ifaces[r])
	m.setText(ifZone, m.names.fwZones[r])
	m.setInt(ifType, 0) // 물리
	m.setInt(ifVlan, 0)
	m.setInt(ifRxErrors, g.rng.Int64N(3))
	m.setInt(ifRxDropped, rxTot.dropPkts)
	m.setInt(ifTxErrors, 0)
	m.setInt(ifTxDropped, txTot.dropPkts)
	m.setInt(ifCollisions, 0)
}

func (m *counterModule) setIfaceFlow(g *CounterGenerator, q, d int, bytes, pkts int64) {
	m.setInt(ifaceSlot(q, d, 0), bytes)
	m.setInt(ifaceSlot(q, d, 1), pkts)
	m.setInt(ifaceSlot(q, d, 2), g.bitsPerSecond(bytes))
	m.setInt(ifaceSlot(q, d, 3), g.perSecond(pkts))
}

// fillAllowDeny: 허용 + 차단 = 모든 인터페이스의 수신 합(stat_interface total_rx_*의 합).
func (m *counterModule) fillAllowDeny(g *CounterGenerator, dev int) {
	in := m.grp.total[dev].sum(dirIn)
	m.setInt(0, in.txBytes())
	m.setInt(1, in.txPkts())
	m.setInt(2, in.dropBytes)
	m.setInt(3, in.dropPkts)
	m.setInt(4, g.perSecond(in.rxPkts)/3+g.rng.Int64N(200))
}

// 방화벽 코어 수. log-schema.json stat_system cpu_count 예시 4.
const fwCores = 4

func (m *counterModule) fillSystemUsage(g *CounterGenerator, dev int) {
	load := m.grp.load[dev]
	per := m.scratch[0][:0]
	temps := m.scratch[1][:0]
	sum := 0.0
	for i := 0; i < fwCores; i++ {
		v := g.usage(10+3*float64(i), 55, load)
		sum += v
		if i > 0 {
			per = append(per, ';')
			temps = append(temps, ';')
		}
		per = appendFixed(per, v, 2)
		temps = appendFixed(temps, 40+12*load+2*g.rng.Float64(), 1)
	}
	m.scratch[0], m.scratch[1] = per, temps
	m.setFloat(suCPU, sum/fwCores, 2) // 코어 평균 = 전체 사용률
	m.setFloat(suMemory, g.usage(40, 12, load), 2)
	m.setFloat(suDisk, float64(30+dev%9)+0.37, 2)
	m.setInt(suSession, int64(g.usage(8, 40, load)))
	m.setInt(suCPUCount, fwCores)
	m.setText(suTempPer, temps)
	m.setText(suCPUPer, per)
	m.setInt(suFanCount, 0) // 예시값. fan_rpm_per 예시 "off"(팬 없음)와 맞춘다
}

// setInsp는 검사 결과 칸을 채운다. rx = 허용 + 차단, 탐지 ≥ 차단, tx = 허용.
func (m *counterModule) setInsp(g *CounterGenerator, base int, f flow, withTx bool) {
	size := int64(0)
	if f.rxPkts > 0 {
		size = f.rxBytes / f.rxPkts
	}
	// 탐지만 하고 통과시킨 패킷(차단하지 않은 탐지). 허용 양의 0~0.5%.
	allowPkts := f.txPkts()
	extra := round64(float64(allowPkts) * 0.005 * g.rng.Float64())
	vals := [5][2]int64{
		irRx:     {f.rxPkts, f.rxBytes},
		irDetect: {f.dropPkts + extra, f.dropBytes + extra*size},
		irBlock:  {f.dropPkts, f.dropBytes},
		irAllow:  {allowPkts, f.txBytes()},
		irTx:     {allowPkts, f.txBytes()},
	}
	n := irTx
	if withTx {
		n = irTx + 1
	}
	for r := 0; r < n; r++ {
		pk, by := vals[r][0], vals[r][1]
		m.setInt(inspSlot(base, r, 0), pk)
		m.setInt(inspSlot(base, r, 1), g.perSecond(pk))
		m.setInt(inspSlot(base, r, 2), by)
		m.setInt(inspSlot(base, r, 3), g.bitsPerSecond(by))
	}
}

func (m *counterModule) fillIfaceInspect(g *CounterGenerator, dev, r int) {
	z, q := r/numInsp, r%numInsp
	m.setText(iiInterface, m.names.ifaces[z])
	m.setText(iiProto, m.names.inspProtos[q])
	m.setInsp(g, iiFlowBase, inspFlow(&m.grp.traffic[dev][z].dir[dirIn], q), true)
	// proto=N/A 행에만 나오는 칸(로그 정의 설명). 프로토콜 행에는 0을 적는다.
	for s := iiRxDrop; s <= iiWQDropBytes; s++ {
		m.setInt(s, 0)
	}
}

func (m *counterModule) fillZoneInspect(g *CounterGenerator, dev, r int) {
	z, rest := r/(numDir*numInsp), r%(numDir*numInsp)
	d, q := rest/numInsp, rest%numInsp
	m.setText(izDir, m.names.pktDirs[d])
	m.setText(izZone, m.names.ipsZones[z])
	m.setText(izZoneGroup, m.names.ipsZoneGroup)
	m.setText(izProto, m.names.inspProtos[q])
	m.setInsp(g, izFlowBase, inspFlow(&m.grp.traffic[dev][z].dir[d], q), false)
}

// IPS 메모리·디스크 용량(바이트). 시험 데이터용 어림값.
const (
	ipsMemBytes  = 64 << 30
	ipsDiskBytes = 960 << 30
)

func (m *counterModule) fillSystemResource(g *CounterGenerator, dev int) {
	load := m.grp.load[dev]
	sum := 0.0
	for i := 0; i < ipsCores; i++ {
		v := g.usage(6, 60, load)
		sum += v
		m.setFloat(srCoreBase+i, v, 2)
	}
	cpu := sum / ipsCores
	mem := g.usage(48, 10, load)
	disk := float64(25+dev%11) + 0.4
	m.setFloat(srCPU, cpu, 2)
	m.setFloat(srDP, g.usage(cpu, 5, load), 2)
	m.setInt(srMemRes, ipsMemBytes)
	m.setFloat(srMemUsage, mem, 2)
	m.setInt(srMemUsed, int64(float64(ipsMemBytes)*mem/100))
	m.setInt(srDiskRes, ipsDiskBytes)
	m.setFloat(srDiskUsage, disk, 2)
	m.setInt(srThreads, 180+g.rng.Int64N(40))
	m.setInt(srDPCount, ipsCores)
}

// ---- 줄 만들기 ----

func (m *counterModule) appendValue(dst []byte, i int, c *evctx) []byte {
	v := &m.vals[i]
	switch v.mode {
	case modeInt:
		return strconv.AppendInt(dst, v.i, 10)
	case modeFloat:
		return appendFixed(dst, v.f, int(v.dec))
	case modeText:
		return append(dst, v.txt...)
	}
	return m.plan.fields[i].append(dst, c)
}

// appendRow는 줄 하나를 만든다. 머리·구분자 규칙은 이벤트 생성기(gen.go)와 같다.
func (m *counterModule) appendRow(dst []byte, c *evctx) []byte {
	p := m.plan
	if p.syslog {
		dst = appendSyslogHeader(dst, p, c)
	}
	if p.kind == logschema.FormatLEEF2 {
		dst = append(dst, p.leefHead...)
		first := true
		for i := range p.fields {
			f := &p.fields[i]
			if f.alwaysEmpty && m.vals[i].mode == modeDefault {
				continue
			}
			if !first {
				dst = append(dst, p.delim)
			}
			first = false
			dst = append(dst, f.key...)
			dst = append(dst, '=')
			dst = m.appendValue(dst, i, c)
		}
		return dst
	}
	for i := range p.fields {
		if i > 0 {
			dst = append(dst, p.delim)
		}
		dst = m.appendValue(dst, i, c)
	}
	return dst
}

// IsCounterAttackModule은 key가 공격 일정의 시작·끝 줄 모듈(Attack_Start·Attack_End)인가다(화면 카탈로그, B6).
func IsCounterAttackModule(key string) bool {
	k, ok := counterProfiles[key]
	return ok && (k == kindAttackStart || k == kindAttackEnd)
}
