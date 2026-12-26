// Package metrics는 ingest의 카운터와 GET /internal/metrics 응답을 만든다.
//
// 형식은 spec/openapi/ops-metrics.yaml의 ProcessMetrics다. 데이터 경로는 원자 카운터만
// 올리고, 비율(EPS)·분위수·자원 값은 Run이 주기마다 미리 계산해 JSON으로 만들어 둔다.
// 응답은 그 바이트를 그대로 돌려준다 — "값은 미리 계산해 두고 응답에서 계산하지 않는다"
// (ops-metrics.yaml /internal/metrics). 모르는 값은 0이 아니라 null이다.
package metrics

import (
	"context"
	"encoding/json"
	"net/http"
	runtimemetrics "runtime/metrics"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
)

// ProcessName은 ops-metrics.yaml ProcessName이다. 제품명 접두어를 붙이지 않는다 (ADR-0008).
const ProcessName = "ingest"

// Instance는 ops-metrics.yaml ProcessMetrics.instance다. ingest-go와 ingest-java를 함께 띄울 때
// server가 행을 가를 수 있게 늘 낸다(S4 "프로세스 구분과 지표 포트", 권고값 go·java).
const Instance = "go"

// TopN은 by_device_type·by_module에 담는 상위 개수다.
const TopN = 20

// Stage 이름 (ops-metrics.yaml StageMetrics.stage).
const (
	StageRecv          = "recv"
	StageParse         = "parse"
	StageJournalAppend = "journal_append"
	StageStoreInsert   = "store_insert"
)

// Listener는 리스너 하나의 카운터다. 여러 고루틴이 함께 올린다.
type Listener struct {
	ID       string
	Protocol string
	Port     int

	Events      atomic.Uint64
	Bytes       atomic.Uint64
	Connections atomic.Int64
	// Oversize는 상한을 넘어 버린 메시지(UDP 데이터그램, TCP 프레임·줄, HTTP 줄)다.
	Oversize atomic.Uint64
	// Truncated는 연결이 끊겨 잘린 TCP 프레임이다.
	Truncated atomic.Uint64
	// ConnRejected는 연결 수 상한으로 받자마자 닫은 연결이다.
	ConnRejected atomic.Uint64
	// KernelDrops는 커널 소켓 버퍼에서 버려진 UDP 패킷 수를 돌려준다. 모르면 ok=false.
	KernelDrops func() (uint64, bool)

	prevEvents, prevBytes uint64 // refreshMu 아래에서만 쓴다
	// eps·bps는 마지막 주기 계산 값이다. 리스너 API가 주기 밖에서 읽으므로 원자 포인터로 둔다.
	eps, bps atomic.Pointer[float64]
}

// Counters는 리스너 하나의 수치(ops-metrics.yaml ListenerCounters)다. 누적 값은 지금 값,
// 비율은 마지막 주기 값이다(응답에서 비율을 다시 계산하지 않는다). 여러 고루틴에서 불러도 안전하다.
func (l *Listener) Counters() ListenerCounters {
	ev, by := l.Events.Load(), l.Bytes.Load()
	lc := ListenerCounters{
		ID: l.ID, Protocol: l.Protocol, Port: intp(l.Port),
		ReceivedEventsTotal: u64p(ev), ReceivedBytesTotal: u64p(by),
		EPS: l.eps.Load(), BytesPerSec: l.bps.Load(),
	}
	if l.Protocol == "udp" && l.KernelDrops != nil {
		if d, ok := l.KernelDrops(); ok {
			lc.UDPDroppedTotal = u64p(d)
		}
	}
	if l.Protocol == "tcp" || l.Protocol == "http" {
		lc.Connections = u64p(uint64(max(l.Connections.Load(), 0)))
	}
	return lc
}

