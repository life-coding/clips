// 지표 이름 상수와 StreamWriter의 지표 값.
// 기준: spec/openapi/README.md §3.2 (data.journal.* 등록부) ·
//
//	spec/openapi/ops-metrics.yaml (JournalStream, ConsumerLag) · ADR-0008
//
// **미결정 S4(소비자 lag 메트릭 이름)를 여기서 결정한다** (streams.md §5).
// 결정: spec/openapi/README.md §3.2가 제안한 이름을 그대로 확정한다.
//
//	data.journal.consumer.lag_records   <- consumers[].lag_records
//	data.journal.consumer.lag_seconds   <- consumers[].lag_seconds
//	라벨: stream, consumer
//
// 그 이름을 고른 이유:
//   - JSON 필드 이름(lag_records, lag_seconds)은 ops-metrics.yaml에서 **이미
//     확정**이다. 지표 이름을 다르게 지으면 같은 값에 이름이 둘 생긴다.
//   - 등록부의 다른 항목이 <도메인>.<주체>.<측정값> 꼴이다
//     (data.journal.segments.deleted_total, data.journal.spill.events_total).
//     consumer.lag_records가 그 꼴에 맞는다.
//   - "레코드 수와 시간 둘 다" 주는 것이 F4 §3-1의 요구다. 이름을 둘로 나눠
//     두면 둘 중 하나만 수집하는 구현이 생기지 않는다.
//   - 소비자 이름은 값 공간이 열려 있다(forward-<대상>). 지표 **이름**에 넣지
//     않고 라벨로 두어야 지표 이름이 무한히 늘지 않는다 (ADR-0009: 종류별
//     지표 이름을 만들지 않고 라벨 차원으로 나타낸다).
//
// spec/openapi/README.md §3.2의 "아직 확정이 아니다" 주석은 이 결정으로 해소된다.
// 표의 이름을 고칠 필요가 없다.
package journal

import "maps"

// data.journal.* 지표 이름. 등록부(spec/openapi/README.md §3.2)와 글자까지 같다.
// 여기서 상수로 두는 이유: 이름을 코드 여기저기에 문자열로 흘리지 않고 한 곳에
// 모아, 등록부와 어긋나면 한 곳만 고치면 되게 한다.
const (
	// 스트림 상태. 라벨: stream
	MetricHeadNextOffset       = "data.journal.head.next_offset"
	MetricEarliestOffset       = "data.journal.earliest.offset"
	MetricSegments             = "data.journal.segments"
	MetricSegmentsDeletedTotal = "data.journal.segments.deleted_total"
	MetricSegmentsForceDeleted = "data.journal.segments.force_deleted_total"
	MetricBytesUsed            = "data.journal.bytes_used"

	// 소비자 적체. 라벨: stream, consumer — 미결정 S4의 결정이다.
	MetricConsumerLagRecords = "data.journal.consumer.lag_records"
	MetricConsumerLagSeconds = "data.journal.consumer.lag_seconds"

	// 저장 위치와 spill. 라벨 없음
	MetricTmpfsUsedBytes   = "data.journal.tmpfs.used_bytes"
	MetricTmpfsUsedRatio   = "data.journal.tmpfs.used_ratio"
	MetricSpillActive      = "data.journal.spill.active"
	MetricSpillEventsTotal = "data.journal.spill.events_total"
	MetricSpillBytesTotal  = "data.journal.spill.bytes_total"
	MetricDiskUsedBytes    = "data.journal.disk.used_bytes"

	// 지운 분량과 보류. 라벨: stream (hold.released_total은 stream, consumer, reason).
	// streams.md §5.1 S4(C9)가 정한 이름이다. 지표 등록부(spec/openapi/README.md §3.2) 반영은 별도 spec 변경이다.
	MetricSegmentsDeletedBytesTotal      = "data.journal.segments.deleted_bytes_total"
	MetricSegmentsForceDeletedBytesTotal = "data.journal.segments.force_deleted_bytes_total"
	MetricRecordsForceDeletedUnconsumed  = "data.journal.records.force_deleted_unconsumed_total"
	MetricHoldBytes                      = "data.journal.hold.bytes"
	MetricHoldLimitBytes                 = "data.journal.hold.limit_bytes"
	MetricHoldReleasedTotal              = "data.journal.hold.released_total"
)

