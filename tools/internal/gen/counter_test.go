// 카운터 생성기(B5) 테스트: 줄이 로그 정의대로 읽히는지, 칸끼리 맞는지, 공격 구간에 맞춰 솟는지,
// 할당 없이 도는지.
//
// 완료 기준: docs/plan/tasks/B5.md.
package gen

import (
	"bytes"
	"sort"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/life-coding/clips/tools/internal/logschema"
)

// counterLine은 줄 하나를 칸 이름 → 값으로 읽은 것이다.
type counterLine struct {
	module string
	values map[string]string
	order  []string
	cols   []string // CSV면 칸 순서 그대로(같은 이름이 머리·본문에 함께 있을 수 있다)
}

func (l counterLine) int(t *testing.T, name string) int64 {
	t.Helper()
	v, ok := l.values[name]
	if !ok {
		t.Fatalf("%s: 칸 %s가 없다", l.module, name)
	}
	n, err := strconv.ParseInt(v, 10, 64)
	if err != nil {
		t.Fatalf("%s: 칸 %s=%q가 정수가 아니다", l.module, name, v)
	}
	return n
}

func (l counterLine) float(t *testing.T, name string) float64 {
	t.Helper()
	n, err := strconv.ParseFloat(l.values[name], 64)
	if err != nil {
		t.Fatalf("%s: 칸 %s=%q가 수가 아니다", l.module, name, l.values[name])
	}
	return n
}

// stripSyslog는 RFC 5424 머리("<PRI>1 TS HOST APP - MSGID - ")를 떼고 MSGID를 돌려준다.
func stripSyslog(t *testing.T, line string) (string, string) {
	t.Helper()
	if !strings.HasPrefix(line, "<") {
		return line, ""
	}
	parts := strings.SplitN(line, " ", 8)
	if len(parts) != 8 {
		t.Fatalf("syslog 머리가 짧다: %q", line)
	}
	return parts[7], parts[5]
}

// parseCounterLine은 줄을 모듈 정의로 읽는다. 모듈은 줄의 모듈 코드(CSV 6번째 칸, syslog MSGID,
// LEEF event id)로 찾는다.
func parseCounterLine(t *testing.T, reg *logschema.Registry, line string) counterLine {
	t.Helper()
	body, msgID := stripSyslog(t, line)
	if strings.HasPrefix(body, "LEEF:") {
		head := strings.SplitN(body, "|", 7)
		if len(head) != 7 {
			t.Fatalf("LEEF 머리가 짧다: %q", body)
		}
		m := findModuleByLogID(t, reg, head[4])
		if head[5] != "x09" {
			t.Fatalf("%s: LEEF 구분자 표기 %q", m.Key, head[5])
		}
		out := counterLine{module: m.Key, values: map[string]string{}}
		for _, kv := range strings.Split(head[6], "\t") {
			k, v, ok := strings.Cut(kv, "=")
			if !ok {
				t.Fatalf("%s: key=value가 아니다: %q", m.Key, kv)
			}
			if _, dup := out.values[k]; dup {
				t.Fatalf("%s: 칸 %s가 두 번 나온다", m.Key, k)
			}
			out.values[k] = v
			out.order = append(out.order, k)
		}
		return out
	}
	cols := strings.Split(body, "`")
	id := msgID
	if id == "" {
		if len(cols) < 6 {
			t.Fatalf("칸이 모자란다: %q", body)
		}
		id = cols[5]
	}
	m := findModuleByLogID(t, reg, id)
	if len(cols) != len(m.Fields) {
		t.Fatalf("%s: 칸 수 %d, 로그 정의 %d\n%s", m.Key, len(cols), len(m.Fields), body)
	}
	out := counterLine{module: m.Key, values: map[string]string{}, cols: cols}
	for i, f := range m.Fields {
		out.values[f.Name] = cols[i]
		out.order = append(out.order, f.Name)
	}
	return out
}

func findModuleByLogID(t *testing.T, reg *logschema.Registry, id string) *logschema.Module {
	t.Helper()
	for _, m := range reg.Modules() {
		if m.LogID == id {
			if _, ok := counterProfiles[m.Key]; ok {
				return m
			}
		}
	}
	t.Fatalf("모듈 코드 %q인 카운터 모듈이 없다", id)
	return nil
}

