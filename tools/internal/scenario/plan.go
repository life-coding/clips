package scenario

import (
	"context"
	"crypto/rand"
	"encoding/binary"
	"errors"
	"fmt"
	"math"
	"net/netip"
	"strings"
	"time"

	"github.com/life-coding/clips/tools/internal/allow"
	"github.com/life-coding/clips/tools/internal/tmpl"
)

// Resolver는 시나리오가 이름으로 가리키는 대상·템플릿을 찾는다(데이터 디렉터리 + 내장).
type Resolver interface {
	Target(id string) (*Target, bool)
	Template(ref string) (*tmpl.Template, bool)
}

// Env는 점검·계획에 필요한 실행 환경이다.
type Env struct {
	Resolver Resolver
	Dicts    *tmpl.Dictionaries
	Allow    *allow.List
	// SkipResolve는 이름 풀기·허용 검사를 건너뛴다(저장만 할 때, 다른 기계에서 가져온 시나리오).
	SkipResolve bool
	// Counters는 카운터 모듈 목록이다(B6). nil이면 counters가 있는 시나리오를 거절한다.
	Counters CounterCatalog
}

// ResolvedTarget은 이름을 풀고 허용 검사를 통과한 대상이다.
type ResolvedTarget struct {
	Target
	Weight float64
	Addr   netip.Addr // 연결할 주소(이름을 푼 결과)
}

// Plan은 실행할 수 있게 풀어 둔 시나리오다.
type Plan struct {
	Scenario  *Scenario
	Seed      uint64
	Targets   []ResolvedTarget
	Mix       []tmpl.MixEntry
	Program   *tmpl.Program
	Templates []*tmpl.Template // Mix와 같은 순서
	// PlannedSeconds는 단계·지속 시간으로 정해진 실행 시간이다. 0이면 건수나 정지까지.
	PlannedSeconds int64
	Count          int64
	TimeStart      time.Time
	TimeEnd        time.Time
	// Counters는 카운터 설정이다(B6). 시나리오에 counters가 없으면 nil.
	Counters *CounterSetup
}

// Validation은 점검 결과다 (spec ScenarioValidation).
type Validation struct {
	OK            bool          `json:"ok"`
	Errors        []tmpl.Issue  `json:"errors"`
	Warnings      []string      `json:"warnings"`
	Timeline      []TimelineRow `json:"timeline,omitempty"`
	PlannedEvents *int64        `json:"planned_events"`
	PlannedBytes  *int64        `json:"planned_bytes"`
	// CounterLinesPerTick은 카운터 구간 하나의 최대 줄 수다(공격 시작·끝 줄 포함). counters가 없으면 nil.
	CounterLinesPerTick *int64 `json:"counter_lines_per_tick"`
	Seed                uint64 `json:"seed"`
	// NotAllowed는 허용 목록 때문에 실패한 대상이 있다는 뜻이다(API가 403으로 낸다).
	NotAllowed bool `json:"-"`
}

// TimelineRow는 단계 하나의 시작 초와 EPS다.
type TimelineRow struct {
	AtSeconds int64   `json:"at_seconds"`
	EPS       *int64  `json:"eps"`
	Label     *string `json:"label"`
}

// B1에서 잰 한계. 넘으면 결과 해석에 주의하라고 경고한다.
const (
	udpPerWorkerLimit = 400_000   // B1 §3: 워커 1개, 이보다 위에서는 커널이 버리고 송신 측에 안 보인다
	tcpPerWorkerLimit = 1_200_000 // B1 §2: TCP 워커 1개 약 150만, 여유를 둔다
	sampleLines       = 200       // 예상 바이트 어림에 쓰는 표본 줄 수
)

func (v *Validation) fail(path, format string, args ...any) {
	v.Errors = append(v.Errors, tmpl.Issue{Path: path, Message: fmt.Sprintf(format, args...)})
}

func (v *Validation) warn(format string, args ...any) {
	v.Warnings = append(v.Warnings, fmt.Sprintf(format, args...))
}