// Stage는 처리 단계 하나의 카운터다.
type Stage struct {
	Name    string
	Events  atomic.Uint64
	Bytes   atomic.Uint64
	Errors  atomic.Uint64
	Dropped atomic.Uint64
	Batches atomic.Uint64
	// Backpressure가 true면 이 단계가 앞 단계를 막고 있다(docs/architecture.md §4.1).
	Backpressure atomic.Bool
	// Queue는 이 단계 앞 큐의 (길이, 용량)이다. 큐가 없으면 nil.
	Queue func() (depth, capacity int)
	// Enabled가 false면 응답에 담지 않는다(예: 저장 소비자를 띄우지 않은 구성).
	Enabled atomic.Bool

	latency histogram

	prevEvents, prevBytes, prevBatches uint64
	eps, bps, batchAvg, p99ms          *float64
}

// Observe는 배치 하나를 처리한 시간을 기록한다.
func (s *Stage) Observe(d time.Duration) { s.latency.observe(d) }

// JournalSource는 Journal 상태를 돌려준다. app이 journal 패키지에서 채운다.
type JournalSource func() (*JournalStream, []ConsumerLag)

// Registry는 프로세스의 카운터 전체다.
type Registry struct {
	started       time.Time
	schemaVersion uint32
	interval      time.Duration

	// listeners는 리스너 API로 실행 중에 늘고 준다. 순서는 등록 순서다.
	listenersMu sync.Mutex
	listeners   []*Listener
	Recv        Stage
	Parse       Stage
	Append      Stage
	Store       Stage

	ParseFailed  atomic.Uint64
	ParsePartial atomic.Uint64
	// EventTimeOutOfRange는 장비 시계가 틀려 발생 시각을 수신 시각으로 바꾼 줄이다(ops-metrics.yaml
	// IngestMetrics.event_time_out_of_range_total).
	EventTimeOutOfRange atomic.Uint64
	Rejects             [16]atomic.Uint64 // schemagen.RejectReason별

	// 모듈별 수신은 module_id로 센다. 실행 중 등록한 로그 유형의 모듈도 적용한 다음 창부터 나온다(S5, D3 남은 문제 4).
	modMu        sync.RWMutex
	modules      map[uint32]*moduleCounters
	moduleInfo   atomic.Pointer[[]ModuleInfo] // 지금 판의 모듈 목록(SetModules)
	ByDeviceType [256]atomic.Uint64           // 장비 종류 코드별(255 넘는 코드는 0에 센다)
	deviceLabel  atomic.Pointer[func(uint32) string]

	LastRecoveryMS atomic.Pointer[float64]
	Journal        JournalSource
	// Extras는 다른 패키지가 가진 표·상태다(app이 채운다). nil인 칸은 응답에서 뺀다.
	Extras Extras
	// lastIngest는 마지막 스냅샷의 수신 묶음이다. include 요청이 큰 표를 더할 때 쓴다.
	last atomic.Pointer[processMetrics]

	// refreshMu는 스냅샷 계산을 하나로 줄 세운다. 창(직전 값·분위수 칸·CPU 표본) 상태를 바꾸므로
	// Run의 주기 계산과 Refresh(테스트·종료 직전)가 동시에 돌면 안 된다.
	refreshMu  sync.Mutex
	prevDevice [256]uint64
	snapshot   atomic.Pointer[[]byte]
	cpu        cpuSampler
	gcPrev     []uint64
}

// ModuleInfo는 by_module 행의 설명이다(ops-metrics.yaml ModuleCounter).
type ModuleInfo struct {
	ID        uint32
	Label     string
	Origin    string // content | user
	LogTypeID string // 모르면 빈 문자열
}

type moduleCounters struct {
	events, failed, partial atomic.Uint64
	prev                    uint64 // refreshMu 아래에서만 쓴다
}

// Extras는 지표 응답에 더하는 표·상태의 원천이다. 각 함수는 여러 고루틴에서 불러도 안전해야 한다.
type Extras struct {
	Config       func() *ConfigApplyState
	Unregistered func(rows bool) *UnregisteredTable
	Candidates   func(rows bool) *CandidateTable
	Quarantine   func() *QuarantineUsage
	// Devices는 장비별 수신 표다. since는 요청의 devices_since(없으면 빈 문자열)다 — 모르는 커서면 표 전체를 준다.
	Devices     func(since string) DeviceTable
	DevicesTick func(window float64)
	// IO는 저장소 디스크·상한 삭제 지표다. nil이거나 nil을 돌려주면 io를 내지 않는다(저장을 띄우지 않은 구성).
	IO func() *IOMetrics
}

