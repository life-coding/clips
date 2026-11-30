// 생성기의 재현성, 할당 없음, 분포를 보는 테스트.
package gen

import (
	"bytes"
	"strings"
	"testing"
	"time"

	"github.com/life-coding/clips/tools/internal/logschema"
)

// TestSeedReproducible은 같은 시드로 같은 바이트가 나오는지 본다.
//
// 완료 기준(B1): "--seed 고정 시 같은 출력이 나온다". 시각은 호출자가 주므로
// 같은 시각을 주면 바이트까지 같아야 한다. CLI에서는 --start/--end로 시각을
// 고정한다(README의 재현성 절).
func TestSeedReproducible(t *testing.T) {
	reg := loadRegistry(t)
	mods, err := reg.PoC()
	if err != nil {
		t.Fatal(err)
	}
	mix := make([]ModuleWeight, 0, len(mods))
	for _, m := range mods {
		mix = append(mix, ModuleWeight{Module: m, Weight: 1})
	}

	render := func(seed uint64) []byte {
		opts := DefaultOptions()
		opts.Seed = seed
		g, err := New(mix, opts)
		if err != nil {
			t.Fatal(err)
		}
		var out []byte
		for i := 0; i < 500; i++ {
			out = g.Append(out, uint64(i), fixedTime.Add(time.Duration(i)*time.Millisecond))
			out = append(out, '\n')
		}
		return out
	}

	first, second := render(42), render(42)
	if !bytes.Equal(first, second) {
		t.Error("같은 시드인데 출력이 다르다")
	}
	if bytes.Equal(first, render(43)) {
		t.Error("다른 시드인데 출력이 같다")
	}
}

// TestCloneStreamsDiffer는 워커별 복제가 서로 다른 값을 내는지 본다.
//
// 모든 워커가 같은 수열을 쓰면 고유값 수가 워커 수만큼 줄어든다.
func TestCloneStreamsDiffer(t *testing.T) {
	reg := loadRegistry(t)
	m, err := reg.Module("traffic_allow")
	if err != nil {
		t.Fatal(err)
	}
	base := newGenerator(t, m, nil)

	first := base.Clone(0).Append(nil, 0, fixedTime)
	second := base.Clone(1).Append(nil, 0, fixedTime)
	if bytes.Equal(first, second) {
		t.Error("워커 0과 1의 첫 줄이 같다. 난수 스트림이 분리되지 않았다")
	}
	// 같은 스트림 번호는 같은 값이어야 한다(재현성).
	again := base.Clone(0).Append(nil, 0, fixedTime)
	if !bytes.Equal(first, again) {
		t.Error("같은 스트림 번호인데 값이 다르다")
	}
}

// TestAppendDoesNotAllocate는 생성 경로의 할당을 못박는다.
//
// AGENTS.md §5.6: 이벤트마다 객체·문자열을 만들지 않는다. 버퍼를 넉넉히
// 잡아 두면 append가 늘어나지 않으므로 할당이 0이어야 한다.
func TestAppendDoesNotAllocate(t *testing.T) {
	reg := loadRegistry(t)
	m, err := reg.Module("traffic_allow")
	if err != nil {
		t.Fatal(err)
	}
	g := newGenerator(t, m, nil)

	buf := make([]byte, 0, 8<<10)
	// 버퍼를 한 번 데워서 append가 늘리는 할당을 제외한다.
	buf = g.Append(buf[:0], 0, fixedTime)

	allocs := testing.AllocsPerRun(200, func() {
		buf = g.Append(buf[:0], 1, fixedTime)
	})
	if allocs != 0 {
		t.Errorf("이벤트 하나에 %v번 할당한다. 0을 기대했다", allocs)
	}
}

// TestLEEFSkipsEmptyAttributes는 항상 빈 필드가 속성으로 나오지 않는지 본다.
func TestLEEFSkipsEmptyAttributes(t *testing.T) {
	reg := loadRegistry(t)
	m, err := reg.Module("Aips_Event")
	if err != nil {
		t.Fatal(err)
	}
	g := newGenerator(t, m, nil)
	line := string(g.Append(nil, 0, fixedTime))

	// file_content는 example이 없고 역할도 없는 필드다. 속성에 나오면 안 된다.
	if strings.Contains(line, "file_content=") {
		t.Error("항상 빈 필드 file_content가 속성으로 나왔다")
	}
	// 반대로 값이 있는 필드는 나와야 한다.
	if !strings.Contains(line, "src_ip=") {
		t.Error("src_ip 속성이 없다")
	}
}

