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
		f, err := os.Open(p)
		if err != nil {
			return fmt.Errorf("리포트 %s 열기: %w", p, err)
		}
		rep, err := report.ReadJSON(f)
		_ = f.Close()
		if err != nil {
			return fmt.Errorf("리포트 %s: %w", p, err)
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

	if _, err := fmt.Fprintf(w, "# bench 비교\n\n| 항목 |"); err != nil {
		return fmt.Errorf("비교 표 쓰기: %w", err)
	}
	for _, r := range reports {
		fmt.Fprintf(w, " %s |", r.Scenario)
	}
	fmt.Fprintf(w, "\n|---|")
	for range reports {
		fmt.Fprintf(w, "---|")
	}
	fmt.Fprintln(w)
	for _, row := range rows {
		fmt.Fprintf(w, "| %s |", row.name)
		for _, r := range reports {
			fmt.Fprintf(w, " %s |", row.value(r))
		}
		fmt.Fprintln(w)
	}
	if _, err := fmt.Fprintln(w); err != nil {
		return fmt.Errorf("비교 표 쓰기: %w", err)
	}
	return nil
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
