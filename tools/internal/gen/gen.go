// Package gen은 schema/log-schema.json의 모듈 정의로 장비 포맷 그대로의 로그
// 줄을 만든다. CSV(백틱), LEEF 2.0, Syslog RFC 5424 헤더를 지원한다.
//
// 성능 규칙 (AGENTS.md §5.6): 이벤트마다 객체·문자열을 만들지 않는다. 모듈별
// 생성 계획과 값 풀은 시작할 때 한 번만 만들고, 생성은 호출자가 준 []byte에
// append만 한다. 생성 경로의 할당은 BenchmarkAppend에서 0 allocs/op로 확인한다.
//
// 관련 문서: docs/plan/tasks/B1.md, docs/architecture.md §4.1, §11.3.
package gen

import (
	"fmt"
	"math/rand/v2"
	"strconv"
	"strings"
	"time"

	"github.com/life-coding/clips/tools/internal/logschema"
)

// HeaderMode는 Syslog RFC 5424 헤더를 붙일지 정한다.
type HeaderMode string

const (
	// HeaderAuto는 스키마의 logFormat이 RFC 5424를 말하는 모듈에만 붙인다.
	HeaderAuto HeaderMode = "auto"
	// HeaderAlways는 모든 모듈에 붙인다. syslog 리스너로 보낼 때 쓴다.
	HeaderAlways HeaderMode = "always"
	// HeaderNever는 붙이지 않는다. 파일로 떨어뜨려 원본 CSV와 대조할 때 쓴다.
	HeaderNever HeaderMode = "never"
)

// HeaderModes는 HeaderMode의 값 전부다. CLI 검증에 쓴다.
var HeaderModes = []HeaderMode{HeaderAuto, HeaderAlways, HeaderNever}

// Options는 생성 분포와 포맷 설정이다. New가 복사해서 보관한다.
type Options struct {
	// Seed는 모든 난수의 출발점이다. 같은 Seed와 같은 워커 수면 같은 바이트가
	// 나온다 (B1 완료 기준: --seed 고정 시 같은 출력).
	Seed uint64

	IPCardinality      int     // 고유 IP 수. 출발지·목적지 각각
	ZipfS              float64 // Zipf 지수. 클수록 상위 소수에 몰린다
	UserCardinality    int
	DomainCardinality  int
	SessionCardinality int
	DeviceCardinality  int

	// DeviceNamePrefix가 비어 있으면 모듈의 device 값에서 만든다.
	DeviceNamePrefix string

	Countries       []WeightedValue
	Ports           []WeightedValue
	PortRandomRatio float64
	// Actions가 비어 있으면 action 필드는 스키마 example을 그대로 쓴다.
	Actions []WeightedValue

	SyslogHeader   HeaderMode
	SyslogFacility int
	SyslogSeverity int
	SyslogAppName  string

	// ProbeTrailer는 줄 끝에 " #clipsgen seq=.. ts=.."를 붙인다. logsink가
	// 유실·지연을 세기 위한 표시이고, 실제 장비 로그에는 없다. 기본은 꺼짐이다.
	ProbeTrailer bool

	// DeviceTZ는 시간대 없는 시각 칸(IPS stime, DPX 날짜·시각)을 쓸 벽시계의 시간대다. nil이면 UTC(B7).
	// 현지 시각으로 보내는 장비를 흉내 낼 때 준다 — 그때는 ingest 장비 대장의 시간대도 같게 둔다(B8).
	// RFC 5424 헤더는 시간대를 담으므로(Z) 이 값과 무관하게 UTC다.
	DeviceTZ *time.Location
}

// wallZone은 시간대 없는 시각 칸의 시간대다.
func (o Options) wallZone() *time.Location {
	if o.DeviceTZ == nil {
		return time.UTC
	}
	return o.DeviceTZ
}

// syslog 기본값. facility 16 = local0, severity 6 = informational (RFC 5424 §6.2.1).
const (
	defaultSyslogFacility = 16
	defaultSyslogSeverity = 6
	maxSyslogFacility     = 23
	maxSyslogSeverity     = 7
)