func counterModulesFrom(t *testing.T, reg *logschema.Registry, keys ...string) []*logschema.Module {
	t.Helper()
	if len(keys) == 0 {
		keys = CounterModules
	}
	out := make([]*logschema.Module, 0, len(keys))
	for _, k := range keys {
		m, err := reg.Module(k)
		if err != nil {
			t.Fatal(err)
		}
		out = append(out, m)
	}
	return out
}

// testCounterConfig는 공격이 자주 나는 작은 구성이다.
func testCounterConfig() CounterConfig {
	cfg := DefaultCounterConfig()
	cfg.Devices = 2
	cfg.Zones = 3
	cfg.AttackEvery = 2 * time.Minute
	cfg.AttackMin = time.Minute
	cfg.AttackMax = 2 * time.Minute
	return cfg
}

// runTicks는 n구간을 만들어 구간별 줄 목록을 돌려준다.
func runTicks(t *testing.T, g *CounterGenerator, n int) [][]string {
	t.Helper()
	var buf []byte
	var offs []int
	out := make([][]string, 0, n)
	at := fixedTime.Truncate(g.Interval())
	for k := 0; k < n; k++ {
		buf, offs = g.AppendTick(buf[:0], offs[:0], at.Add(time.Duration(k)*g.Interval()))
		lines := make([]string, len(offs))
		for i, off := range offs {
			end := len(buf)
			if i+1 < len(offs) {
				end = offs[i+1]
			}
			lines[i] = string(buf[off:end])
		}
		out = append(out, lines)
	}
	return out
}

func TestCounterProfilesComplete(t *testing.T) {
	if len(counterProfiles) != len(CounterModules) {
		t.Fatalf("프로파일 %d개, CounterModules %d개", len(counterProfiles), len(CounterModules))
	}
	for _, k := range CounterModules {
		if _, ok := counterProfiles[k]; !ok {
			t.Errorf("CounterModules의 %s에 프로파일이 없다", k)
		}
	}
}

// TestCounterNoRandomLeftover는 프로파일이 덮지 않은 칸 중 이벤트 규칙으로 난수가 되는 칸(이름에 bytes·pkts·count
// 등이 든 칸)이 없는지 본다. 남아 있으면 카운터 줄 안에서 그 칸만 서로 맞지 않는 값이 된다.
func TestCounterNoRandomLeftover(t *testing.T) {
	reg := loadRegistry(t)
	for _, m := range counterModulesFrom(t, reg) {
		covered := map[string]bool{}
		for _, n := range slotNames(counterProfiles[m.Key]) {
			covered[n] = true
		}
		for _, f := range m.Fields {
			switch classify(newField(f)) {
			case roleCounterInt, roleCounterFloat:
				if !covered[f.Name] {
					t.Errorf("%s: 칸 %s가 프로파일 밖에서 난수로 채워진다", m.Key, f.Name)
				}
			}
		}
	}
}

// TestCounterLinesParse는 모듈마다 만든 줄이 로그 정의대로 읽히는지 본다: CSV는 칸 수·순서,
// LEEF는 칸 이름이 정의에 있고 순서가 정의 순서인지, 숫자 칸은 숫자인지.
func TestCounterLinesParse(t *testing.T) {
	reg := loadRegistry(t)
	for _, m := range counterModulesFrom(t, reg) {
		t.Run(m.Key, func(t *testing.T) {
			g, err := NewCounter([]*logschema.Module{m}, testCounterConfig(), DefaultOptions())
			if err != nil {
				t.Fatal(err)
			}
			ticks := runTicks(t, g, 60)
			seen := 0
			for _, lines := range ticks {
				for _, line := range lines {
					seen++
					checkAgainstSchema(t, m, parseCounterLine(t, reg, line))
				}
			}
			if seen == 0 {
				t.Fatal("한 줄도 나오지 않았다")
			}
		})
	}
}