// TestSyslogHeaderModes는 헤더 모드가 동작하는지 본다.
func TestSyslogHeaderModes(t *testing.T) {
	reg := loadRegistry(t)
	withHeader, err := reg.Module("traffic_allow") // 스키마가 RFC 5424를 말한다
	if err != nil {
		t.Fatal(err)
	}
	withoutHeader, err := reg.Module("tgIps") // CSV만
	if err != nil {
		t.Fatal(err)
	}

	cases := []struct {
		mode       HeaderMode
		module     *logschema.Module
		wantPrefix bool
	}{
		{HeaderAuto, withHeader, true},
		{HeaderAuto, withoutHeader, false},
		{HeaderAlways, withoutHeader, true},
		{HeaderNever, withHeader, false},
	}
	for _, c := range cases {
		g := newGenerator(t, c.module, func(o *Options) { o.SyslogHeader = c.mode })
		line := g.Append(nil, 0, fixedTime)
		got := line[0] == '<'
		if got != c.wantPrefix {
			t.Errorf("%s/%s: 헤더 여부가 %v다. %v를 기대했다", c.mode, c.module.Key, got, c.wantPrefix)
		}
	}
}

// TestProbeTrailer는 꼬리표가 붙고 CSV 필드 수가 바뀌지 않는지 본다.
func TestProbeTrailer(t *testing.T) {
	reg := loadRegistry(t)
	m, err := reg.Module("tgIps")
	if err != nil {
		t.Fatal(err)
	}
	g := newGenerator(t, m, func(o *Options) { o.ProbeTrailer = true })
	line := g.Append(nil, 7, fixedTime)

	if !bytes.Contains(line, []byte(ProbeMarker)) {
		t.Fatalf("꼬리표가 없다: %q", head(line))
	}
	if !bytes.Contains(line, []byte("seq=7")) {
		t.Errorf("순번이 없다: %q", head(line))
	}
	// 꼬리표는 마지막 필드 값에 공백으로 이어 붙으므로 필드 수가 같아야 한다.
	if got := bytes.Count(line, []byte{m.Format.Delimiter}) + 1; got != len(m.Fields) {
		t.Errorf("필드가 %d개다. %d개를 기대했다", got, len(m.Fields))
	}
}

// TestIPCardinality는 --ip-cardinality가 고유값 수의 상한이 되는지 본다.
//
// 저장소 비교에서 인덱스 크기를 좌우하는 값이므로 설정이 실제로 반영되어야
// 한다 (docs/architecture.md §13.4 디스크 효율).
func TestIPCardinality(t *testing.T) {
	reg := loadRegistry(t)
	m, err := reg.Module("tgIps")
	if err != nil {
		t.Fatal(err)
	}
	const cardinality = 8
	g := newGenerator(t, m, func(o *Options) {
		o.IPCardinality = cardinality
		o.ZipfS = 0.3 // 고르게 뽑아 상한에 닿게 한다
	})

	// tgIps의 sip는 10번째 필드다. 필드 순서로 꺼낸다.
	sipIndex := -1
	for i, f := range m.Fields {
		if f.Name == "sip" {
			sipIndex = i
			break
		}
	}
	if sipIndex < 0 {
		t.Fatal("tgIps에 sip 필드가 없다")
	}

	seen := make(map[string]bool)
	for i := 0; i < 2000; i++ {
		line := g.Append(nil, uint64(i), fixedTime)
		fields := bytes.Split(line, []byte{m.Format.Delimiter})
		seen[string(fields[sipIndex])] = true
	}
	if len(seen) > cardinality {
		t.Errorf("고유 출발지 IP가 %d개다. %d개를 넘을 수 없다", len(seen), cardinality)
	}
	if len(seen) < 2 {
		t.Errorf("고유 출발지 IP가 %d개뿐이다. 분포가 동작하지 않는다", len(seen))
	}
}