// New는 Registry를 만든다. modules는 처음 판의 모듈 목록이다(SetModules).
func New(schemaVersion uint32, modules []ModuleInfo, deviceLabel func(uint32) string, interval time.Duration) *Registry {
	r := &Registry{
		started:       time.Now(),
		schemaVersion: schemaVersion,
		interval:      interval,
		modules:       map[uint32]*moduleCounters{},
	}
	r.SetModules(schemaVersion, modules, deviceLabel)
	r.Recv.Name, r.Parse.Name, r.Append.Name, r.Store.Name = StageRecv, StageParse, StageJournalAppend, StageStoreInsert
	r.Recv.Enabled.Store(true)
	r.Parse.Enabled.Store(true)
	r.Append.Enabled.Store(true)
	return r
}

// AddListener는 리스너 카운터를 등록한다. 실행 중에 불러도 된다.
func (r *Registry) AddListener(l *Listener) {
	r.listenersMu.Lock()
	r.listeners = append(r.listeners, l)
	r.listenersMu.Unlock()
}

// RemoveListener는 닫은 리스너의 카운터를 뺀다. 다음 스냅샷부터 행이 사라진다.
func (r *Registry) RemoveListener(l *Listener) {
	r.listenersMu.Lock()
	defer r.listenersMu.Unlock()
	for i, x := range r.listeners {
		if x == l {
			r.listeners = append(r.listeners[:i:i], r.listeners[i+1:]...)
			return
		}
	}
}

// Listeners는 등록된 리스너 카운터의 복사본이다(등록 순서).
func (r *Registry) Listeners() []*Listener {
	r.listenersMu.Lock()
	defer r.listenersMu.Unlock()
	return append([]*Listener(nil), r.listeners...)
}

// CountDeviceType은 장비 종류별 수신을 센다.
func (r *Registry) CountDeviceType(code uint32, n uint64) {
	if code >= uint32(len(r.ByDeviceType)) {
		code = 0
	}
	r.ByDeviceType[code].Add(n)
}

// SetModules는 지금 판의 모듈 목록과 schema_version을 바꾼다(설정 스냅샷 적용 뒤). 이미 센 값은 module_id로 남는다.
func (r *Registry) SetModules(schemaVersion uint32, modules []ModuleInfo, deviceLabel func(uint32) string) {
	ms := append([]ModuleInfo(nil), modules...)
	r.moduleInfo.Store(&ms)
	if deviceLabel == nil && r.deviceLabel.Load() == nil {
		deviceLabel = func(uint32) string { return "" }
	}
	if deviceLabel != nil {
		r.deviceLabel.Store(&deviceLabel)
	}
	r.refreshMu.Lock()
	r.schemaVersion = schemaVersion
	r.refreshMu.Unlock()
}

// AddModule은 모듈 하나의 배치 누적을 더한다(파싱 일꾼이 배치마다 부른다).
func (r *Registry) AddModule(id uint32, events, failed, partial uint64) {
	r.modMu.RLock()
	c := r.modules[id]
	r.modMu.RUnlock()
	if c == nil {
		r.modMu.Lock()
		if c = r.modules[id]; c == nil {
			c = &moduleCounters{}
			r.modules[id] = c
		}
		r.modMu.Unlock()
	}
	if events > 0 {
		c.events.Add(events)
	}
	if failed > 0 {
		c.failed.Add(failed)
	}
	if partial > 0 {
		c.partial.Add(partial)
	}
}

// ModuleEvents는 모듈 하나의 누적 성공 건수다(시험용).
func (r *Registry) ModuleEvents(id uint32) uint64 {
	r.modMu.RLock()
	defer r.modMu.RUnlock()
	if c := r.modules[id]; c != nil {
		return c.events.Load()
	}
	return 0
}

// Run은 interval마다 스냅샷을 다시 만든다. ctx가 끝나면 돌아온다.
func (r *Registry) Run(ctx context.Context) {
	r.refresh()
	t := time.NewTicker(r.interval)
	defer t.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-t.C:
			r.refresh()
		}
	}
}