func checkAgainstSchema(t *testing.T, m *logschema.Module, l counterLine) {
	t.Helper()
	if l.module != m.Key {
		t.Fatalf("모듈 %s를 만들었는데 %s로 읽혔다", m.Key, l.module)
	}
	if l.cols != nil { // CSV: 칸 수는 읽을 때 확인했다
		for i, f := range m.Fields {
			checkNumeric(t, m.Key, f, l.cols[i])
		}
		return
	}
	pos := map[string]int{}
	byName := map[string]logschema.Field{}
	for i, f := range m.Fields {
		if m.Format.Kind == logschema.FormatLEEF2 && f.Section == "header" {
			continue
		}
		if _, dup := pos[f.Name]; !dup {
			pos[f.Name] = i
			byName[f.Name] = f
		}
	}
	last := -1
	for _, name := range l.order {
		p, ok := pos[name]
		if !ok {
			t.Fatalf("%s: 로그 정의에 없는 칸 %s", m.Key, name)
		}
		if p < last {
			t.Fatalf("%s: 칸 %s의 순서가 로그 정의와 다르다", m.Key, name)
		}
		last = p
		checkNumeric(t, m.Key, byName[name], l.values[name])
	}
}

// checkNumeric은 숫자 타입 칸이 수로 읽히는지 본다. 예시가 정수면 정수여야 한다.
func checkNumeric(t *testing.T, module string, f logschema.Field, v string) {
	t.Helper()
	if v == "" || (f.Type != logschema.TypeInt && f.Type != logschema.TypeFloat) {
		return
	}
	if _, err := strconv.ParseFloat(v, 64); err != nil {
		t.Fatalf("%s: 숫자 칸 %s=%q가 수가 아니다", module, f.Name, v)
	}
	if f.Type == logschema.TypeInt && f.Example != "" && !strings.Contains(f.Example, ".") {
		if _, err := strconv.ParseInt(v, 10, 64); err != nil {
			t.Fatalf("%s: 정수 칸 %s=%q가 정수가 아니다", module, f.Name, v)
		}
	}
	if strings.HasPrefix(v, "-") {
		t.Fatalf("%s: 칸 %s가 음수다: %s", module, f.Name, v)
	}
}

// TestCounterConsistency는 칸끼리의 관계를 본다(B5 완료 기준).
func TestCounterConsistency(t *testing.T) {
	reg := loadRegistry(t)
	g, err := NewCounter(counterModulesFrom(t, reg), testCounterConfig(), DefaultOptions())
	if err != nil {
		t.Fatal(err)
	}
	for k, lines := range runTicks(t, g, 40) {
		byModule := map[string][]counterLine{}
		for _, line := range lines {
			l := parseCounterLine(t, reg, line)
			byModule[l.module] = append(byModule[l.module], l)
		}
		checkBridge(t, byModule["bridgePort"])
		checkPhysical(t, byModule["physicalPort"])
		checkIface(t, byModule["stat_interface"], byModule["stat_allow_deny_traffic"])
		checkInspect(t, byModule["Aips_Interface"], true)
		checkInspect(t, byModule["Aips_Securityzone"], false)
		checkMaxAvg(t, byModule["NMS_Performance_Data"])
		checkSystem(t, byModule["stat_system"])
		if t.Failed() {
			t.Fatalf("구간 %d에서 실패", k)
		}
	}
}