// Build는 시나리오를 점검하고 실행 계획을 만든다. 문제가 있으면 Plan은 nil이고 Validation.OK가
// false다. ctx는 이름 풀기에 쓴다.
func Build(ctx context.Context, s *Scenario, env Env) (*Plan, *Validation) {
	v := &Validation{Errors: []tmpl.Issue{}, Warnings: []string{}}
	p := &Plan{Scenario: s}
	if s.Seed != nil {
		p.Seed = *s.Seed
	} else {
		p.Seed = randomSeed()
	}
	v.Seed = p.Seed

	if s.FormatVersion != FormatVersion {
		v.fail("format_version", "형식 버전은 %d이어야 한다: %d", FormatVersion, s.FormatVersion)
	}
	if s.Name == "" || len(s.Name) > 128 {
		v.fail("name", "이름은 1~128자다")
	}
	inline := map[string]*tmpl.Template{}
	if len(s.Templates) > MaxTemplates {
		v.fail("templates", "들고 다니는 템플릿은 %d개까지다", MaxTemplates)
	}
	for i := range s.Templates {
		t := &s.Templates[i]
		if !strings.HasPrefix(t.ID, tmpl.UserPrefix) {
			v.fail(fmt.Sprintf("templates[%d].id", i), "시나리오에 넣는 템플릿은 user: ID여야 한다")
			continue
		}
		inline[t.ID] = t
	}

	checkRate(s, v)
	p.PlannedSeconds = plannedSeconds(s)
	if s.Stop != nil && s.Stop.Count != nil {
		p.Count = *s.Stop.Count
	}
	checkTimeRange(s, p, v)
	planMix(s, env, inline, p, v)
	planTargets(ctx, s, env, p, v)
	checkVerify(s, p, v)
	planCounters(s, env, p, v)
	if s.Options != nil && s.Options.ProbeTrailer {
		v.warn("probe_trailer가 켜져 있다: 줄 끝 꼬리표가 마지막 필드 값에 섞인다. 파서를 시험할 때는 끈다")
	}
	if s.Rate.Mode == RateUnlimited {
		v.warn("제한 없음(unlimited)은 CPU를 전부 쓴다. 다른 측정과 같은 시간에 돌리지 않는다")
	}

	if len(v.Errors) == 0 {
		v.Timeline = timeline(s)
		if ev := plannedEvents(s, p); ev >= 0 {
			v.PlannedEvents = &ev
			if p.Program != nil {
				b := int64(avgBytes(p.Program) * float64(ev))
				v.PlannedBytes = &b
			}
		}
	}
	v.OK = len(v.Errors) == 0
	if !v.OK {
		return nil, v
	}
	return p, v
}

func randomSeed() uint64 {
	var b [8]byte
	if _, err := rand.Read(b[:]); err != nil {
		return uint64(time.Now().UnixNano())
	}
	// spec의 seed는 JSON 정수다. 화면(JavaScript)이 정확히 다룰 수 있게 2^53 아래로 둔다.
	return binary.LittleEndian.Uint64(b[:]) & (1<<53 - 1)
}

func checkRate(s *Scenario, v *Validation) {
	r := s.Rate
	switch r.Mode {
	case RateConstant:
		if r.EPS < 1 || r.EPS > MaxEPS {
			v.fail("rate.eps", "EPS는 1~%d다", MaxEPS)
		}
		if len(r.Steps) > 0 || r.WarmupSeconds != 0 {
			v.fail("rate", "constant에는 steps·warmup_seconds를 쓰지 않는다")
		}
		if r.Burst != nil && *r.Burst < 1 {
			v.fail("rate.burst", "burst는 1 이상이다")
		}
	case RateSteps:
		if len(r.Steps) == 0 || len(r.Steps) > MaxSteps {
			v.fail("rate.steps", "단계는 1~%d개다", MaxSteps)
		}
		for i, st := range r.Steps {
			if st.EPS < 1 || st.EPS > MaxEPS {
				v.fail(fmt.Sprintf("rate.steps[%d].eps", i), "EPS는 1~%d다", MaxEPS)
			}
			if st.DurationSeconds < 1 || st.DurationSeconds > 604800 {
				v.fail(fmt.Sprintf("rate.steps[%d].duration_seconds", i), "단계 시간은 1초~7일이다")
			}
		}
		if r.WarmupSeconds < 0 || r.WarmupSeconds > 3600 {
			v.fail("rate.warmup_seconds", "준비 시간은 0~3600초다")
		}
		if r.EPS != 0 || r.Burst != nil {
			v.fail("rate", "steps에는 eps·burst를 쓰지 않는다(단계마다 eps)")
		}
	case RateUnlimited:
		if r.EPS != 0 || len(r.Steps) > 0 || r.Burst != nil || r.WarmupSeconds != 0 {
			v.fail("rate", "unlimited에는 다른 칸을 쓰지 않는다")
		}
	default:
		v.fail("rate.mode", "속도 모드 %q를 모른다 (constant, steps, unlimited)", r.Mode)
	}
	if s.Stop != nil {
		if s.Stop.DurationSeconds != nil && (*s.Stop.DurationSeconds < 1 || *s.Stop.DurationSeconds > 2_592_000) {
			v.fail("stop.duration_seconds", "1초~30일이다")
		}
		if s.Stop.Count != nil && *s.Stop.Count < 1 {
			v.fail("stop.count", "1 이상이다")
		}
	}
}