// ServeHTTP는 GET /internal/metrics다. 미리 만든 JSON을 돌려준다.
func (r *Registry) ServeHTTP(w http.ResponseWriter, req *http.Request) {
	if req.Method != http.MethodGet {
		w.Header().Set("Allow", http.MethodGet)
		http.Error(w, "GET만 받는다", http.StatusMethodNotAllowed)
		return
	}
	snap := r.snapshot.Load()
	if snap == nil {
		http.Error(w, "아직 지표가 없다", http.StatusServiceUnavailable)
		return
	}
	body := *snap
	q := req.URL.Query()
	if inc := q.Get("include"); inc != "" {
		if b := r.withTables(inc, q.Get("devices_since")); b != nil {
			body = b
		}
	}
	w.Header().Set("Content-Type", "application/json")
	_, _ = w.Write(body) //nolint:errcheck // 응답 쓰기 실패는 상대가 끊은 것이다. 고칠 방법이 없다
}

// withTables는 마지막 스냅샷에 include로 고른 큰 표를 더한 응답이다(ops-metrics.yaml GET /internal/metrics "큰 표는 요청할
// 때만"). 모르는 값은 무시한다. 고른 것이 없으면 nil. since는 devices_since다(devices를 고를 때만 뜻이 있다, S24).
func (r *Registry) withTables(include, since string) []byte {
	last := r.last.Load()
	if last == nil || last.Ingest == nil {
		return nil
	}
	var devices, unreg, cands bool
	for i, part := range strings.Split(include, ",") {
		if i >= 8 {
			break // maxItems 8
		}
		switch strings.TrimSpace(part) {
		case "devices":
			devices = true
		case "unregistered":
			unreg = true
		case "candidates":
			cands = true
		}
	}
	if !devices && !unreg && !cands {
		return nil
	}
	pm := *last
	ing := *last.Ingest
	pm.Ingest = &ing
	x := r.Extras
	if devices && x.Devices != nil {
		t := x.Devices(since)
		ing.ByDevice = t.Rows
		if ing.ByDevice == nil {
			ing.ByDevice = []DeviceCounter{}
		}
		ing.ByDeviceMode = DeviceModeFull
		if t.Changed {
			ing.ByDeviceMode = DeviceModeChanged
		}
		ing.ByDeviceCursor = t.Cursor
	}
	if unreg && x.Unregistered != nil {
		ing.Unregistered = x.Unregistered(true)
	}
	if cands && x.Candidates != nil {
		ing.Candidates = x.Candidates(true)
	}
	b, err := json.Marshal(pm)
	if err != nil {
		return nil
	}
	return b
}

// Snapshot은 마지막 스냅샷을 돌려준다(테스트용).
func (r *Registry) Snapshot() []byte {
	if s := r.snapshot.Load(); s != nil {
		return *s
	}
	return nil
}

// Refresh는 스냅샷을 지금 다시 만든다(테스트와 종료 직전 요약용).
func (r *Registry) Refresh() { r.refresh() }