func checkBridge(t *testing.T, rows []counterLine) {
	t.Helper()
	if len(rows) == 0 {
		t.Fatal("bridgePort 줄이 없다")
	}
	type key struct{ host string }
	sums := map[key]map[string]int64{}
	totals := map[key]counterLine{}
	for _, r := range rows {
		for _, d := range bridgeDirs {
			for _, unit := range bridgeUnits {
				name := func(res, proto string) string {
					n := d + "_" + res + "_" + proto + "_" + unit
					if a, ok := bridgeAliases[n]; ok {
						return a
					}
					return n
				}
				for _, res := range bridgeResults {
					var s int64
					for _, p := range bridgeProtos[:numProto] {
						s += r.int(t, name(res, p))
					}
					if got := r.int(t, name(res, "total")); got != s {
						t.Errorf("bridgePort %s %s: total %d ≠ 합 %d", r.values["zone_name"], name(res, "total"), got, s)
					}
				}
				for _, p := range bridgeProtos {
					rx, tx, drop := r.int(t, name("rx", p)), r.int(t, name("tx", p)), r.int(t, name("drop", p))
					if rx < tx+drop {
						t.Errorf("bridgePort %s %s: rx %d < tx %d + drop %d", r.values["zone_name"], p, rx, tx, drop)
					}
				}
			}
		}
		k := key{r.values["hostname"]}
		if r.values["summary_type"] == "1" {
			if r.values["zone_name"] != "TotalZone" || r.values["zone_type"] != "0" {
				t.Errorf("합계 행 표기: %v", r.values["zone_name"])
			}
			totals[k] = r
			continue
		}
		if sums[k] == nil {
			sums[k] = map[string]int64{}
		}
		for name := range r.values {
			if strings.HasPrefix(name, "in_") || strings.HasPrefix(name, "out_") {
				sums[k][name] += r.int(t, name)
			}
		}
	}
	if len(totals) != len(sums) || len(totals) == 0 {
		t.Fatalf("장비마다 합계 행이 하나씩 있어야 한다: 합계 %d, 장비 %d", len(totals), len(sums))
	}
	for k, tot := range totals {
		for name, s := range sums[k] {
			if got := tot.int(t, name); got != s {
				t.Errorf("bridgePort 합계 행 %s %s: %d ≠ 존 합 %d", k.host, name, got, s)
			}
		}
	}
}

func checkPhysical(t *testing.T, rows []counterLine) {
	t.Helper()
	for _, r := range rows {
		if r.int(t, "rx_total_pkts") < r.int(t, "rx_drop_pkts")+r.int(t, "rx_error_pkts") {
			t.Errorf("physicalPort %s: rx_total < drop + error", r.values["nif_name"])
		}
		if r.int(t, "tx_total_pkts") < r.int(t, "tx_drop_pkts")+r.int(t, "tx_error_pkts") {
			t.Errorf("physicalPort %s: tx_total < drop + error", r.values["nif_name"])
		}
		if r.int(t, "rx_total_bytes") < r.int(t, "tx_total_bytes") {
			t.Errorf("physicalPort %s: 내보낸 양이 받은 양보다 많다", r.values["nif_name"])
		}
	}
}

func checkIface(t *testing.T, ifaces, allowDeny []counterLine) {
	t.Helper()
	rxByHost := map[string]int64{}
	for _, r := range ifaces {
		for _, d := range ifaceDirs {
			for _, u := range []string{"bytes", "pkts"} {
				var s int64
				for _, p := range ifaceProtos[:numInsp] {
					s += r.int(t, p+"_"+d+"_"+u)
				}
				if got := r.int(t, "total_"+d+"_"+u); got != s {
					t.Errorf("stat_interface %s total_%s_%s %d ≠ 합 %d", r.values["interface"], d, u, got, s)
				}
			}
		}
		if r.int(t, "rx_dropped") > r.int(t, "total_rx_pkts") {
			t.Errorf("stat_interface %s: rx_dropped > total_rx_pkts", r.values["interface"])
		}
		rxByHost[r.values["host_name"]] += r.int(t, "total_rx_bytes")
	}
	if len(allowDeny) == 0 {
		t.Fatal("stat_allow_deny_traffic 줄이 없다")
	}
	for _, r := range allowDeny {
		host := r.values["host_name"]
		if got := r.int(t, "allow_bytes") + r.int(t, "deny_bytes"); got != rxByHost[host] {
			t.Errorf("%s: 허용+차단 %d ≠ 인터페이스 수신 합 %d", host, got, rxByHost[host])
		}
	}
}

