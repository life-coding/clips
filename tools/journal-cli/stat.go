// `journal-cli stat` — 스트림별 유입량과 소비자 지연(lag).
// 지표 이름은 journal 패키지의 Metric* 상수와 같다 (미결정 S4의 결정).
package main

import (
	"flag"
	"io"

	journal "github.com/life-coding/clips/journal/go"
)

func cmdStat(args []string, stdout, stderr io.Writer) error {
	fs := flag.NewFlagSet("stat", flag.ContinueOnError)
	var sf streamFlags
	sf.register(fs)
	if err := parse(fs, args, stderr); err != nil {
		return err
	}
	cfg, err := sf.config(stderr)
	if err != nil {
		return err
	}

	stats, lags, err := journal.Stat(cfg)
	if err != nil {
		return err
	}

	out := newPrinter(stdout)
	out.printf("스트림 %s\n", stats.Stream)
	out.printf("  %-34s %d\n", journal.MetricHeadNextOffset, stats.HeadNextOffset)
	out.printf("  %-34s %d\n", journal.MetricEarliestOffset, stats.EarliestOffset)
	out.printf("  %-34s %d\n", journal.MetricSegments, stats.Segments)
	out.printf("  %-34s %d (%s)\n", journal.MetricBytesUsed, stats.BytesUsed, humanBytes(stats.BytesUsed))
	out.printf("  보유 레코드                         %d건 (earliest..head)\n",
		stats.HeadNextOffset-stats.EarliestOffset)

	out.printf("\n저장 위치\n")
	out.printf("  %-34s %s\n", journal.MetricTmpfsUsedBytes, humanBytes(stats.PrimaryUsedBytes))
	if stats.PrimaryCapacityBytes > 0 {
		ratio := float64(stats.PrimaryUsedBytes) / float64(stats.PrimaryCapacityBytes)
		out.printf("  %-34s %.3f (한도 %s)\n",
			journal.MetricTmpfsUsedRatio, ratio, humanBytes(stats.PrimaryCapacityBytes))
	}
	out.printf("  %-34s %s\n", journal.MetricDiskUsedBytes, humanBytes(stats.SpillUsedBytes))
	out.printf("  %-34s %d\n", journal.MetricSpillActive, stats.SpillSegments)

	out.printf("\n소비자 지연 (%s, %s)\n",
		journal.MetricConsumerLagRecords, journal.MetricConsumerLagSeconds)
	if len(lags) == 0 {
		out.printf("  (소비자 offset 파일이 없다)\n")
		return out.flush()
	}
	out.printf("  %-24s %-6s %14s %12s %12s %s\n",
		"소비자", "필수", "COMMITTED_NEXT", "LAG(건)", "LAG(초)", "상태")
	for _, lag := range lags {
		required := "no"
		if lag.Required {
			required = "yes"
		}
		status := "ok"
		if lag.OutOfRange {
			status = "범위 초과(유실)"
		}
		out.printf("  %-24s %-6s %14d %12d %12s %s\n",
			lag.Consumer, required, lag.CommittedNextOffset, lag.LagRecords,
			formatLagSeconds(lag.LagSeconds), status)
	}
	return out.flush()
}