func (r *Registry) refresh() {
	r.refreshMu.Lock()
	defer r.refreshMu.Unlock()
	window := r.interval.Seconds()
	now := time.Now().UTC()
	pm := processMetrics{
		Process:        ProcessName,
		Instance:       Instance,
		CollectedAt:    now.Format(time.RFC3339Nano),
		StartedAt:      r.started.UTC().Format(time.RFC3339Nano),
		LastRecoveryMS: r.LastRecoveryMS.Load(),
		WindowSeconds:  window,
		SchemaVersion:  u64p(uint64(r.schemaVersion)),
	}

	ing := &ingestMetrics{TopNLimit: u64p(TopN)}
	ing.Listeners = []ListenerCounters{} // 리스너를 다 닫아도 null이 아니라 빈 배열이다
	for _, l := range r.Listeners() {
		ev, by := l.Events.Load(), l.Bytes.Load()
		l.eps.Store(f64p(rate(ev, l.prevEvents, window)))
		l.bps.Store(f64p(rate(by, l.prevBytes, window)))
		l.prevEvents, l.prevBytes = ev, by
		ing.Listeners = append(ing.Listeners, l.Counters())
	}
	ing.ByModule = r.topModules(window)
	ing.ByDeviceType = r.topDeviceTypes(window)
	x := r.Extras
	if x.DevicesTick != nil {
		x.DevicesTick(window)
	}
	if x.Unregistered != nil {
		ing.Unregistered = x.Unregistered(false)
		ing.UnregisteredDevices = u64p(ing.Unregistered.Tracked)
	}
	if x.Candidates != nil {
		ing.Candidates = x.Candidates(false)
	}
	if x.Quarantine != nil {
		ing.Quarantine = x.Quarantine()
		ing.QuarantinedEventsTotal = ing.Quarantine.WrittenLinesTotal
	}
	if x.Config != nil {
		pm.Config = x.Config()
	}
	ing.ParseFailedTotal = u64p(r.ParseFailed.Load())
	ing.ShapeUnmatchedTotal = u64p(r.Rejects[schemagen.RejectShapeUnmatched].Load())
	ing.ParsePartialTotal = u64p(r.ParsePartial.Load())
	ing.EventTimeOutOfRangeTotal = u64p(r.EventTimeOutOfRange.Load())
	pm.Ingest = ing

	lat := &latencyMetrics{}
	for _, s := range []*Stage{&r.Recv, &r.Parse, &r.Append, &r.Store} {
		s.tick(window)
		if !s.Enabled.Load() {
			continue
		}
		pm.Stages = append(pm.Stages, s.render())
	}
	lat.ParseP99MS = r.Parse.p99ms
	lat.JournalAppendP99MS = r.Append.p99ms
	if r.Store.Enabled.Load() {
		lat.StoreInsertP99MS = r.Store.p99ms
	}
	pm.Latency = lat
	if x.IO != nil {
		pm.IO = x.IO()
	}

	if r.Journal != nil {
		if stream, lags := r.Journal(); stream != nil {
			pm.Journal = &journalMetrics{Streams: []JournalStream{*stream}}
			pm.Consumers = lags
		}
	}
	pm.Resources = r.resources(window)

	b, err := json.Marshal(pm)
	if err != nil {
		// 고정된 구조체만 직렬화하므로 실패하면 구현 실수다. 이전 스냅샷을 유지한다.
		return
	}
	r.last.Store(&pm)
	r.snapshot.Store(&b)
}

func (s *Stage) tick(window float64) {
	ev, by, bat := s.Events.Load(), s.Bytes.Load(), s.Batches.Load()
	s.eps = f64p(rate(ev, s.prevEvents, window))
	s.bps = f64p(rate(by, s.prevBytes, window))
	if bat > s.prevBatches {
		s.batchAvg = f64p(float64(ev-s.prevEvents) / float64(bat-s.prevBatches))
	} else {
		s.batchAvg = nil
	}
	s.p99ms = s.latency.windowP99ms()
	s.prevEvents, s.prevBytes, s.prevBatches = ev, by, bat
}

func (s *Stage) render() stageMetrics {
	sm := stageMetrics{
		Stage: s.Name, Process: ProcessName,
		EPS: s.eps, BytesPerSec: s.bps,
		EventsTotal: u64p(s.Events.Load()), BytesTotal: u64p(s.Bytes.Load()),
		ErrorsTotal: u64p(s.Errors.Load()), DroppedTotal: u64p(s.Dropped.Load()),
		BatchSizeAvg: s.batchAvg, P99MS: s.p99ms,
	}
	bp := s.Backpressure.Load()
	sm.Backpressure = &bp
	if s.Queue != nil {
		d, c := s.Queue()
		sm.QueueDepth, sm.QueueCapacity = u64p(uint64(d)), u64p(uint64(c))
	}
	return sm
}