func checkInspect(t *testing.T, rows []counterLine, withTx bool) {
	t.Helper()
	if len(rows) == 0 {
		t.Fatal("IPS 검사 줄이 없다")
	}
	for _, r := range rows {
		for _, u := range []string{"pkts", "bytes"} {
			rx, allow, block, detect := r.int(t, "rx_"+u), r.int(t, "allow_"+u), r.int(t, "block_"+u), r.int(t, "detect_"+u)
			if rx != allow+block {
				t.Errorf("%s: rx_%s %d ≠ allow %d + block %d", r.module, u, rx, allow, block)
			}
			if detect < block || detect > rx {
				t.Errorf("%s: detect_%s %d가 block %d ~ rx %d 밖이다", r.module, u, detect, block, rx)
			}
			if withTx && r.int(t, "tx_"+u) != allow {
				t.Errorf("%s: tx_%s ≠ allow", r.module, u)
			}
		}
		if p := r.values["proto"]; p != "TCP" && p != "UDP" && p != "ICMP" && p != "ETC" {
			t.Errorf("%s: proto %q", r.module, p)
		}
	}
}

func checkMaxAvg(t *testing.T, rows []counterLine) {
	t.Helper()
	for _, r := range rows {
		for _, p := range []string{"cpu", "mem", "hdd"} {
			mx, avg := r.float(t, p+"_max"), r.float(t, p+"_avg")
			if mx < avg || mx > 100 {
				t.Errorf("NMS %s: max %v, avg %v", p, mx, avg)
			}
		}
	}
}

func checkSystem(t *testing.T, rows []counterLine) {
	t.Helper()
	for _, r := range rows {
		per := strings.Split(r.values["cpu_usage_per"], ";")
		if int64(len(per)) != r.int(t, "cpu_count") {
			t.Errorf("stat_system: 코어별 값 %d개, cpu_count %s", len(per), r.values["cpu_count"])
		}
		if v := r.float(t, "cpu_usage"); v <= 0 || v >= 100 {
			t.Errorf("stat_system: cpu_usage %v", v)
		}
	}
}

// TestCounterAttackAlignment는 Attack_Start~Attack_End 구간에만 그 존의 인바운드 drop이 솟는지 본다.
func TestCounterAttackAlignment(t *testing.T) {
	reg := loadRegistry(t)
	cfg := testCounterConfig()
	g, err := NewCounter(counterModulesFrom(t, reg, "Attack_Start", "Attack_End", "bridgePort", "dpxStatus"), cfg, DefaultOptions())
	if err != nil {
		t.Fatal(err)
	}
	type zkey struct{ host, zone string }
	type open struct {
		id    string
		start int
	}
	active := map[zkey]open{}
	var inAttack, normal []int64
	var inBps, normalBps []int64
	ended := 0
	for k, lines := range runTicks(t, g, 300) {
		parsed := make([]counterLine, 0, len(lines))
		for _, line := range lines {
			parsed = append(parsed, parseCounterLine(t, reg, line))
		}
		// 공격 줄은 구간의 맨 앞에 나온다. 이번 구간의 상태를 먼저 맞춘다.
		for _, l := range parsed {
			zk := zkey{l.values["hostname"], l.values["zone_name"]}
			switch l.module {
			case "Attack_Start":
				if _, dup := active[zk]; dup {
					t.Fatalf("구간 %d: %v에 공격이 이미 있다", k, zk)
				}
				active[zk] = open{l.values["attack_id"], k}
			case "Attack_End":
				o, ok := active[zk]
				if !ok || o.id != l.values["attack_id"] {
					t.Fatalf("구간 %d: 시작하지 않은 공격의 끝 %v", k, zk)
				}
				want := int64(k-o.start) * cfg.Interval.Milliseconds()
				if got := l.int(t, "duration"); got != want {
					t.Errorf("Attack_End duration %d ms, 구간으로 잰 길이 %d ms", got, want)
				}
				delete(active, zk)
				ended++
			}
		}
		hostAttacked := map[string]bool{}
		for zk := range active {
			hostAttacked[zk.host] = true
		}
		for _, l := range parsed {
			switch {
			case l.module == "bridgePort" && l.values["summary_type"] == "0":
				_, on := active[zkey{l.values["hostname"], l.values["zone_name"]}]
				v := l.int(t, "in_drop_total_pkts")
				if on {
					inAttack = append(inAttack, v)
				} else {
					normal = append(normal, v)
				}
			case l.module == "dpxStatus":
				v := l.int(t, "in_data")
				if hostAttacked[l.values["hostname"]] {
					inBps = append(inBps, v)
				} else {
					normalBps = append(normalBps, v)
				}
			}
		}
	}
	if ended < 3 || len(inAttack) == 0 || len(normal) == 0 {
		t.Fatalf("공격이 너무 적다: 끝난 공격 %d, 공격 중 행 %d, 평상시 행 %d", ended, len(inAttack), len(normal))
	}
	sort.Slice(normal, func(i, j int) bool { return normal[i] < normal[j] })
	sort.Slice(inAttack, func(i, j int) bool { return inAttack[i] < inAttack[j] })
	// 평상시 drop의 최댓값보다 공격 중 drop의 최솟값이 커야 한다 — 그래야 화면에서 구간이 갈린다.
	if inAttack[0] <= normal[len(normal)-1] {
		t.Errorf("공격 중 drop 최소 %d ≤ 평상시 최대 %d", inAttack[0], normal[len(normal)-1])
	}
	if median(inBps) <= median(normalBps) {
		t.Errorf("dpxStatus in_data: 공격 중 중앙값 %d ≤ 평상시 %d", median(inBps), median(normalBps))
	}
}