// DefaultOptions는 PoC에서 쓸 기본 분포다.
//
// IPCardinality 1000은 S 프로파일 하루치 로그의 고유 출발지 IP 수를 어림한
// 값이다. 저장소 비교(docs/architecture.md §13.4 디스크 효율)에서 이 값이
// 인덱스 크기를 좌우하므로 측정할 때 함께 적는다.
func DefaultOptions() Options {
	return Options{
		Seed:               1,
		IPCardinality:      1000,
		ZipfS:              1.1,
		UserCardinality:    200,
		DomainCardinality:  200,
		SessionCardinality: 1 << 20,
		DeviceCardinality:  4,
		Countries:          DefaultCountries,
		Ports:              DefaultPorts,
		PortRandomRatio:    0.3,
		SyslogHeader:       HeaderAuto,
		SyslogFacility:     defaultSyslogFacility,
		SyslogSeverity:     defaultSyslogSeverity,
	}
}

// normalize는 설정을 검사하고 빈 값을 기본값으로 채운다.
func (o *Options) normalize() error {
	if o.IPCardinality < 1 {
		return fmt.Errorf("ip-cardinality는 1 이상이어야 한다: %d", o.IPCardinality)
	}
	if o.ZipfS <= 0 {
		return fmt.Errorf("zipf-s는 0보다 커야 한다: %v", o.ZipfS)
	}
	if o.PortRandomRatio < 0 || o.PortRandomRatio > 1 {
		return fmt.Errorf("port-random-ratio는 0~1이어야 한다: %v", o.PortRandomRatio)
	}
	for _, p := range []*int{&o.UserCardinality, &o.DomainCardinality, &o.DeviceCardinality, &o.SessionCardinality} {
		if *p < 1 {
			*p = 1
		}
	}
	if len(o.Countries) == 0 {
		o.Countries = DefaultCountries
	}
	if len(o.Ports) == 0 {
		o.Ports = DefaultPorts
	}
	switch o.SyslogHeader {
	case "":
		o.SyslogHeader = HeaderAuto
	case HeaderAuto, HeaderAlways, HeaderNever:
	default:
		return fmt.Errorf("syslog-header는 auto, always, never 중 하나여야 한다: %q", o.SyslogHeader)
	}
	if o.SyslogFacility < 0 || o.SyslogFacility > maxSyslogFacility {
		return fmt.Errorf("syslog facility는 0~%d이어야 한다: %d", maxSyslogFacility, o.SyslogFacility)
	}
	if o.SyslogSeverity < 0 || o.SyslogSeverity > maxSyslogSeverity {
		return fmt.Errorf("syslog severity는 0~%d이어야 한다: %d", maxSyslogSeverity, o.SyslogSeverity)
	}
	return nil
}

// ModuleWeight는 생성할 모듈 하나와 상대 비율이다.
type ModuleWeight struct {
	Module *logschema.Module
	Weight float64
}

// modulePlan은 모듈 하나를 줄로 만드는 계획이다. 만든 뒤에는 읽기 전용이다.
type modulePlan struct {
	mod    *logschema.Module
	delim  byte
	kind   logschema.FormatKind
	syslog bool

	// fields는 CSV면 전체 필드, LEEF면 data 구역 필드만 담는다(header 구역은
	// leefHead로 접힌다).
	fields   []fieldPlan
	leefHead []byte   // "LEEF:2.0|Clips|AIPS|1.0|event|x09|"
	priVer   []byte   // "<134>1 "
	appName  []byte   // RFC 5424 APP-NAME
	msgID    []byte   // RFC 5424 MSGID. 모듈 코드를 쓴다
	devNames [][]byte // 이 모듈의 장비 이름 풀
}

type builder struct {
	pools *pools
	opt   Options
}

// Generator는 모듈 묶음 하나에 대한 생성기다.
//
// **스레드 안전하지 않다.** Generator 하나는 goroutine 하나가 독점한다.
// 워커를 여러 개 쓸 때는 Clone으로 난수 스트림만 분리한 복제를 만든다.
type Generator struct {
	plans []*modulePlan
	cum   []float64 // 모듈 선택 누적 비율. 마지막이 1.0
	pools *pools
	opt   Options
	rng   *rand.Rand
	ctx   evctx
	last  int // 마지막 Append가 고른 모듈의 색인
}