// WriterMetrics는 writer가 아는 지표 값이다.
//
// 필드 이름은 ops-metrics.yaml의 JSON 필드와 맞추고, 위의 지표 이름 상수가
// 그 대응을 적어 둔다. 지표를 어떻게 내보낼지(/internal/metrics JSON)는 ingest가
// 정하므로 여기서는 값만 준다 — journal 패키지가 HTTP를 알 필요가 없다.
type WriterMetrics struct {
	Stream string

	// HeadNextOffset은 지속되어 공개된 다음 레코드 offset이다.
	HeadNextOffset uint64
	// NextOffset은 부여 예정 offset이다. HeadNextOffset과의 차이가
	// 아직 commit되지 않은 레코드 수다.
	NextOffset uint64

	AppendedRecordsTotal uint64
	// AppendedBytesTotal은 압축 **전** 바이트다. CompressedBytesTotal과의 비가
	// 압축률이다(docs/architecture.md §4.3의 예상 4~6배를 확인하는 값).
	AppendedBytesTotal   uint64
	CompressedBytesTotal uint64

	SegmentsDeletedTotal      uint64
	SegmentsForceDeletedTotal uint64
	SpillEventsTotal          uint64
	SpillBytesTotal           uint64

	// 지운 분량(G2). ForceDeletedUnconsumedRecordsTotal은 필수 소비자(store 등)가 지나가지 않은 채 강제 삭제한 레코드
	// 수다 — 0이 아니면 **저장되지 않은 로그를 잃었다**(경고).
	SegmentsDeletedBytesTotal          uint64
	SegmentsForceDeletedBytesTotal     uint64
	ForceDeletedUnconsumedRecordsTotal uint64

	// HoldBytes·HoldLimitBytes는 마지막 보관 때 보류 소비자 때문에만 남은 바이트와 그 한도다. HoldLimitBytes가 0이면
	// 크기 한도를 모른다(시간 한도만 쓴다). HoldReleasedTotal은 보류 해제 횟수(소비자·이유별)다. 복사본이다.
	HoldBytes         int64
	HoldLimitBytes    int64
	HoldReleasedTotal map[HoldReleaseKey]uint64
}

// HoldReleaseKey는 보류 해제 지표의 라벨이다. Reason은 hold_max_age·hold_max_bytes·forced다(streams.md §3.4).
type HoldReleaseKey = holdReleaseKey

// HoldRatio는 보류 바이트의 한도 사용률이다(forwarding ops-metrics hold_ratio). 한도를 모르면 (0, false)다.
func (m WriterMetrics) HoldRatio() (float64, bool) {
	if m.HoldLimitBytes <= 0 {
		return 0, false
	}
	return float64(m.HoldBytes) / float64(m.HoldLimitBytes), true
}

// CompressionRatio는 압축 전/후 비율이다. 압축한 블록이 없으면 0이다.
func (m WriterMetrics) CompressionRatio() float64 {
	if m.CompressedBytesTotal == 0 {
		return 0
	}
	return float64(m.AppendedBytesTotal) / float64(m.CompressedBytesTotal)
}

// Metrics는 지금까지의 지표 값을 돌려준다.
// 여러 고루틴에서 동시에 불러도 안전하다(writer의 잠금을 쓴다).
func (w *StreamWriter) Metrics() WriterMetrics {
	w.mu.Lock()
	defer w.mu.Unlock()
	return WriterMetrics{
		Stream:                    w.cfg.Stream,
		HeadNextOffset:            w.head.NextOffset,
		NextOffset:                w.nextOffset,
		AppendedRecordsTotal:      w.stats.appendedRecords,
		AppendedBytesTotal:        w.stats.appendedBytes,
		CompressedBytesTotal:      w.stats.compressedBytes,
		SegmentsDeletedTotal:      w.stats.segmentsDeleted,
		SegmentsForceDeletedTotal: w.stats.segmentsForceDeleted,
		SpillEventsTotal:          w.stats.spillEvents,
		SpillBytesTotal:           w.stats.spillBytes,

		SegmentsDeletedBytesTotal:          w.stats.deletedBytes,
		SegmentsForceDeletedBytesTotal:     w.stats.forceDeletedBytes,
		ForceDeletedUnconsumedRecordsTotal: w.stats.forceDeletedUnconsumedRecords,
		HoldBytes:                          w.stats.holdBytes,
		HoldLimitBytes:                     w.stats.holdLimitBytes,
		HoldReleasedTotal:                  maps.Clone(w.stats.holdReleased),
	}
}