func median(v []int64) int64 {
	if len(v) == 0 {
		return 0
	}
	s := append([]int64(nil), v...)
	sort.Slice(s, func(i, j int) bool { return s[i] < s[j] })
	return s[len(s)/2]
}

// TestCounterNoAttacks는 공격 간격 0이면 공격 줄이 없는지 본다.
func TestCounterNoAttacks(t *testing.T) {
	reg := loadRegistry(t)
	cfg := testCounterConfig()
	cfg.AttackEvery = 0
	g, err := NewCounter(counterModulesFrom(t, reg, "Attack_Start", "Attack_End", "bridgePort"), cfg, DefaultOptions())
	if err != nil {
		t.Fatal(err)
	}
	for _, lines := range runTicks(t, g, 100) {
		if want := cfg.Devices * (cfg.Zones + 1); len(lines) != want {
			t.Fatalf("줄 %d개, 기대 %d개(공격 줄 없음)", len(lines), want)
		}
	}
	if g.AttacksStarted() != 0 {
		t.Fatalf("공격 %d개", g.AttacksStarted())
	}
}

func TestCounterDeltaUnit(t *testing.T) {
	reg := loadRegistry(t)
	for unit, want := range map[DeltaUnit]string{DeltaSeconds: "10", DeltaMillis: "10000"} {
		cfg := testCounterConfig()
		cfg.DeltaUnit = unit
		g, err := NewCounter(counterModulesFrom(t, reg, "bridgePort", "physicalPort"), cfg, DefaultOptions())
		if err != nil {
			t.Fatal(err)
		}
		for _, line := range runTicks(t, g, 1)[0] {
			if got := parseCounterLine(t, reg, line).values["delta_time"]; got != want {
				t.Fatalf("단위 %s: delta_time %s, 기대 %s", unit, got, want)
			}
		}
	}
}

func TestCounterReproducible(t *testing.T) {
	reg := loadRegistry(t)
	render := func(seed uint64) string {
		opt := DefaultOptions()
		opt.Seed = seed
		g, err := NewCounter(counterModulesFrom(t, reg), testCounterConfig(), opt)
		if err != nil {
			t.Fatal(err)
		}
		var b strings.Builder
		for _, lines := range runTicks(t, g, 30) {
			b.WriteString(strings.Join(lines, "\n"))
		}
		return b.String()
	}
	first, second := render(7), render(7)
	if first != second {
		t.Error("같은 시드인데 출력이 다르다")
	}
	if first == render(8) {
		t.Error("다른 시드인데 출력이 같다")
	}
}