// New는 생성기를 만든다.
//
// mix의 Weight 합이 1일 필요는 없다(상대 비율로 쓴다). mix가 비었거나 Weight가
// 0 이하면 오류다. 값 풀을 만들기 때문에 호출 비용이 크다 — 워커마다 부르지 말고
// Clone을 쓴다.
func New(mix []ModuleWeight, opt Options) (*Generator, error) {
	if len(mix) == 0 {
		return nil, fmt.Errorf("생성할 모듈이 없다")
	}
	if err := opt.normalize(); err != nil {
		return nil, fmt.Errorf("생성 설정: %w", err)
	}
	total := 0.0
	for _, mw := range mix {
		if mw.Module == nil {
			return nil, fmt.Errorf("모듈이 비어 있다")
		}
		if mw.Weight <= 0 {
			return nil, fmt.Errorf("모듈 %s의 비율이 0 이하다: %v", mw.Module.Key, mw.Weight)
		}
		total += mw.Weight
	}

	b := &builder{pools: buildPools(opt), opt: opt}
	g := &Generator{pools: b.pools, opt: opt, cum: make([]float64, len(mix))}
	acc := 0.0
	for i, mw := range mix {
		p, err := b.buildModulePlan(mw.Module)
		if err != nil {
			return nil, fmt.Errorf("모듈 %s 생성 계획: %w", mw.Module.Key, err)
		}
		g.plans = append(g.plans, p)
		acc += mw.Weight
		g.cum[i] = acc / total
	}
	g.cum[len(g.cum)-1] = 1.0
	g.useStream(0)
	return g, nil
}

// useStream은 난수원을 교체한다. PCG는 (seed, stream) 두 값을 받으므로 시드를
// 유지한 채 워커별로 겹치지 않는 수열을 뽑을 수 있다.
func (g *Generator) useStream(stream uint64) {
	g.rng = rand.New(rand.NewPCG(g.opt.Seed, stream)) //nolint:gosec // 부하 생성용 분포. 암호학적 난수가 필요하지 않다 (docs/coding-rules.md §3.6)
	g.ctx.rng = g.rng
}

// Clone은 생성 계획과 값 풀을 함께 쓰고 난수 스트림만 분리한 생성기를 돌려준다.
//
// 워커 i는 Clone(uint64(i))을 쓴다. 같은 시드·같은 워커 수면 워커별 출력이
// 같다. 복제는 원본과 상태를 공유하지 않으므로 각자의 goroutine에서 쓸 수 있다
// (공유하는 plans·pools는 읽기 전용이다).
func (g *Generator) Clone(stream uint64) *Generator {
	c := &Generator{plans: g.plans, cum: g.cum, pools: g.pools, opt: g.opt}
	c.useStream(stream)
	return c
}

// Modules는 생성 대상 모듈을 mix 순서로 돌려준다. 호출자는 수정하지 않는다.
func (g *Generator) Modules() []*logschema.Module {
	out := make([]*logschema.Module, 0, len(g.plans))
	for _, p := range g.plans {
		out = append(out, p.mod)
	}
	return out
}

