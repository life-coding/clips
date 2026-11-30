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
	b := &errWriter{w: w}

	b.printf("# bench 리포트: %s\n\n", r.Scenario)
	if r.Description != "" {
		b.printf("%s\n\n", r.Description)
	}
	b.printf("| 항목 | 값 |\n|---|---|\n")
	b.printf("| 도구 | %s |\n", r.Tool)
	b.printf("| 시작 | %s |\n", r.StartedAt)
	b.printf("| 끝 | %s |\n", r.FinishedAt)
	b.printf("| 측정 시간 | %.1fs |\n", r.DurationSecond)
	b.printf("| 리포트 형식 | v%d |\n\n", r.SchemaVersion)

	b.printf("## 생성·전송\n\n| 항목 | 값 |\n|---|---|\n")
	b.printf("| 모듈 구성 | `%s` |\n", r.Load.Modules)
	b.printf("| 대상 | %s |\n", r.Load.Target)
	b.printf("| 워커 수 | %d |\n", r.Load.Workers)
	b.printf("| 배치 크기 | %d |\n", r.Load.BatchSize)
	b.printf("| 시드 | %d |\n", r.Load.Seed)
	b.printf("| 목표 EPS | %s |\n", intOr(r.Load.TargetEPS, "제한 없음"))
	b.printf("| 실제 EPS | %s |\n", floatOr(r.Load.ActualEPS, 0))
	b.printf("| 생성 건수 | %d |\n", r.Load.GeneratedEventsTotal)
	b.printf("| 생성 바이트 | %d |\n", r.Load.GeneratedBytesTotal)
	b.printf("| 이벤트당 바이트 | %s |\n", floatOr(r.Load.BytesPerEvent, 1))
	b.printf("| 전송 실패 | %d |\n\n", r.Load.SendErrorsTotal)

	b.printf("## 수신\n\n")
	if r.Sink == nil {
		b.printf("수신 측정을 하지 않았다(시나리오의 `sink.enabled`가 false다).\n\n")
	} else {
		b.printf("| 항목 | 값 |\n|---|---|\n")
		b.printf("| 수신 건수 | %d |\n", r.Sink.FramesTotal)
		b.printf("| 수신 바이트 | %d |\n", r.Sink.BytesTotal)
		b.printf("| 평균 EPS | %s |\n", floatOr(r.Sink.AverageEPS, 0))
		b.printf("| 유실 건수 | %s |\n", intOr(r.Sink.LostFrames, unknown))
		b.printf("| 유실률 | %s |\n", ratioOr(r.Sink.LossRatio))
		b.printf("| 지연 p50 | %s |\n", msOr(r.Sink.LatencyP50Ms))
		b.printf("| 지연 p95 | %s |\n", msOr(r.Sink.LatencyP95Ms))
		b.printf("| 지연 p99 | %s |\n", msOr(r.Sink.LatencyP99Ms))
		b.printf("| 프레이밍 깨짐 | %d |\n", r.Sink.MalformedTotal)
		b.printf("| 상한 초과 거절 | %d |\n\n", r.Sink.RejectedTotal)
	}

	b.printf("## 자원 (bench 프로세스 자신)\n\n")
	if r.Process == nil {
		b.printf("자원 측정을 쓸 수 없는 환경이다.\n\n")
	} else {
		b.printf("| 항목 | 값 |\n|---|---|\n")
		b.printf("| CPU 시간 | %s |\n", floatOr(r.Process.CPUSeconds, 2))
		b.printf("| 최대 RSS | %s |\n", intOr(r.Process.MaxRSSBytes, unknown))
		b.printf("| 힙 사용 | %s |\n", intOr(r.Process.HeapAllocBytes, unknown))
		b.printf("| 누적 할당 횟수 | %s |\n", intOr(r.Process.TotalAllocs, unknown))
		b.printf("| GC 멈춤 p99 | %s |\n\n", msOr(r.Process.GCPauseP99Ms))
	}
	b.printf("## 디스크\n\n쓰기량: %s", intOr(r.Disk.WriteBytes, unknown))
	if r.Disk.Note != "" {
		b.printf(" (%s)", r.Disk.Note)
	}
	b.printf("\n\n")

	b.printf("## 쿼리 세트\n\n| ID | 유형 | 상태 | 표본 | p50 | p95 | p99 |\n|---|---|---|---|---|---|---|\n")
	for _, q := range r.Queries {
		b.printf("| %s | %s | %s | %d | %s | %s | %s |\n",
			q.ID, q.Kind, q.Status, q.Samples, msOr(q.P50Ms), msOr(q.P95Ms), msOr(q.P99Ms))
	}
	b.printf("\n")
	return b.err
}

// errWriter는 Fprintf 오류를 한 번만 들고 간다. 표에 줄마다 오류 검사를 두면
// 읽을 수 없다.
type errWriter struct {
	w   io.Writer
	err error
}

func (e *errWriter) printf(format string, args ...any) {
	if e.err != nil {
		return
	}
	if _, err := fmt.Fprintf(e.w, format, args...); err != nil {
		e.err = fmt.Errorf("Markdown 리포트 쓰기: %w", err)
	}
}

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