func (r *Registry) topModules(window float64) []moduleCounter {
	infos := *r.moduleInfo.Load()
	out := make([]moduleCounter, 0, len(infos))
	r.modMu.RLock()
	defer r.modMu.RUnlock()
	for i := range infos {
		info := &infos[i]
		c := r.modules[info.ID]
		if c == nil {
			continue
		}
		n, f, p := c.events.Load(), c.failed.Load(), c.partial.Load()
		eps := rate(n, c.prev, window)
		c.prev = n
		if n|f|p == 0 {
			continue
		}
		mc := moduleCounter{ModuleID: info.ID, Label: strp(info.Label), EventsTotal: u64p(n), EPS: f64p(eps),
			ParseFailedTotal: u64p(f), ParsePartialTotal: u64p(p)}
		if info.Origin != "" {
			mc.Origin = strp(info.Origin)
		}
		if info.LogTypeID != "" {
			mc.LogTypeID = strp(info.LogTypeID)
		}
		out = append(out, mc)
	}
	sort.Slice(out, func(i, j int) bool { return *out[i].EventsTotal > *out[j].EventsTotal })
	return out[:min(len(out), TopN)]
}

func (r *Registry) topDeviceTypes(window float64) []deviceTypeCounter {
	var out []deviceTypeCounter
	for code := range r.ByDeviceType {
		n := r.ByDeviceType[code].Load()
		eps := rate(n, r.prevDevice[code], window)
		r.prevDevice[code] = n
		if n == 0 {
			continue
		}
		dc := deviceTypeCounter{DeviceType: uint32(code), EventsTotal: u64p(n), EPS: f64p(eps)}
		if label := (*r.deviceLabel.Load())(uint32(code)); label != "" {
			dc.Label = strp(label)
		}
		out = append(out, dc)
	}
	sort.Slice(out, func(i, j int) bool { return *out[i].EventsTotal > *out[j].EventsTotal })
	return out[:min(len(out), TopN)]
}

func (r *Registry) resources(window float64) *processResources {
	res := &processResources{Process: ProcessName, Runtime: "go"}
	samples := []runtimemetrics.Sample{
		{Name: "/memory/classes/heap/objects:bytes"},
		{Name: "/sched/pauses/total/gc:seconds"},
	}
	runtimemetrics.Read(samples)
	if samples[0].Value.Kind() == runtimemetrics.KindUint64 {
		res.GoHeapBytes = u64p(samples[0].Value.Uint64())
	}
	if samples[1].Value.Kind() == runtimemetrics.KindFloat64Histogram {
		res.GoGCPauseP99MS = r.gcPauseP99(samples[1].Value.Float64Histogram())
	}
	p := readProc()
	res.RSSBytes, res.VirtualBytes, res.OpenFDs, res.Threads = p.rss, p.vsz, p.fds, p.threads
	if p.cpuSeconds != nil {
		res.CPUPercent = r.cpu.percent(*p.cpuSeconds, window)
	}
	return res
}

// gcPauseP99는 직전 스냅샷 이후의 GC 멈춤 p99다. 멈춤이 없었으면 null.
func (r *Registry) gcPauseP99(h *runtimemetrics.Float64Histogram) *float64 {
	if len(r.gcPrev) != len(h.Counts) {
		r.gcPrev = make([]uint64, len(h.Counts))
	}
	var total uint64
	delta := make([]uint64, len(h.Counts))
	for i, c := range h.Counts {
		delta[i] = c - r.gcPrev[i]
		total += delta[i]
		r.gcPrev[i] = c
	}
	if total == 0 {
		return nil
	}
	target := (total*99 + 99) / 100
	var seen uint64
	for i, c := range delta {
		seen += c
		if seen >= target {
			return f64p(h.Buckets[i+1] * 1000)
		}
	}
	return nil
}

type cpuSampler struct {
	prev float64
	set  bool
}

func (c *cpuSampler) percent(cpuSeconds, window float64) *float64 {
	defer func() { c.prev, c.set = cpuSeconds, true }()
	if !c.set || window <= 0 {
		return nil
	}
	return f64p((cpuSeconds - c.prev) / window * 100)
}

func rate(now, prev uint64, window float64) float64 {
	if now < prev || window <= 0 {
		return 0
	}
	return float64(now-prev) / window
}

func u64p(v uint64) *uint64   { return &v }
func f64p(v float64) *float64 { return &v }
func intp(v int) *int         { return &v }
func strp(v string) *string   { return &v }
