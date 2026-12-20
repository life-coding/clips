// 사람용 Markdown 리포트.
package report

import (
	"fmt"
	"io"
	"strconv"
)

// unknown은 측정하지 못한 값을 보여 줄 문자열이다. 빈 칸이나 0으로 두면
// "값이 0이다"와 구분되지 않는다 (spec/openapi/common.yaml §6).
const unknown = "모름"

// WriteMarkdown은 리포트를 Markdown으로 쓴다.
func (r *Report) WriteMarkdown(w io.Writer) error {
	b := NewErrWriter(w)

	b.Printf("# bench 리포트: %s\n\n", r.Scenario)
	if r.Description != "" {
		b.Printf("%s\n\n", r.Description)
	}
	b.Printf("| 항목 | 값 |\n|---|---|\n")
	b.Printf("| 도구 | %s |\n", r.Tool)
	b.Printf("| 시작 | %s |\n", r.StartedAt)
	b.Printf("| 끝 | %s |\n", r.FinishedAt)
	b.Printf("| 측정 시간 | %.1fs |\n", r.DurationSecond)
	b.Printf("| 리포트 형식 | v%d |\n\n", r.SchemaVersion)

	b.Printf("## 생성·전송\n\n| 항목 | 값 |\n|---|---|\n")
	b.Printf("| 모듈 구성 | `%s` |\n", r.Load.Modules)
	b.Printf("| 대상 | %s |\n", r.Load.Target)
	b.Printf("| 워커 수 | %d |\n", r.Load.Workers)
	b.Printf("| 배치 크기 | %d |\n", r.Load.BatchSize)
	b.Printf("| 시드 | %d |\n", r.Load.Seed)
	b.Printf("| 목표 EPS | %s |\n", intOr(r.Load.TargetEPS, "제한 없음"))
	b.Printf("| 실제 EPS | %s |\n", floatOr(r.Load.ActualEPS, 0))
	b.Printf("| 생성 건수 | %d |\n", r.Load.GeneratedEventsTotal)
	b.Printf("| 생성 바이트 | %d |\n", r.Load.GeneratedBytesTotal)
	b.Printf("| 이벤트당 바이트 | %s |\n", floatOr(r.Load.BytesPerEvent, 1))
	b.Printf("| 전송 실패 | %d |\n\n", r.Load.SendErrorsTotal)

	if h := r.Load.HTTP; h != nil {
		// 사유 이름은 send.Delivery가 [a-z0-9_]로 다듬은 값이라 표에 그대로 넣어도 된다.
		b.Printf("### HTTP 수집 응답 (spec/openapi/ingest.yaml)\n\n| 항목 | 값 |\n|---|---|\n")
		b.Printf("| 받음 (accepted) | %d |\n", h.Accepted)
		b.Printf("| 거절 (rejected) | %d |\n", h.Rejected)
		for _, k := range h.SortedReasons() {
			b.Printf("| 거절: `%s` | %d |\n", k, h.RejectedByReason[k])
		}
		b.Printf("| 줄 길이 초과로 보내지 않음 | %d |\n", h.OversizeDropped)
		b.Printf("| 재시도 버퍼가 넘쳐 버림 | %d |\n", h.RetryBufferDropped)
		b.Printf("| 다시 보내지 않는 응답으로 버림 | %d |\n", h.NotRetried)
		b.Printf("| 종료 시 보내지 못함 | %d |\n", h.UnsentAtClose)
		b.Printf("| 재전송 요청 | %d |\n", h.Retries)
		b.Printf("| 역압 응답 (429·503·부분 처리) | %d |\n", h.Backpressure)
		b.Printf("| 해석하지 못한 200 응답 | %d |\n\n", h.BadResponses)
	}

	b.Printf("## 수신\n\n")
	if r.Sink == nil {
		b.Printf("수신 측정을 하지 않았다(시나리오의 `sink.enabled`가 false다).\n\n")
	} else {
		b.Printf("| 항목 | 값 |\n|---|---|\n")
		b.Printf("| 수신 건수 | %d |\n", r.Sink.FramesTotal)
		b.Printf("| 수신 바이트 | %d |\n", r.Sink.BytesTotal)
		b.Printf("| 평균 EPS | %s |\n", floatOr(r.Sink.AverageEPS, 0))
		b.Printf("| 유실 건수 | %s |\n", intOr(r.Sink.LostFrames, unknown))
		b.Printf("| 유실률 | %s |\n", ratioOr(r.Sink.LossRatio))
		b.Printf("| 지연 p50 | %s |\n", msOr(r.Sink.LatencyP50Ms))
		b.Printf("| 지연 p95 | %s |\n", msOr(r.Sink.LatencyP95Ms))
		b.Printf("| 지연 p99 | %s |\n", msOr(r.Sink.LatencyP99Ms))
		b.Printf("| 프레이밍 깨짐 | %d |\n", r.Sink.MalformedTotal)
		b.Printf("| 상한 초과 거절 | %d |\n\n", r.Sink.RejectedTotal)
	}

	b.Printf("## 자원 (bench 프로세스 자신)\n\n")
	if r.Process == nil {
		b.Printf("자원 측정을 쓸 수 없는 환경이다.\n\n")
	} else {
		b.Printf("| 항목 | 값 |\n|---|---|\n")
		b.Printf("| CPU 시간 | %s |\n", floatOr(r.Process.CPUSeconds, 2))
		b.Printf("| 최대 RSS | %s |\n", intOr(r.Process.MaxRSSBytes, unknown))
		b.Printf("| 힙 사용 | %s |\n", intOr(r.Process.HeapAllocBytes, unknown))
		b.Printf("| 누적 할당 횟수 | %s |\n", intOr(r.Process.TotalAllocs, unknown))
		b.Printf("| GC 멈춤 p99 | %s |\n\n", msOr(r.Process.GCPauseP99Ms))
	}
	b.Printf("## 디스크\n\n쓰기량: %s", intOr(r.Disk.WriteBytes, unknown))
	if r.Disk.Note != "" {
		b.Printf(" (%s)", r.Disk.Note)
	}
	b.Printf("\n\n")

	b.Printf("## 쿼리 세트\n\n| ID | 유형 | 상태 | 표본 | p50 | p95 | p99 |\n|---|---|---|---|---|---|---|\n")
	for _, q := range r.Queries {
		b.Printf("| %s | %s | %s | %d | %s | %s | %s |\n",
			q.ID, q.Kind, q.Status, q.Samples, msOr(q.P50Ms), msOr(q.P95Ms), msOr(q.P99Ms))
	}
	b.Printf("\n")
	return b.Err()
}

