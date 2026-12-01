// bench compare: 리포트 여러 개를 한 표로 비교한다.
//
// 같은 형식으로 여러 실행을 비교할 수 있어야 한다는 요구(docs/plan/tasks/B1.md
// §bench)를 만족시키는 부분이다.
package main

import (
	"fmt"
	"io"
	"os"
	"strconv"

	"github.com/life-coding/clips/tools/internal/report"
	"github.com/life-coding/clips/tools/internal/safepath"
)

// compareReports는 리포트 파일들을 읽어 Markdown 표로 쓴다.
//
// 형식 버전이 다른 리포트가 섞이면 오류다 — 단위나 의미가 달라진 값을 같은
// 표에 놓으면 잘못된 결론이 나온다.
func compareReports(paths []string, w io.Writer) error {
	if len(paths) < 2 {
		return fmt.Errorf("비교에는 리포트 2개 이상이 필요하다")
	}
	reports := make([]*report.Report, 0, len(paths))
	for _, p := range paths {
		rep, err := readReport(p)
		if err != nil {
			return err
		}
		reports = append(reports, rep)
	}

	rows := []struct {
		name  string
		value func(*report.Report) string
	}{
		{"모듈 구성", func(r *report.Report) string { return "`" + r.Load.Modules + "`" }},
		{"대상", func(r *report.Report) string { return r.Load.Target }},
		{"워커 수", func(r *report.Report) string { return strconv.Itoa(r.Load.Workers) }},
		{"측정 시간(s)", func(r *report.Report) string { return fmtFloat(&r.DurationSecond, 1) }},
		{"목표 EPS", func(r *report.Report) string { return fmtInt(r.Load.TargetEPS, "제한 없음") }},
		{"실제 EPS", func(r *report.Report) string { return fmtFloat(r.Load.ActualEPS, 0) }},
		{"생성 건수", func(r *report.Report) string { return strconv.FormatInt(r.Load.GeneratedEventsTotal, 10) }},
		{"이벤트당 바이트", func(r *report.Report) string { return fmtFloat(r.Load.BytesPerEvent, 1) }},
		{"전송 실패", func(r *report.Report) string { return strconv.FormatInt(r.Load.SendErrorsTotal, 10) }},
		{"수신 건수", func(r *report.Report) string {
			return sinkField(r, func(s *report.Sink) string { return strconv.FormatInt(s.FramesTotal, 10) })
		}},
		{"유실률", func(r *report.Report) string {
			return sinkField(r, func(s *report.Sink) string { return fmtRatio(s.LossRatio) })
		}},
		{"지연 p50", func(r *report.Report) string {
			return sinkField(r, func(s *report.Sink) string { return fmtMillis(s.LatencyP50Ms) })
		}},
		{"지연 p95", func(r *report.Report) string {
			return sinkField(r, func(s *report.Sink) string { return fmtMillis(s.LatencyP95Ms) })
		}},
		{"지연 p99", func(r *report.Report) string {
			return sinkField(r, func(s *report.Sink) string { return fmtMillis(s.LatencyP99Ms) })
		}},
		{"CPU 시간(s)", func(r *report.Report) string {
			return processField(r, func(p *report.Process) string { return fmtFloat(p.CPUSeconds, 2) })
		}},
		{"최대 RSS", func(r *report.Report) string {
			return processField(r, func(p *report.Process) string { return fmtInt(p.MaxRSSBytes, unknownValue) })
		}},
	}

	// 표를 줄마다 오류 검사하면 읽을 수 없다. 첫 오류만 들고 간다.
	b := report.NewErrWriter(w)
	b.Printf("# bench 비교\n\n| 항목 |")
	for _, r := range reports {
		b.Printf(" %s |", r.Scenario)
	}
	b.Printf("\n|---|")
	for range reports {
		b.Printf("---|")
	}
	b.Printf("\n")
	for _, row := range rows {
		b.Printf("| %s |", row.name)
		for _, r := range reports {
			b.Printf(" %s |", row.value(r))
		}
		b.Printf("\n")
	}
	b.Printf("\n")
	return b.Err()
}

// readReport는 리포트 파일 하나를 읽는다.
//
// 경로는 운영자가 명령줄로 준 값이다. 그래도 safepath.ValidateExistingFile로
// 보통 파일인지 확인한다 — 디렉터리나 장치 파일을 열면 읽기가 끝나지 않는다.
func readReport(path string) (*report.Report, error) {
	abs, err := safepath.ValidateExistingFile(path)
	if err != nil {
		return nil, fmt.Errorf("리포트 %s: %w", path, err)
	}
	f, err := os.Open(abs) //nolint:gosec // G304: safepath.ValidateExistingFile이 검증한 명령줄 경로다
	if err != nil {
		return nil, fmt.Errorf("리포트 %s 열기: %w", abs, err)
	}
	// 읽기 전용이라 Close 실패에 할 수 있는 일이 없다. 읽은 내용은 이미 손에 있다.
	defer func() { _ = f.Close() }() //nolint:errcheck // 읽기 경로의 Close. 위 주석 참고
	rep, err := report.ReadJSON(f)
	if err != nil {
		return nil, fmt.Errorf("리포트 %s: %w", abs, err)
	}
	return rep, nil
}

// unknownValue는 측정하지 못한 값의 표기다 (spec/openapi/common.yaml §6).
const unknownValue = "모름"

func sinkField(r *report.Report, f func(*report.Sink) string) string {
	if r.Sink == nil {
		return unknownValue
	}
	return f(r.Sink)
}

func processField(r *report.Report, f func(*report.Process) string) string {
	if r.Process == nil {
		return unknownValue
	}
	return f(r.Process)
}

func fmtInt(v *int64, fallback string) string {
	if v == nil {
		return fallback
	}
	return strconv.FormatInt(*v, 10)
}

func fmtFloat(v *float64, decimals int) string {
	if v == nil {
		return unknownValue
	}
	return strconv.FormatFloat(*v, 'f', decimals, 64)
}

func fmtRatio(v *float64) string {
	if v == nil {
		return unknownValue
	}
	return strconv.FormatFloat(*v*100, 'f', 3, 64) + "%"
}

func fmtMillis(v *float64) string {
	if v == nil {
		return unknownValue
	}
	return strconv.FormatFloat(*v, 'f', 3, 64) + "ms"
}