// TestActionDistribution은 --actions를 주면 action이 그 값들로만 나오는지 본다.
func TestActionDistribution(t *testing.T) {
	reg := loadRegistry(t)
	m, err := reg.Module("tgIps")
	if err != nil {
		t.Fatal(err)
	}
	g := newGenerator(t, m, func(o *Options) {
		o.Actions = []WeightedValue{{"3001", 70}, {"3002", 30}}
	})
	actionIndex := -1
	for i, f := range m.Fields {
		if f.SearchIndex == "action" {
			actionIndex = i
			break
		}
	}
	if actionIndex < 0 {
		t.Fatal("tgIps에 action 필드가 없다")
	}
	seen := make(map[string]int)
	for i := 0; i < 500; i++ {
		line := g.Append(nil, uint64(i), fixedTime)
		fields := bytes.Split(line, []byte{m.Format.Delimiter})
		seen[string(fields[actionIndex])]++
	}
	if len(seen) != 2 || seen["3001"] == 0 || seen["3002"] == 0 {
		t.Errorf("action 값이 %v다. 3001과 3002만 나와야 한다", seen)
	}
	if seen["3001"] <= seen["3002"] {
		t.Errorf("가중치가 반영되지 않았다: %v", seen)
	}
}

// TestNewRejectsBadInput은 잘못된 설정을 거절하는지 본다.
func TestNewRejectsBadInput(t *testing.T) {
	reg := loadRegistry(t)
	m, err := reg.Module("tgIps")
	if err != nil {
		t.Fatal(err)
	}
	cases := []struct {
		name string
		mix  []ModuleWeight
		opts func(*Options)
	}{
		{"모듈 없음", nil, nil},
		{"비율 0", []ModuleWeight{{Module: m, Weight: 0}}, nil},
		{"모듈 nil", []ModuleWeight{{Module: nil, Weight: 1}}, nil},
		{"ip-cardinality 0", []ModuleWeight{{Module: m, Weight: 1}}, func(o *Options) { o.IPCardinality = 0 }},
		{"zipf-s 0", []ModuleWeight{{Module: m, Weight: 1}}, func(o *Options) { o.ZipfS = 0 }},
		{"port-random-ratio 범위 밖", []ModuleWeight{{Module: m, Weight: 1}}, func(o *Options) { o.PortRandomRatio = 1.5 }},
		{"syslog-header 모르는 값", []ModuleWeight{{Module: m, Weight: 1}}, func(o *Options) { o.SyslogHeader = "maybe" }},
		{"facility 범위 밖", []ModuleWeight{{Module: m, Weight: 1}}, func(o *Options) { o.SyslogFacility = 99 }},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			opts := DefaultOptions()
			if c.opts != nil {
				c.opts(&opts)
			}
			if _, err := New(c.mix, opts); err == nil {
				t.Error("오류를 기대했는데 통과했다")
			}
		})
	}
}

// TestMixWeights는 비율대로 모듈이 뽑히는지 본다.
func TestMixWeights(t *testing.T) {
	reg := loadRegistry(t)
	allow, err := reg.Module("traffic_allow")
	if err != nil {
		t.Fatal(err)
	}
	ips, err := reg.Module("tgIps")
	if err != nil {
		t.Fatal(err)
	}
	opts := DefaultOptions()
	g, err := New([]ModuleWeight{{allow, 90}, {ips, 10}}, opts)
	if err != nil {
		t.Fatal(err)
	}

	const samples = 4000
	allowCount := 0
	for i := 0; i < samples; i++ {
		line := g.Append(nil, uint64(i), fixedTime)
		if bytes.HasPrefix(line, []byte("<")) {
			allowCount++ // traffic_allow만 syslog 헤더가 붙는다
		}
	}
	ratio := float64(allowCount) / samples
	// 0.9에서 크게 벗어나면 비율 계산이 틀린 것이다. 난수 흔들림은 ±0.03이면 넉넉하다.
	if ratio < 0.87 || ratio > 0.93 {
		t.Errorf("traffic_allow 비율이 %.3f다. 0.9 근처를 기대했다", ratio)
	}
}

// BenchmarkAppend는 줄 하나를 만드는 비용을 잰다. 할당이 0이어야 한다.
func BenchmarkAppend(b *testing.B) {
	path, err := logschema.FindPath(".")
	if err != nil {
		b.Fatal(err)
	}
	reg, err := logschema.Load(path)
	if err != nil {
		b.Fatal(err)
	}
	m, err := reg.Module("traffic_allow")
	if err != nil {
		b.Fatal(err)
	}
	g, err := New([]ModuleWeight{{Module: m, Weight: 1}}, DefaultOptions())
	if err != nil {
		b.Fatal(err)
	}
	buf := make([]byte, 0, 8<<10)
	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		buf = g.Append(buf[:0], uint64(i), fixedTime)
	}
	b.SetBytes(int64(len(buf)))
}