// ErrWriter는 Fprintf 오류를 한 번만 들고 간다. 표에 줄마다 오류 검사를 두면
// 읽을 수 없다. 첫 오류 뒤로는 아무것도 쓰지 않는다.
//
// bench compare의 비교 표도 같은 모양이라 이 패키지에서 내보낸다.
// 스레드 안전하지 않다 — 표 하나를 쓰는 동안 한 goroutine이 독점한다.
type ErrWriter struct {
	w   io.Writer
	err error
}

// NewErrWriter는 w에 쓰는 ErrWriter를 만든다.
func NewErrWriter(w io.Writer) *ErrWriter { return &ErrWriter{w: w} }

// Printf는 한 조각을 쓴다. 앞서 오류가 났으면 아무것도 하지 않는다.
func (e *ErrWriter) Printf(format string, args ...any) {
	if e.err != nil {
		return
	}
	if _, err := fmt.Fprintf(e.w, format, args...); err != nil {
		e.err = fmt.Errorf("리포트 쓰기: %w", err)
	}
}

// Err는 처음 만난 쓰기 오류다. 없으면 nil이다.
func (e *ErrWriter) Err() error { return e.err }

func intOr(v *int64, fallback string) string {
	if v == nil {
		return fallback
	}
	return strconv.FormatInt(*v, 10)
}

func floatOr(v *float64, decimals int) string {
	if v == nil {
		return unknown
	}
	return strconv.FormatFloat(*v, 'f', decimals, 64)
}

func ratioOr(v *float64) string {
	if v == nil {
		return unknown
	}
	return strconv.FormatFloat(*v*100, 'f', 3, 64) + "%"
}

func msOr(v *float64) string {
	if v == nil {
		return unknown
	}
	return strconv.FormatFloat(*v, 'f', 3, 64) + "ms"
}
