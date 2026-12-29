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
	IO             *IOMetrics        `json:"io,omitempty"`
	Config         *ConfigApplyState `json:"config,omitempty"`
}

// ConfigApplyState는 ops-metrics.yaml ConfigApplyState다(설정 스냅샷 적용 상태, IC-R15).
type ConfigApplyState struct {
	AppliedRevision       uint64  `json:"applied_revision"`
	AppliedAt             *string `json:"applied_at"`
	Source                string  `json:"source"`
	LastAttemptedRevision *uint64 `json:"last_attempted_revision"`
	LastResult            *string `json:"last_result"`
	LastError             *string `json:"last_error"`
	ServerReachable       *bool   `json:"server_reachable"`
}

type ingestMetrics struct {
	Listeners    []ListenerCounters  `json:"listeners"`
	ByDeviceType []deviceTypeCounter `json:"by_device_type"`
	ByModule     []moduleCounter     `json:"by_module"`
	ByDevice     []DeviceCounter     `json:"by_device,omitempty"`
	// ByDeviceMode·ByDeviceCursor는 include=devices일 때만 담는다(S24, ops-metrics.yaml "바뀐 장비만").
	ByDeviceMode           string             `json:"by_device_mode,omitempty"`
	ByDeviceCursor         string             `json:"by_device_cursor,omitempty"`
	TopNLimit              *uint64            `json:"top_n_limit"`
	UnregisteredDevices    *uint64            `json:"unregistered_devices"`
	Unregistered           *UnregisteredTable `json:"unregistered,omitempty"`
	Candidates             *CandidateTable    `json:"candidates,omitempty"`
	Quarantine             *QuarantineUsage   `json:"quarantine,omitempty"`
	QuarantinedEventsTotal *uint64            `json:"quarantined_events_total"`
	ParseFailedTotal       *uint64            `json:"parse_failed_total"`
	// ShapeUnmatchedTotal은 형식 묶음의 어떤 정의에도 맞지 않아 거절한 줄(S16, ops-metrics.yaml IngestMetrics.shape_unmatched_total).
	ShapeUnmatchedTotal *uint64 `json:"shape_unmatched_total,omitempty"`
	ParsePartialTotal   *uint64 `json:"parse_partial_total"`
	// EventTimeOutOfRangeTotal은 발생 시각을 수신 시각으로 바꾼 줄이다(FX2, spec/journal/README.md §2.2).
	EventTimeOutOfRangeTotal *uint64 `json:"event_time_out_of_range_total"`
}

// by_device_mode 값(ops-metrics.yaml IngestMetrics.by_device_mode).
const (
	DeviceModeFull    = "full"
	DeviceModeChanged = "changed"
)

// DeviceTable은 장비별 수신 표 한 번의 응답이다. Changed가 false면 Rows가 표 전체, true면 커서 뒤로 바뀐 장비만이다.
// Cursor는 다음 요청의 devices_since다(불투명).
type DeviceTable struct {
	Rows    []DeviceCounter
	Changed bool
	Cursor  string
}

// DeviceCounter는 ops-metrics.yaml DeviceCounter다.
type DeviceCounter struct {
	DeviceID       uint64   `json:"device_id"`
	EventsTotal    *uint64  `json:"events_total"`
	EPS            *float64 `json:"eps"`
	LastReceivedAt *string  `json:"last_received_at"`
	// ParseFailedTotal·ParsePartialTotal은 선택 항목이다(S33). 이 ingest는 늘 채운다.
	ParseFailedTotal  *uint64 `json:"parse_failed_total,omitempty"`
	ParsePartialTotal *uint64 `json:"parse_partial_total,omitempty"`
}

// UnregisteredTable은 ops-metrics.yaml UnregisteredTable이다.
type UnregisteredTable struct {
	Tracked      uint64                      `json:"tracked"`
	Limit        uint64                      `json:"limit"`
	EvictedTotal *uint64                     `json:"evicted_total"`
	Since        *string                     `json:"since"`
	Sources      []UnregisteredSourceCounter `json:"sources,omitempty"`
}

// UnregisteredSourceCounter는 ops-metrics.yaml UnregisteredSourceCounter다.
type UnregisteredSourceCounter struct {
	SourceIP       string  `json:"source_ip"`
	Hostname       *string `json:"hostname"`
	HeaderDeviceID *string `json:"header_device_id"`
	ListenerID     *string `json:"listener_id"`
	EventsTotal    uint64  `json:"events_total"`
	FirstSeen      string  `json:"first_seen"`
	LastSeen       string  `json:"last_seen"`
}

// CandidateTable은 ops-metrics.yaml CandidateTable이다.
type CandidateTable struct {
	Tracked      uint64             `json:"tracked"`
	Limit        uint64             `json:"limit"`
	EvictedTotal *uint64            `json:"evicted_total"`
	Since        *string            `json:"since"`
	Items        []CandidateCounter `json:"items,omitempty"`
}