// buildModulePlan은 모듈 하나의 생성 계획을 만든다.
func (b *builder) buildModulePlan(m *logschema.Module) (*modulePlan, error) {
	if len(m.Fields) == 0 {
		return nil, fmt.Errorf("필드가 없다")
	}
	if m.Format.Delimiter == 0 {
		return nil, fmt.Errorf("구분자를 알 수 없다: %q", m.Format.SourceText)
	}
	delim := m.Format.Delimiter

	p := &modulePlan{
		mod:    m,
		delim:  delim,
		kind:   m.Format.Kind,
		syslog: b.opt.SyslogHeader == HeaderAlways || (b.opt.SyslogHeader == HeaderAuto && m.Format.Syslog5424),
	}

	prefix := b.opt.DeviceNamePrefix
	if prefix == "" {
		prefix = devicePrefix(m)
	}
	p.devNames = make([][]byte, b.opt.DeviceCardinality)
	for i := range p.devNames {
		p.devNames[i] = []byte(fmt.Sprintf("%s-%02d", prefix, i+1))
	}

	if p.syslog {
		// RFC 5424 §6.2.1: PRIVAL = facility * 8 + severity
		pri := b.opt.SyslogFacility*8 + b.opt.SyslogSeverity
		p.priVer = []byte(fmt.Sprintf("<%d>1 ", pri))
		appName := b.opt.SyslogAppName
		if appName == "" {
			appName = strings.ToLower(prefix)
		}
		p.appName = []byte(appName)
		p.msgID = []byte(m.LogID)
		if len(p.msgID) == 0 {
			p.msgID = []byte("-") // RFC 5424의 NILVALUE
		}
	}

	for _, f := range m.Fields {
		if p.kind == logschema.FormatLEEF2 && f.Section == "header" {
			continue // LEEF 헤더는 아래에서 한 번에 만든다
		}
		p.fields = append(p.fields, b.buildFieldPlan(m.LogID, f, delim, p.devNames))
	}
	if len(p.fields) == 0 {
		return nil, fmt.Errorf("생성할 data 필드가 없다")
	}

	if p.kind == logschema.FormatLEEF2 {
		head, err := leefHeader(m, delim)
		if err != nil {
			return nil, err
		}
		p.leefHead = head
	}
	return p, nil
}

// devicePrefix는 모듈의 device 값에서 장비 이름 접두사를 만든다.
// "NGFW" -> "NGFW". 쉼표로 여럿이면 첫 번째를 쓰고, 공백은 '-'로 바꾼다(RFC 5424 HOSTNAME에 공백을 쓸 수 없다).
func devicePrefix(m *logschema.Module) string {
	types := m.DeviceTypes()
	name := "device"
	if len(types) > 0 {
		name = types[0]
	}
	return strings.ReplaceAll(name, " ", "-")
}

// leefHeader는 LEEF 2.0 헤더를 만든다.
//
// 형식: LEEF:2.0|Vendor|Product|Version|EventID|DelimiterCharacter|
// 헤더 값은 스키마 header 구역의 example을 그대로 쓴다. delimiter 필드만 예외로
// 실제 구분자를 16진 표기(x09)로 적는다 — 구분자가 Tab이라 글자 그대로 넣으면
// 헤더와 속성 구분이 섞인다.
func leefHeader(m *logschema.Module, delim byte) ([]byte, error) {
	var out []byte
	count := 0
	for _, f := range m.Fields {
		if f.Section != "header" {
			continue
		}
		count++
		if strings.EqualFold(f.Name, "delimiter") {
			out = append(out, fmt.Sprintf("x%02x", delim)...)
		} else {
			out = append(out, sanitizeValue(f.Example, '|')...)
		}
		out = append(out, '|')
	}
	if count == 0 {
		return nil, fmt.Errorf("LEEF 모듈에 header 구역 필드가 없다")
	}
	return out, nil
}

// Append는 이벤트 한 건을 dst 뒤에 붙이고 늘어난 슬라이스를 돌려준다.
//
// 개행은 붙이지 않는다(프레이밍은 전송 계층이 정한다 — RFC 6587의
// octet-counting과 줄바꿈이 다르다). seq와 t는 호출자가 정한다: 과거 구간
// 채우기에서는 t가 과거 시각이다.
//
// 할당하지 않는다. dst의 용량이 모자랄 때만 append가 늘린다.
func (g *Generator) Append(dst []byte, seq uint64, t time.Time) []byte {
	g.last = g.pickModule()
	p := g.plans[g.last]

	c := &g.ctx
	c.time = t
	c.wall = t.In(g.opt.wallZone())
	c.seq = seq
	c.devIdx = c.rng.IntN(len(p.devNames))
	c.srcIdx = g.pools.srcIP.pickIndex(c.rng.Float64())
	c.dstIdx = g.pools.dstIP.pickIndex(c.rng.Float64())
	c.altSrcIdx = g.pools.srcIP.pickIndex(c.rng.Float64())
	c.altDstIdx = g.pools.dstIP.pickIndex(c.rng.Float64())

	if p.syslog {
		dst = appendSyslogHeader(dst, p, c)
	}
	switch p.kind {
	case logschema.FormatLEEF2:
		dst = appendLEEF(dst, p, c)
	default:
		dst = appendCSV(dst, p, c)
	}
	if g.opt.ProbeTrailer {
		dst = appendProbe(dst, seq, t)
	}
	return dst
}

