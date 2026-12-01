// `journal-cli offset` — 소비자 offset 조회와 조정.
// 기준: spec/journal/segment-format.md §9 · spec/journal/streams.md §3.3
//
// 조정은 이 도구의 **유일한 쓰기**다. 강제 삭제로 추월당한 소비자나 재처리가
// 필요한 소비자를 운영자가 되돌리는 경로이고, journal 패키지가 자동으로
// 건너뛰지 않는 이유가 바로 이것이다 (streams.md §3.2).
package main

import (
	"flag"
	"fmt"
	"io"

	journal "github.com/life-coding/clips/journal/go"
)

func cmdOffset(args []string, stdout, stderr io.Writer) error {
	fs := flag.NewFlagSet("offset", flag.ContinueOnError)
	var sf streamFlags
	sf.register(fs)
	consumer := fs.String("consumer", "", "소비자 이름. 조정할 때는 필수")
	toEarliest := fs.Bool("to-earliest", false, "현존하는 가장 오래된 레코드로 되돌린다")
	toLatest := fs.Bool("to-latest", false, "head(아직 없는 다음 레코드)로 옮긴다")
	toTime := fs.String("to-time", "", "이 시각 이후 첫 레코드로 되돌린다")
	toOffset := fs.Int64("to-offset", -1, "이 offset으로 맞춘다")
	if err := parse(fs, args, stderr); err != nil {
		return err
	}
	cfg, err := sf.config(stderr)
	if err != nil {
		return err
	}

	moves := 0
	for _, requested := range []bool{*toEarliest, *toLatest, *toTime != "", *toOffset >= 0} {
		if requested {
			moves++
		}
	}
	if moves > 1 {
		return usagef("-to-earliest, -to-latest, -to-time, -to-offset 중 하나만 준다")
	}
	if moves == 0 {
		return showOffsets(cfg, *consumer, stdout)
	}
	if *consumer == "" {
		return usagef("-consumer가 필요하다. 어떤 소비자를 옮길지 지정해야 한다")
	}

	target, err := resolveTargetOffset(cfg, *toEarliest, *toLatest, *toTime, *toOffset)
	if err != nil {
		return err
	}

	before, found, err := journal.ReadConsumerOffset(cfg, *consumer)
	if err != nil {
		return err
	}
	if err := journal.SetConsumerOffset(cfg, *consumer, target); err != nil {
		return err
	}

	out := newPrinter(stdout)
	if found {
		out.printf("소비자 %s: %d -> %d\n", *consumer, before.CommittedNextOffset, target)
	} else {
		// offset 파일이 없었다. 새 소비자의 시작 위치를 미리 박는 경로다.
		out.printf("소비자 %s: offset 파일이 없었다. %d로 만들었다\n", *consumer, target)
	}
	out.printf("\n이 소비자가 돌고 있으면 **다시 시작해야** 새 위치가 적용된다.\n")
	out.printf("reader는 열 때 offset을 읽고, 자기 위치를 들고 있기 때문이다.\n")
	return out.flush()
}

// resolveTargetOffset은 -to-* 플래그를 실제 offset으로 바꾼다.
func resolveTargetOffset(cfg journal.Config, toEarliest, toLatest bool, toTime string, toOffset int64) (uint64, error) {
	switch {
	case toEarliest:
		return journal.EarliestOffset(cfg)
	case toLatest:
		return journal.LatestOffset(cfg)
	case toTime != "":
		timeUS, err := parseTimeUS(toTime)
		if err != nil {
			return 0, usagef("-to-time: %v", err)
		}
		// 시간 탐색은 블록 단위이므로 요청한 시각보다 **이른** 레코드가 몇 건
		// 섞여 들어올 수 있다 (segment-format.md §5.1). 최소 1회 전달이므로
		// 넉넉한 쪽으로 틀리는 것이 맞다 — 놓치는 것보다 겹치는 것이 낫다.
		return journal.ResolveOffsetForTime(cfg, timeUS)
	case toOffset >= 0:
		return uint64(toOffset), nil
	default:
		return 0, usagef("옮길 위치를 주지 않았다")
	}
}

// showOffsets는 소비자 offset을 보여준다. consumer가 비면 전부 보여준다.
func showOffsets(cfg journal.Config, consumer string, stdout io.Writer) error {
	stats, lags, err := journal.Stat(cfg)
	if err != nil {
		return err
	}

	out := newPrinter(stdout)
	out.printf("스트림 %s: earliest=%d head=%d\n\n", stats.Stream, stats.EarliestOffset, stats.HeadNextOffset)
	out.printf("%-24s %-6s %14s %12s %-28s %s\n",
		"소비자", "필수", "COMMITTED_NEXT", "LAG(건)", "LAST_EVENT_TIME", "상태")

	shown := 0
	for _, lag := range lags {
		if consumer != "" && lag.Consumer != consumer {
			continue
		}
		shown++
		required := "no"
		if lag.Required {
			required = "yes"
		}
		status := "ok"
		if lag.OutOfRange {
			// 강제 삭제가 이 소비자를 추월했다. 유실이 있었다는 뜻이다.
			status = "범위 초과(유실). --to-earliest 또는 --to-time으로 되돌린다"
		}
		out.printf("%-24s %-6s %14d %12d %-28s %s\n",
			lag.Consumer, required, lag.CommittedNextOffset, lag.LagRecords,
			formatLagSeconds(lag.LagSeconds), status)
	}
	if shown == 0 {
		if consumer != "" {
			out.printf("(소비자 %s의 offset 파일이 없다. 아직 한 번도 커밋하지 않았다)\n", consumer)
		} else {
			out.printf("(소비자 offset 파일이 없다)\n")
		}
	}
	return out.flush()
}

// formatLagSeconds는 시간 지연을 보여준다.
// nil은 "알 수 없음"이다 — last_event_time_us가 0이면 계산할 수 없다
// (segment-format.md §9: 모르면 0).
func formatLagSeconds(seconds *float64) string {
	if seconds == nil {
		return "-"
	}
	return fmt.Sprintf("%.1f초 지연", *seconds)
}