// plannedSeconds는 정해진 실행 시간이다(0이면 정하지 않음).
func plannedSeconds(s *Scenario) int64 {
	var total int64
	if s.Rate.Mode == RateSteps {
		total = int64(s.Rate.WarmupSeconds)
		for _, st := range s.Rate.Steps {
			total += int64(st.DurationSeconds)
		}
	}
	if s.Stop != nil && s.Stop.DurationSeconds != nil {
		if total == 0 || *s.Stop.DurationSeconds < total {
			total = *s.Stop.DurationSeconds
		}
	}
	return total
}

func checkTimeRange(s *Scenario, p *Plan, v *Validation) {
	if s.TimeRange == nil {
		return
	}
	a, err1 := time.Parse(time.RFC3339Nano, s.TimeRange.Start)
	b, err2 := time.Parse(time.RFC3339Nano, s.TimeRange.End)
	if err1 != nil || err2 != nil || !b.After(a) {
		v.fail("time_range", "start < end인 RFC 3339 시각이어야 한다")
		return
	}
	if p.Count <= 0 {
		v.fail("stop.count", "과거 구간 채우기에는 stop.count가 필요하다(구간을 나눌 분모)")
	}
	p.TimeStart, p.TimeEnd = a, b
}

func planMix(s *Scenario, env Env, inline map[string]*tmpl.Template, p *Plan, v *Validation) {
	if len(s.Mix) == 0 || len(s.Mix) > MaxMix {
		v.fail("mix", "구성은 1~%d개다", MaxMix)
		return
	}
	for i, m := range s.Mix {
		path := fmt.Sprintf("mix[%d]", i)
		if m.Weight <= 0 || math.IsNaN(m.Weight) || math.IsInf(m.Weight, 0) {
			v.fail(path+".weight", "비율은 0보다 큰 수다")
		}
		t, ok := inline[m.Template]
		if !ok && env.Resolver != nil {
			t, ok = env.Resolver.Template(m.Template)
		}
		if !ok {
			v.fail(path+".template", "템플릿 %q가 없다", m.Template)
			continue
		}
		p.Mix = append(p.Mix, tmpl.MixEntry{Template: t, Weight: m.Weight, Overrides: m.Overrides})
		p.Templates = append(p.Templates, t)
	}
	if len(v.Errors) > 0 {
		return
	}
	opt := tmpl.Options{Seed: p.Seed, Dicts: env.Dicts}
	if s.Options != nil {
		opt.ProbeTrailer = s.Options.ProbeTrailer
		if s.Options.HeaderOverride != nil {
			opt.HeaderOverride = *s.Options.HeaderOverride
		}
	}
	prog, err := tmpl.Compile(p.Mix, opt)
	if err != nil {
		if ce, ok := err.(*tmpl.CompileError); ok {
			idx := 0
			for k, m := range s.Mix {
				if m.Template == ce.Template {
					idx = k
					break
				}
			}
			for _, is := range ce.Issues {
				v.fail(fmt.Sprintf("mix[%d](%s).%s", idx, ce.Template, is.Path), "%s", is.Message)
			}
			return
		}
		v.fail("mix", "%v", err)
		return
	}
	p.Program = prog
}