// Last는 마지막 Append가 고른 모듈의 색인이다(mix 순서). 모듈별 보낸 수를 세는 데 쓴다.
func (g *Generator) Last() int { return g.last }

// pickModule은 비율에 따라 모듈 하나를 고른다.
func (g *Generator) pickModule() int {
	if len(g.cum) == 1 {
		return 0
	}
	u := g.rng.Float64()
	lo, hi := 0, len(g.cum)-1
	for lo < hi {
		mid := int(uint(lo+hi) >> 1)
		if g.cum[mid] <= u {
			lo = mid + 1
		} else {
			hi = mid
		}
	}
	return lo
}

// appendSyslogHeader는 RFC 5424 헤더를 붙인다.
//
//	HEADER = PRI VERSION SP TIMESTAMP SP HOSTNAME SP APP-NAME SP PROCID SP MSGID
//
// PROCID와 STRUCTURED-DATA는 NILVALUE("-")다. loggen은 프로세스 ID나 구조화
// 데이터를 만들 이유가 없다.
func appendSyslogHeader(dst []byte, p *modulePlan, c *evctx) []byte {
	dst = append(dst, p.priVer...)
	dst = c.time.UTC().AppendFormat(dst, layoutSyslogRFC3339)
	dst = append(dst, ' ')
	dst = append(dst, p.devNames[c.devIdx]...)
	dst = append(dst, ' ')
	dst = append(dst, p.appName...)
	dst = append(dst, " - "...)
	dst = append(dst, p.msgID...)
	dst = append(dst, " - "...)
	return dst
}

// appendCSV는 필드를 순서대로 구분자로 이어 붙인다. 빈 값은 빈 칸으로 둔다.
func appendCSV(dst []byte, p *modulePlan, c *evctx) []byte {
	for i := range p.fields {
		if i > 0 {
			dst = append(dst, p.delim)
		}
		dst = p.fields[i].append(dst, c)
	}
	return dst
}

// appendLEEF는 LEEF 2.0 헤더 뒤에 구분자로 나눈 key=value를 붙인다.
//
// 항상 빈 값인 필드는 속성을 아예 넣지 않는다(LEEF는 없는 속성을 "값 없음"으로
// 읽는다). 값이 비는 경우가 있는 필드는 "key="로 남긴다.
func appendLEEF(dst []byte, p *modulePlan, c *evctx) []byte {
	dst = append(dst, p.leefHead...)
	first := true
	for i := range p.fields {
		f := &p.fields[i]
		if f.alwaysEmpty {
			continue
		}
		if !first {
			dst = append(dst, p.delim)
		}
		first = false
		dst = append(dst, f.key...)
		dst = append(dst, '=')
		dst = f.append(dst, c)
	}
	return dst
}

// ProbeMarker는 시험용 꼬리표의 시작 문자열이다. logsink가 이 값을 찾는다.
const ProbeMarker = " #clipsgen "

// appendProbe는 유실·지연 측정용 꼬리표를 붙인다.
//
// " #clipsgen seq=<순번> ts=<epoch 마이크로초>". 장비 로그에는 없는 필드이므로
// 기본으로 끄고, loggen -> logsink 왕복 측정에서만 켠다. CSV의 필드 수는
// 바뀌지 않는다(마지막 필드 값에 공백으로 이어 붙는다).
func appendProbe(dst []byte, seq uint64, t time.Time) []byte {
	dst = append(dst, ProbeMarker...)
	dst = append(dst, "seq="...)
	dst = appendUint(dst, seq)
	dst = append(dst, " ts="...)
	dst = strconv.AppendInt(dst, t.UnixMicro(), 10)
	return dst
}