// TestCounterDeviceIdentity는 장비 유형끼리 장비 ID가 겹치지 않고, 이름이 "<유형>-NN"인지 본다.
func TestCounterDeviceIdentity(t *testing.T) {
	reg := loadRegistry(t)
	g, err := NewCounter(counterModulesFrom(t, reg, "dpxStatus", "stat_system", "Aips_System_Resource"), testCounterConfig(), DefaultOptions())
	if err != nil {
		t.Fatal(err)
	}
	ids := map[string]string{}
	for _, line := range runTicks(t, g, 1)[0] {
		l := parseCounterLine(t, reg, line)
		var id, host string
		switch l.module {
		case "dpxStatus":
			id, host = l.values["id"], l.values["hostname"]
		case "stat_system":
			id, host = l.values["host_id"], l.values["host_name"]
		default:
			id, host = l.values["device_id"], l.values["host_name"]
		}
		if prev, dup := ids[id]; dup && prev != host {
			t.Errorf("장비 ID %s를 %s와 %s가 함께 쓴다", id, prev, host)
		}
		ids[id] = host
	}
	if len(ids) != 6 {
		t.Errorf("장비 ID %d개, 기대 6개(유형 3 × 장비 2): %v", len(ids), ids)
	}
}

func TestCounterConfigRejects(t *testing.T) {
	reg := loadRegistry(t)
	mods := counterModulesFrom(t, reg, "bridgePort")
	bad := []func(*CounterConfig){
		func(c *CounterConfig) { c.Devices = 0 },
		func(c *CounterConfig) { c.Zones = MaxCounterZones + 1 },
		func(c *CounterConfig) { c.Interval = 1500 * time.Millisecond },
		func(c *CounterConfig) { c.DeltaUnit = "us" },
		func(c *CounterConfig) { c.BaseBps = 1 },
		func(c *CounterConfig) { c.AttackMax = c.AttackMin - time.Second },
		func(c *CounterConfig) { c.AttackFactor = 0.5 },
	}
	for i, mutate := range bad {
		cfg := DefaultCounterConfig()
		mutate(&cfg)
		if _, err := NewCounter(mods, cfg, DefaultOptions()); err == nil {
			t.Errorf("나쁜 설정 %d를 받았다", i)
		}
	}
	other, err := reg.Module("traffic_allow")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := NewCounter([]*logschema.Module{other}, DefaultCounterConfig(), DefaultOptions()); err == nil {
		t.Error("카운터 모듈이 아닌 것을 받았다")
	}
}

// TestCounterAppendTickNoAlloc는 생성 경로가 할당하지 않는지 본다 (AGENTS.md §5.6).
func TestCounterAppendTickNoAlloc(t *testing.T) {
	reg := loadRegistry(t)
	g, err := NewCounter(counterModulesFrom(t, reg), testCounterConfig(), DefaultOptions())
	if err != nil {
		t.Fatal(err)
	}
	buf := make([]byte, 0, 1<<20)
	offs := make([]int, 0, g.MaxLinesPerTick())
	at := fixedTime
	// 처음 몇 구간은 코어별 값 버퍼(scratch)가 자란다.
	for i := 0; i < 5; i++ {
		buf, offs = g.AppendTick(buf[:0], offs[:0], at)
	}
	allocs := testing.AllocsPerRun(200, func() {
		at = at.Add(g.Interval())
		buf, offs = g.AppendTick(buf[:0], offs[:0], at)
	})
	if allocs != 0 {
		t.Fatalf("구간 하나에 할당 %v번", allocs)
	}
	if !bytes.Contains(buf, []byte("TotalZone")) {
		t.Fatal("합계 행이 없다")
	}
}

func BenchmarkCounterAppendTick(b *testing.B) {
	path, err := logschema.FindPath(".")
	if err != nil {
		b.Fatal(err)
	}
	reg, err := logschema.Load(path)
	if err != nil {
		b.Fatal(err)
	}
	mods := make([]*logschema.Module, 0, len(CounterModules))
	for _, k := range CounterModules {
		m, merr := reg.Module(k)
		if merr != nil {
			b.Fatal(merr)
		}
		mods = append(mods, m)
	}
	g, err := NewCounter(mods, testCounterConfig(), DefaultOptions())
	if err != nil {
		b.Fatal(err)
	}
	buf := make([]byte, 0, 1<<20)
	offs := make([]int, 0, g.MaxLinesPerTick())
	at := fixedTime
	lines := 0
	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		at = at.Add(g.Interval())
		buf, offs = g.AppendTick(buf[:0], offs[:0], at)
		lines += len(offs)
	}
	b.ReportMetric(float64(lines)/b.Elapsed().Seconds(), "lines/s")
}