func planTargets(ctx context.Context, s *Scenario, env Env, p *Plan, v *Validation) {
	if len(s.Targets) == 0 || len(s.Targets) > MaxTargets {
		v.fail("targets", "대상은 1~%d개다", MaxTargets)
		return
	}
	var totalWeight float64
	for i, e := range s.Targets {
		path := fmt.Sprintf("targets[%d]", i)
		var t Target
		weight := 1.0
		switch {
		case e.Ref != nil:
			found, ok := (*Target)(nil), false
			if env.Resolver != nil {
				found, ok = env.Resolver.Target(e.Ref.TargetID)
			}
			if !ok {
				v.fail(path+".target_id", "저장한 대상 %q가 없다", e.Ref.TargetID)
				continue
			}
			t = *found
			if e.Ref.Weight > 0 {
				weight = e.Ref.Weight
			} else if t.Weight > 0 {
				weight = t.Weight
			}
		case e.Def != nil:
			t = *e.Def
			if t.Weight > 0 {
				weight = t.Weight
			}
		default:
			v.fail(path, "대상이 비어 있다")
			continue
		}
		if issues := CheckTarget(&t); len(issues) > 0 {
			for _, is := range issues {
				v.fail(path+"."+is.Path, "%s", is.Message)
			}
			continue
		}
		rt := ResolvedTarget{Target: t, Weight: weight}
		if !env.SkipResolve && env.Allow != nil {
			addr, _, err := env.Allow.Resolve(ctx, t.Host, t.Port)
			if err != nil {
				v.fail(path+".host", "%v", err)
				v.NotAllowed = v.NotAllowed || errors.Is(err, allow.ErrNotAllowed)
				continue
			}
			rt.Addr = addr
		}
		totalWeight += weight
		p.Targets = append(p.Targets, rt)
	}
	if totalWeight <= 0 {
		return
	}
	// 대상별 워커당 EPS가 B1 측정 한계를 넘으면 알린다.
	peak := peakEPS(s)
	for _, t := range p.Targets {
		if peak <= 0 {
			break
		}
		perWorker := float64(peak) * t.Weight / totalWeight / float64(workersOf(&t.Target))
		switch {
		case t.Protocol == ProtoUDP && perWorker > udpPerWorkerLimit:
			v.warn("대상 %s: UDP 워커당 %.0f EPS는 B1 측정 한계(워커 1개 약 40만)를 넘는다. 커널이 버려도 송신 쪽에는 오류가 보이지 않는다", t.Name, perWorker)
		case perWorker > tcpPerWorkerLimit:
			v.warn("대상 %s: 워커당 %.0f EPS는 워커 1개의 한계에 가깝다. workers를 늘린다", t.Name, perWorker)
		}
	}
}

func workersOf(t *Target) int {
	if t.Workers < 1 {
		return 1
	}
	return t.Workers
}

// CheckTarget은 대상 정의의 모양을 본다(이름 풀기·허용 검사는 하지 않는다).
func CheckTarget(t *Target) []tmpl.Issue {
	var out []tmpl.Issue
	bad := func(path, msg string) { out = append(out, tmpl.Issue{Path: path, Message: msg}) }
	if t.Name == "" || len(t.Name) > 64 {
		bad("name", "이름은 1~64자다")
	}
	switch t.Protocol {
	case ProtoUDP, ProtoTCP, ProtoTLS, ProtoHTTP, ProtoHTTPS:
	default:
		bad("protocol", "프로토콜은 udp, tcp, tls, http, https 중 하나다")
	}
	if t.Host == "" || len(t.Host) > 255 {
		bad("host", "호스트는 1~255자다")
	}
	if t.Port < 1 || t.Port > 65535 {
		bad("port", "포트는 1~65535다")
	}
	if t.SourceIP != nil && *t.SourceIP != "" {
		if _, err := netip.ParseAddr(*t.SourceIP); err != nil {
			bad("source_ip", "IP 주소가 아니다")
		}
	}
	switch t.TCPFraming {
	case "", "octet", "newline":
	default:
		bad("tcp_framing", "octet 또는 newline이다")
	}
	if t.Workers < 0 || t.Workers > MaxWorkers {
		bad("workers", fmt.Sprintf("워커는 1~%d다", MaxWorkers))
	}
	if t.Weight < 0 || math.IsNaN(t.Weight) {
		bad("weight", "비율은 0보다 크다")
	}
	if t.TLS != nil && t.TLS.CAFile != "" && !validFileName(t.TLS.CAFile) {
		bad("tls.ca_file", "데이터 디렉터리 certs/ 안의 파일 이름만 쓴다(경로 불가)")
	}
	if t.HTTP != nil {
		if t.HTTP.Path != "" && (t.HTTP.Path[0] != '/' || len(t.HTTP.Path) > 255) {
			bad("http.path", "/로 시작하는 255자 이하 경로다")
		}
		if t.HTTP.MaxRequestBytes != 0 && (t.HTTP.MaxRequestBytes < 1024 || t.HTTP.MaxRequestBytes > 8<<20) {
			bad("http.max_request_bytes", "1024~8388608이다")
		}
		if t.HTTP.MaxLines < 0 || t.HTTP.MaxLines > 10000 {
			bad("http.max_lines", "1~10000이다")
		}
	}
	return out
}

// validFileName은 경로 구분자·상위 디렉터리가 없는 파일 이름인지 본다(경로 조작 방지).
func validFileName(s string) bool {
	if s == "" || len(s) > 128 || s[0] == '.' {
		return false
	}
	for i := 0; i < len(s); i++ {
		c := s[i]
		if !fileNameByte(c) {
			return false
		}
	}
	return true
}

