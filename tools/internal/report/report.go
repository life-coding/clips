// Package report는 bench의 결과 형식이다.
//
// 기계용 JSON과 사람용 Markdown을 같은 구조에서 만든다. 여러 실행을 같은
// 형식으로 비교할 수 있어야 하므로(docs/plan/tasks/B1.md §bench) 필드 이름을
// 고정하고 SchemaVersion으로 형식 변경을 알린다.
//
// 측정하지 못한 값은 **null**이다. 0이 아니다 (spec/openapi/common.yaml §6).
package report

import (
	"encoding/json"
	"fmt"
	"io"
	"time"

	"github.com/life-coding/clips/tools/internal/send"
)

// SchemaVersion은 리포트 형식의 버전이다. 필드 추가는 올리지 않고, 이름·단위·
// 의미가 바뀌면 올린다 (ADR-0008의 추가만 허용 규칙과 같은 생각이다).
const SchemaVersion = 1

// Report는 실행 하나의 결과다.
type Report struct {
	SchemaVersion int    `json:"schema_version"`
	Scenario      string `json:"scenario"`
	Description   string `json:"description,omitempty"`
	Tool          string `json:"tool"`

	StartedAt      string  `json:"started_at"`
	FinishedAt     string  `json:"finished_at"`
	DurationSecond float64 `json:"duration_seconds"`

	Load    Load     `json:"load"`
	Sink    *Sink    `json:"sink"`
	Process *Process `json:"process"`
	Disk    Disk     `json:"disk"`
	Queries []Query  `json:"queries"`
}

// Load는 생성·전송 측 측정값이다.
type Load struct {
	Modules   string   `json:"modules"`
	Target    string   `json:"target"`
	Workers   int      `json:"workers"`
	BatchSize int      `json:"batch_size"`
	Seed      uint64   `json:"seed"`
	TargetEPS *int64   `json:"target_eps"`
	ActualEPS *float64 `json:"actual_eps"`

	GeneratedEventsTotal int64    `json:"generated_events_total"`
	GeneratedBytesTotal  int64    `json:"generated_bytes_total"`
	SendErrorsTotal      int64    `json:"send_errors_total"`
	BytesPerEvent        *float64 `json:"bytes_per_event"`

	// HTTP는 HTTP 수집 응답에서 읽은 전달 결과다 (spec/openapi/ingest.yaml IngestResult).
	// 대상이 HTTP가 아니면 null이다. 필드 추가라 SchemaVersion을 올리지 않는다.
	HTTP *send.DeliveryStats `json:"http"`
	// Stream은 TCP·TLS 전송의 느린 쓰기·재연결·잘린 프레임·끝내 못 보낸 건수다. 대상이
	// TCP·TLS가 아니면 null이다. 필드 추가라 SchemaVersion을 올리지 않는다.
	Stream *send.StreamStats `json:"stream"`
}

// Sink는 수신 측 측정값이다. bench가 logsink를 띄우지 않으면 null이다.
type Sink struct {
	FramesTotal    int64    `json:"frames_total"`
	BytesTotal     int64    `json:"bytes_total"`
	MalformedTotal int64    `json:"malformed_total"`
	RejectedTotal  int64    `json:"rejected_total"`
	AverageEPS     *float64 `json:"average_eps"`
	LostFrames     *int64   `json:"lost_frames_total"`
	LossRatio      *float64 `json:"loss_ratio"`
	LatencyP50Ms   *float64 `json:"latency_p50_ms"`
	LatencyP95Ms   *float64 `json:"latency_p95_ms"`
	LatencyP99Ms   *float64 `json:"latency_p99_ms"`
}

// Process는 bench 프로세스 자신의 자원 사용량이다.
//
// **측정 대상은 bench 자신**이다(생성기 비용). ingest나 저장소의 자원은 그
// 프로세스가 /internal/metrics로 내보내고 흐름 I가 모은다
// (spec/openapi/ops-metrics.yaml §수집 구조).
type Process struct {
	CPUSeconds     *float64 `json:"cpu_seconds"`
	MaxRSSBytes    *int64   `json:"max_rss_bytes"`
	HeapAllocBytes *int64   `json:"heap_alloc_bytes"`
	TotalAllocs    *int64   `json:"total_allocs"`
	GCPauseP99Ms   *float64 `json:"gc_pause_p99_ms"`
}

// Disk는 디스크 쓰기량이다.
//
// 프로세스 단위 디스크 쓰기량은 리눅스의 /proc/self/io에만 있고 macOS에는
// 없다. 그래서 v0는 항상 null이다. 저장소 비교(§13.2 디스크)는 흐름 I가
// 데이터 디렉터리 크기 변화로 재는 쪽이 정확하다.
type Disk struct {
	WriteBytes *int64 `json:"write_bytes"`
	Note       string `json:"note,omitempty"`
}

// Query는 쿼리 하나의 결과다. Status가 "not_implemented"면 분위수는 null이다.
type Query struct {
	ID      string   `json:"id"`
	Kind    string   `json:"kind"`
	Status  string   `json:"status"`
	Samples int      `json:"samples"`
	P50Ms   *float64 `json:"p50_ms"`
	P95Ms   *float64 `json:"p95_ms"`
	P99Ms   *float64 `json:"p99_ms"`
	Note    string   `json:"note,omitempty"`
}

// 쿼리 상태 값.
const (
	QueryNotImplemented = "not_implemented"
	QueryOK             = "ok"
	QueryFailed         = "failed"
)

// TimeLayout은 리포트의 시각 표기다. RFC 3339 UTC (spec/openapi/common.yaml §3).
const TimeLayout = "2006-01-02T15:04:05Z"

// FormatTime은 시각을 리포트 표기로 바꾼다.
func FormatTime(t time.Time) string { return t.UTC().Format(TimeLayout) }

// WriteJSON은 리포트를 JSON으로 쓴다. 들여쓰기를 두어 diff가 읽힌다.
func (r *Report) WriteJSON(w io.Writer) error {
	enc := json.NewEncoder(w)
	enc.SetIndent("", "  ")
	if err := enc.Encode(r); err != nil {
		return fmt.Errorf("리포트 JSON 쓰기: %w", err)
	}
	return nil
}

// ReadJSON은 리포트 JSON을 읽는다. 형식 버전이 다르면 오류다.
func ReadJSON(r io.Reader) (*Report, error) {
	var out Report
	if err := json.NewDecoder(r).Decode(&out); err != nil {
		return nil, fmt.Errorf("리포트 JSON 읽기: %w", err)
	}
	if out.SchemaVersion != SchemaVersion {
		return nil, fmt.Errorf("리포트 형식 버전 %d를 읽을 수 없다 (이 도구는 %d다)", out.SchemaVersion, SchemaVersion)
	}
	return &out, nil
}