// CandidateCounter는 ops-metrics.yaml CandidateCounter다.
type CandidateCounter struct {
	CandidateID      string  `json:"candidate_id"`
	DeviceID         uint64  `json:"device_id"`
	LogTypeID        string  `json:"log_type_id"`
	ModuleValue      *string `json:"module_value"`
	ListenerID       *string `json:"listener_id"`
	EventsTotal      uint64  `json:"events_total"`
	FirstSeen        string  `json:"first_seen"`
	LastSeen         string  `json:"last_seen"`
	QuarantinedLines *uint64 `json:"quarantined_lines"`
	QuarantinedBytes *uint64 `json:"quarantined_bytes"`
	// H13: 후보가 생길 때 첫 줄로 정한 형식·서명과 송신지. 모르면 생략한다.
	Format           *string           `json:"format,omitempty"`
	FormatConfidence *float64          `json:"format_confidence,omitempty"`
	Signature        *string           `json:"signature,omitempty"`
	Senders          []CandidateSender `json:"senders,omitempty"`
	SenderCount      *uint64           `json:"sender_count,omitempty"`
}

// CandidateSender는 ops-metrics.yaml CandidateSender다.
type CandidateSender struct {
	IP          string `json:"ip"`
	EventsTotal uint64 `json:"events_total"`
}

// QuarantineUsage는 ops-metrics.yaml QuarantineUsage다.
type QuarantineUsage struct {
	BytesUsed             *uint64 `json:"bytes_used"`
	BytesLimit            *uint64 `json:"bytes_limit"`
	RetentionSeconds      *uint64 `json:"retention_seconds"`
	Lines                 *uint64 `json:"lines"`
	Files                 *uint64 `json:"files"`
	OldestReceivedAt      *string `json:"oldest_received_at"`
	WrittenLinesTotal     *uint64 `json:"written_lines_total"`
	DeletedLinesTotal     *uint64 `json:"deleted_lines_total"`
	DeletedBytesTotal     *uint64 `json:"deleted_bytes_total"`
	DroppedTotal          *uint64 `json:"dropped_total"`
	ReprocessedLinesTotal *uint64 `json:"reprocessed_lines_total"`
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
	ModuleID          uint32   `json:"module_id"`
	Label             *string  `json:"label"`
	EventsTotal       *uint64  `json:"events_total"`
	EPS               *float64 `json:"eps"`
	ParseFailedTotal  *uint64  `json:"parse_failed_total"`
	ParsePartialTotal *uint64  `json:"parse_partial_total"`
	Origin            *string  `json:"origin"`
	LogTypeID         *string  `json:"log_type_id"`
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

// JournalStream은 ops-metrics.yaml JournalStream이다. 지운 분량·보류 칸은 S29(README §3.2 data.journal.*)다.
type JournalStream struct {
	Stream                             string        `json:"stream"`
	HeadNextOffset                     *uint64       `json:"head_next_offset"`
	EarliestOffset                     *uint64       `json:"earliest_offset"`
	Segments                           *uint64       `json:"segments"`
	SegmentsDeletedTotal               *uint64       `json:"segments_deleted_total"`
	SegmentsForceDeletedTotal          *uint64       `json:"segments_force_deleted_total"`
	SegmentsDeletedBytesTotal          *uint64       `json:"segments_deleted_bytes_total"`
	SegmentsForceDeletedBytesTotal     *uint64       `json:"segments_force_deleted_bytes_total"`
	RecordsForceDeletedUnconsumedTotal *uint64       `json:"records_force_deleted_unconsumed_total"`
	HoldBytes                          *uint64       `json:"hold_bytes"`
	HoldLimitBytes                     *uint64       `json:"hold_limit_bytes"`
	HoldReleased                       []HoldRelease `json:"hold_released"`
	BytesUsed                          *uint64       `json:"bytes_used"`
}

// HoldRelease는 ops-metrics.yaml HoldRelease(보류 해제 횟수, 소비자·이유별)다.
type HoldRelease struct {
	Consumer string `json:"consumer"`
	Reason   string `json:"reason"`
	Total    uint64 `json:"total"`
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

// IOMetrics는 ops-metrics.yaml IoMetrics 중 ingest가 아는 칸이다: 저장 소비자의 저장소 디스크 상태와 디스크 상한 삭제(ST-K5).
// 모르는 칸은 내지 않는다(명세에서 모두 선택 칸이다).
type IOMetrics struct {
	StoreDiskUsedBytes         *uint64 `json:"store_disk_used_bytes,omitempty"`
	StoreDiskTotalBytes        *uint64 `json:"store_disk_total_bytes,omitempty"`
	StoreDiskFreeBytes         *uint64 `json:"store_disk_free_bytes,omitempty"`
	RetentionDeleteActive      *bool   `json:"retention_delete_active,omitempty"`
	RetentionDeletedBytesTotal *uint64 `json:"retention_deleted_bytes_total,omitempty"`
	// StoreRollupErrorsTotal은 롤업(MV) 오류로 롤업에 빠진 INSERT 수다(H39 PA-4). 모르면 null로 낸다 — 0이면 "오류 없음"으로 읽힌다.
	StoreRollupErrorsTotal   *uint64 `json:"store_rollup_errors_total"`
	StoreRollupLastErrorView *string `json:"store_rollup_last_error_view"`
	// StoreRetentionEarlyDeletedDaysTotal은 디스크 상한이 보관 기간 안의 날을 지운 수다(FX11). 상한을 쓰지 않으면 null이다.
	StoreRetentionEarlyDeletedDaysTotal *uint64 `json:"store_retention_early_deleted_days_total"`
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

// Str은 지표 값 포인터를 만든다.
func Str(v string) *string { return &v }

// F64는 지표 값 포인터를 만든다.
func F64(v float64) *float64 { return &v }

// Bool은 지표 값 포인터를 만든다.
func Bool(v bool) *bool { return &v }