func checkVerify(s *Scenario, p *Plan, v *Validation) {
	vs := s.Verify
	if vs == nil || !vs.Enabled {
		return
	}
	if len(vs.DeviceIDs) == 0 {
		v.warn("저장 건수 대조가 켜져 있지만 device_ids가 없다: 결과는 unverifiable(셀 수 없음)이 된다. 대상의 source_ip를 ingest 장비로 등록하고 그 device_id를 적는다")
	}
	if len(vs.DeviceIDs) > 64 {
		v.fail("verify.device_ids", "64개까지다")
	}
	for i, id := range vs.DeviceIDs {
		if id <= 0 {
			v.fail(fmt.Sprintf("verify.device_ids[%d]", i), "device_id 0은 미등록 장비의 값이다. 등록한 장비의 번호를 쓴다")
		}
	}
	switch vs.TimeField {
	case "", "recv_time", "event_time":
	default:
		v.fail("verify.time_field", "recv_time 또는 event_time이다")
	}
	if g := vs.Grace(); g < 0 || g > 3600 {
		v.fail("verify.grace_seconds", "0~3600초다")
	}
	for _, t := range p.Templates {
		if t.ModuleID == nil {
			v.warn("템플릿 %s에는 module_id가 없어 모듈별 대조에서 빠진다(not_comparable)", t.ID)
		}
	}
	for _, t := range p.Targets {
		if t.SourceIP == nil || *t.SourceIP == "" {
			v.warn("대상 %s에 source_ip가 없다: 운영체제가 고른 주소로 나간다. 그 주소가 ingest에 등록된 장비여야 대조된다", t.Name)
		}
	}
}

// peakEPS는 계획의 가장 높은 목표 EPS다(제한 없음이면 0).
func peakEPS(s *Scenario) int64 {
	switch s.Rate.Mode {
	case RateConstant:
		return s.Rate.EPS
	case RateSteps:
		var m int64
		for _, st := range s.Rate.Steps {
			if st.EPS > m {
				m = st.EPS
			}
		}
		return m
	}
	return 0
}

func timeline(s *Scenario) []TimelineRow {
	var out []TimelineRow
	switch s.Rate.Mode {
	case RateConstant:
		eps := s.Rate.EPS
		out = append(out, TimelineRow{AtSeconds: 0, EPS: &eps})
	case RateSteps:
		var at int64
		if s.Rate.WarmupSeconds > 0 {
			eps := s.Rate.Steps[0].EPS
			label := "준비"
			out = append(out, TimelineRow{AtSeconds: 0, EPS: &eps, Label: &label})
			at = int64(s.Rate.WarmupSeconds)
		}
		for _, st := range s.Rate.Steps {
			eps := st.EPS
			row := TimelineRow{AtSeconds: at, EPS: &eps}
			if st.Label != "" {
				l := st.Label
				row.Label = &l
			}
			out = append(out, row)
			at += int64(st.DurationSeconds)
		}
	case RateUnlimited:
		out = append(out, TimelineRow{AtSeconds: 0})
	}
	return out
}

// plannedEvents는 예상 건수다. 정할 수 없으면 -1.
func plannedEvents(s *Scenario, p *Plan) int64 {
	var byRate int64 = -1
	switch s.Rate.Mode {
	case RateConstant:
		if p.PlannedSeconds > 0 {
			byRate = s.Rate.EPS * p.PlannedSeconds
		}
	case RateSteps:
		byRate = 0
		left := p.PlannedSeconds
		if s.Rate.WarmupSeconds > 0 {
			w := min64(int64(s.Rate.WarmupSeconds), left)
			byRate += s.Rate.Steps[0].EPS * w
			left -= w
		}
		for _, st := range s.Rate.Steps {
			d := min64(int64(st.DurationSeconds), left)
			byRate += st.EPS * d
			left -= d
		}
	}
	switch {
	case p.Count > 0 && (byRate < 0 || p.Count < byRate):
		return p.Count
	default:
		return byRate
	}
}

func min64(a, b int64) int64 {
	if a < b {
		return a
	}
	return b
}

// avgBytes는 표본 줄의 평균 크기다(복제본으로 만들어 실행의 난수 수열을 건드리지 않는다).
func avgBytes(prog *tmpl.Program) float64 {
	c := prog.Clone(1 << 40)
	buf := make([]byte, 0, 4096)
	var total int
	now := time.Now()
	for i := 0; i < sampleLines; i++ {
		buf = c.Append(buf[:0], uint64(i), now)
		total += len(buf) + 1
	}
	return float64(total) / sampleLines
}

// fileNameByte는 이름에 쓸 수 있는 글자인지 본다(정규식 대신 바이트 비교).
func fileNameByte(c byte) bool {
	return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '_' || c == '.' || c == '-'
}
