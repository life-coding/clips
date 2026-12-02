// ops-metrics.yaml 스키마를 그대로 옮긴 JSON 모양. 포인터 칸은 "모르면 null"이다.
// 명세가 additionalProperties: false라 여기 없는 칸을 더하지 않는다.
package metrics

type processMetrics struct {
	Process        string            `json:"process"`
	Instance       string            `json:"instance,omitempty"`
	CollectedAt    string            `json:"collected_at"`
	StartedAt      string            `json:"started_at"`
	LastRecoveryMS *float64          `json:"last_recovery_ms"`
	WindowSeconds  float64           `json:"window_seconds"`
	SchemaVersion  *uint64           `json:"schema_version"`
	Ingest         *ingestMetrics    `json:"ingest,omitempty"`
	Stages         []stageMetrics    `json:"stages,omitempty"`
	Journal        *journalMetrics   `json:"journal,omitempty"`
	Consumers      []ConsumerLag     `json:"consumers,omitempty"`
	Resources      *processResources `json:"resources,omitempty"`
	Latency        *latencyMetrics   `json:"latency,omitempty"`
}

type ingestMetrics struct {
	Listeners              []ListenerCounters  `json:"listeners"`
	ByDeviceType           []deviceTypeCounter `json:"by_device_type"`
	ByModule               []moduleCounter     `json:"by_module"`
	TopNLimit              *uint64             `json:"top_n_limit"`
	UnregisteredDevices    *uint64             `json:"unregistered_devices"`
	QuarantinedEventsTotal *uint64             `json:"quarantined_events_total"`
	ParseFailedTotal       *uint64             `json:"parse_failed_total"`
	ParsePartialTotal      *uint64             `json:"parse_partial_total"`
}

// ListenerCounters는 ops-metrics.yaml ListenerCounters다. process·instance는 응답 최상위와 같아
// 생략한다(S4 규칙 3). 리스너 API의 Listener.counters에도 같은 모양을 쓴다.
type ListenerCounters struct {
	ID                  string   `json:"id"`
	Protocol            string   `json:"protocol"`
	Port                *int     `json:"port"`
	ReceivedEventsTotal *uint64  `json:"received_events_total"`
	ReceivedBytesTotal  *uint64  `json:"received_bytes_total"`
	EPS                 *float64 `json:"eps"`
	BytesPerSec         *float64 `json:"bytes_per_sec"`
	UDPDroppedTotal     *uint64  `json:"udp_dropped_total"`
	Connections         *uint64  `json:"connections"`
}

type deviceTypeCounter struct {
	DeviceType  uint32   `json:"device_type"`
	Label       *string  `json:"label"`
	EventsTotal *uint64  `json:"events_total"`
	EPS         *float64 `json:"eps"`
}

type moduleCounter struct {
	ModuleID    uint32   `json:"module_id"`
	Label       *string  `json:"label"`
	EventsTotal *uint64  `json:"events_total"`
	EPS         *float64 `json:"eps"`
}

type stageMetrics struct {
	Stage         string   `json:"stage"`
	Process       string   `json:"process"`
	EPS           *float64 `json:"eps"`
	BytesPerSec   *float64 `json:"bytes_per_sec"`
	EventsTotal   *uint64  `json:"events_total"`
	BytesTotal    *uint64  `json:"bytes_total"`
	ErrorsTotal   *uint64  `json:"errors_total"`
	DroppedTotal  *uint64  `json:"dropped_total"`
	QueueDepth    *uint64  `json:"queue_depth"`
	QueueCapacity *uint64  `json:"queue_capacity"`
	Backpressure  *bool    `json:"backpressure"`
	BatchSizeAvg  *float64 `json:"batch_size_avg"`
	P99MS         *float64 `json:"p99_ms"`
}

type journalMetrics struct {
	Streams []JournalStream `json:"streams"`
}

// JournalStream은 ops-metrics.yaml JournalStream이다.
type JournalStream struct {
	Stream                    string  `json:"stream"`
	HeadNextOffset            *uint64 `json:"head_next_offset"`
	EarliestOffset            *uint64 `json:"earliest_offset"`
	Segments                  *uint64 `json:"segments"`
	SegmentsDeletedTotal      *uint64 `json:"segments_deleted_total"`
	SegmentsForceDeletedTotal *uint64 `json:"segments_force_deleted_total"`
	BytesUsed                 *uint64 `json:"bytes_used"`
}

// ConsumerLag는 ops-metrics.yaml ConsumerLag다.
type ConsumerLag struct {
	Stream              string   `json:"stream"`
	Consumer            string   `json:"consumer"`
	Required            *bool    `json:"required"`
	CommittedNextOffset *uint64  `json:"committed_next_offset"`
	HeadNextOffset      *uint64  `json:"head_next_offset"`
	LagRecords          *uint64  `json:"lag_records"`
	LagSeconds          *float64 `json:"lag_seconds"`
	Status              string   `json:"status"`
}

type processResources struct {
	Process        string   `json:"process"`
	Runtime        string   `json:"runtime"`
	CPUPercent     *float64 `json:"cpu_percent"`
	RSSBytes       *uint64  `json:"rss_bytes"`
	VirtualBytes   *uint64  `json:"virtual_bytes"`
	OffHeapBytes   *uint64  `json:"off_heap_bytes"`
	JVMHeapUsed    *uint64  `json:"jvm_heap_used_bytes"`
	JVMHeapMax     *uint64  `json:"jvm_heap_max_bytes"`
	JVMGCPauseP99  *float64 `json:"jvm_gc_pause_p99_ms"`
	JVMGCPauseTot  *float64 `json:"jvm_gc_pause_total_ms"`
	GoHeapBytes    *uint64  `json:"go_heap_bytes"`
	GoGCPauseP99MS *float64 `json:"go_gc_pause_p99_ms"`
	Threads        *uint64  `json:"threads"`
	OpenFDs        *uint64  `json:"open_fds"`
}

type latencyMetrics struct {
	RecvToSearchableP50MS *float64 `json:"recv_to_searchable_p50_ms"`
	RecvToSearchableP95MS *float64 `json:"recv_to_searchable_p95_ms"`
	ParseP99MS            *float64 `json:"parse_p99_ms"`
	JournalAppendP99MS    *float64 `json:"journal_append_p99_ms"`
	StoreInsertP99MS      *float64 `json:"store_insert_p99_ms"`
	EventLossRatio        *float64 `json:"event_loss_ratio"`
}

// U64는 지표 값 포인터를 만든다(app이 JournalStream을 채울 때 쓴다).
func U64(v uint64) *uint64 { return &v }

// F64는 지표 값 포인터를 만든다.
func F64(v float64) *float64 { return &v }

// Bool은 지표 값 포인터를 만든다.
func Bool(v bool) *bool { return &v }
