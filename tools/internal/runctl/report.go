package runctl

import (
	"fmt"
	"io"
	"strings"
	"time"

	"github.com/life-coding/clips/tools/internal/report"
)

// Report는 실행 기록을 bench 리포트 형식(internal/report, 같은 schema_version)으로 바꾼다.
// 그래서 `bench compare`로 두 실행을 비교할 수 있다. 단계·대상·대조 같은 B3 고유 정보는
// Markdown에만 더한다(리포트 JSON에 필드를 더하면 bench의 비교 규칙을 바꿔야 한다).
func Report(rec *RunRecord) *report.Report {
	r := &report.Report{
		SchemaVersion: report.SchemaVersion,
		Tool:          "loggen " + rec.ToolVersion,
		StartedAt:     rec.Summary.StartedAt,
		Queries:       []report.Query{},
		Disk:          report.Disk{Note: "loggen 실행 기록에는 디스크 측정이 없다"},
	}
	if rec.Scenario != nil {
		r.Scenario, r.Description = rec.Scenario.Name, rec.Scenario.Description
	}
	if rec.Summary.EndedAt != nil {
		r.FinishedAt = *rec.Summary.EndedAt
		if a, err1 := time.Parse(time.RFC3339, r.StartedAt); err1 == nil {
			if b, err2 := time.Parse(time.RFC3339, r.FinishedAt); err2 == nil {
				r.DurationSecond = b.Sub(a).Seconds()
			}
		}
	}
	var mods, targets []string
	for _, m := range rec.Modules {
		mods = append(mods, fmt.Sprintf("%s=%d", m.Template, deref(m.SentEvents)))
	}
	workers, batch := 0, 0
	if rec.Scenario != nil {
		for _, t := range rec.Scenario.Targets {
			if t.Def != nil {
				targets = append(targets, fmt.Sprintf("%s://%s:%d", t.Def.Protocol, t.Def.Host, t.Def.Port))
				workers += maxInt(t.Def.Workers, 1)
			}
		}
		if rec.Scenario.Options != nil {
			batch = rec.Scenario.Options.BatchSize
		}
	}
	r.Load = report.Load{
		Modules: strings.Join(mods, ","), Target: strings.Join(targets, ","), Workers: workers, BatchSize: batch, Seed: rec.Seed,
		GeneratedEventsTotal: deref(rec.Totals.SentEvents), GeneratedBytesTotal: deref(rec.Totals.SentBytes),
		SendErrorsTotal: deref(rec.Totals.SendErrors), ActualEPS: rec.Summary.AvgEPS,
	}
	if n := deref(rec.Totals.SentEvents); n > 0 {
		v := float64(deref(rec.Totals.SentBytes)) / float64(n)
		r.Load.BytesPerEvent = &v
	}
	return r
}

// WriteMarkdown은 bench Markdown 리포트 뒤에 단계별 결과·대상·모듈·저장 건수 대조를 더한다.
func WriteMarkdown(w io.Writer, rec *RunRecord) error {
	if err := Report(rec).WriteMarkdown(w); err != nil {
		return err
	}
	ew := report.NewErrWriter(w)
	ew.Printf("\n## 실행 (loggen)\n\n| 항목 | 값 |\n|---|---|\n")
	ew.Printf("| 실행 ID | %s |\n| 상태 | %s |\n| seed | %d |\n", rec.Summary.RunID, rec.Summary.State, rec.Seed)
	if rec.Error != nil {
		ew.Printf("| 오류 | %s |\n", mdCell(*rec.Error))
	}
	if len(rec.Steps) > 0 {
		ew.Printf("\n### 단계별 결과\n\n| 단계 | 목표 EPS | 시간(초) | 평균 EPS | 최저 EPS | 보낸 수 | 오류 | 재연결 |\n|---|---|---|---|---|---|---|---|\n")
		for _, s := range rec.Steps {
			label := fmt.Sprint(s.Index + 1)
			if s.Label != nil {
				label += " " + mdCell(*s.Label)
			}
			ew.Printf("| %s | %d | %d | %s | %s | %d | %d | %d |\n", label, s.EPS, s.DurationSeconds,
				fnum(s.AvgEPS), fnum(s.MinEPS), deref(s.SentEvents), deref(s.SendErrors), deref(s.Reconnects))
		}
	}
	if len(rec.Targets) > 0 {
		ew.Printf("\n### 대상\n\n| 대상 | 프로토콜 | 주소 | 보낸 수 | 오류 | 재연결 | 재시도 버퍼 버림 |\n|---|---|---|---|---|---|---|\n")
		for _, t := range rec.Targets {
			ew.Printf("| %s | %s | %s | %d | %d | %s | %s |\n", mdCell(t.Name), t.Protocol, t.Address,
				deref(t.SentEvents), deref(t.SendErrors), inum(t.Reconnects), inum(t.RetryBufferDropped))
		}
	}
	if len(rec.Modules) > 0 {
		ew.Printf("\n### 템플릿별 보낸 수\n\n| 템플릿 | module_id | 보낸 수 |\n|---|---|---|\n")
		for _, m := range rec.Modules {
			ew.Printf("| %s | %s | %d |\n", mdCell(m.Template), inum(m.ModuleID), deref(m.SentEvents))
		}
	}
	if s := rec.Stored; s != nil {
		ew.Printf("\n### 저장 건수 대조\n\n| 항목 | 값 |\n|---|---|\n| 판정 | **%s** |\n| 보낸 수 | %d |\n| 저장 수 | %s |\n| 유실률 | %s |\n| 구간 | %s %s ~ %s |\n",
			s.Verdict, s.Sent, inum(s.Stored), ratio(s.LossRatio), s.TimeRange.Field, s.TimeRange.From, s.TimeRange.To)
		if s.UnverifiableReason != nil {
			ew.Printf("| 셀 수 없는 이유 | %s |\n", *s.UnverifiableReason)
		}
		for _, n := range s.Notes {
			ew.Printf("\n- %s", mdCell(n))
		}
		ew.Printf("\n")
	}
	return ew.Err()
}

// mdCell은 표 칸을 깨는 글자(|, 줄바꿈)를 바꾼다. 값은 사용자 입력일 수 있다.
func mdCell(s string) string {
	return strings.NewReplacer("|", "\\|", "\n", " ", "\r", " ").Replace(s)
}

func fnum(p *float64) string {
	if p == nil {
		return "–"
	}
	return fmt.Sprintf("%.0f", *p)
}

func inum(p *int64) string {
	if p == nil {
		return "–"
	}
	return fmt.Sprint(*p)
}

func ratio(p *float64) string {
	if p == nil {
		return "–"
	}
	return fmt.Sprintf("%.4f%%", *p*100)
}
