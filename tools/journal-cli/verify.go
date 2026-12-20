// `journal-cli verify` — 블록·레코드 CRC 검사와 꼬리 손상 보고.
// 기준: spec/journal/segment-format.md §6 복구 규칙
package main

import (
	"flag"
	"fmt"
	"io"

	journal "github.com/life-coding/clips/journal/go"
)

func cmdVerify(args []string, stdout, stderr io.Writer) error {
	fs := flag.NewFlagSet("verify", flag.ContinueOnError)
	var sf streamFlags
	sf.register(fs)
	if err := parse(fs, args, stderr); err != nil {
		return err
	}
	cfg, err := sf.config(stderr)
	if err != nil {
		return err
	}

	report, err := journal.Verify(cfg)
	if err != nil {
		return err
	}

	out := newPrinter(stdout)
	out.printf("%-20s %-8s %-6s %7s %10s %12s %s\n",
		"BASE_OFFSET", "위치", "SEALED", "블록", "레코드", "VALID_END", "끝난 이유")
	for _, seg := range report.Segments {
		sealed := "no"
		if seg.Sealed {
			sealed = "yes"
		}
		out.printf("%-20d %-8s %-6s %7d %10d %12d %s\n",
			seg.BaseOffset, seg.Location, sealed, seg.Blocks, seg.Records,
			seg.ValidEnd, seg.EndReason)
		if seg.Corrupt {
			// 꼬리 손상은 "조용히 잘라냈다"로 끝나면 안 된다. 무엇을 얼마나
			// 버렸는지 보여야 운영자가 아카이브에서 메울 구간을 안다.
			out.printf("  손상: %s (파일 위치 %d)\n",
				escapeText([]byte(seg.CorruptReason), maxTextRunes), seg.CorruptPos)
			out.printf("  버린 양: 최소 레코드 %d건, %s\n",
				seg.DiscardedRecordsAtLeast, humanBytes(seg.DiscardedBytes))
		}
	}

	if report.OK {
		out.printf("\n정상. 세그먼트 %d개\n", len(report.Segments))
		return out.flush()
	}
	out.printf("\n손상을 찾았다. 세그먼트 %d개 중 문제 있는 것이 있다.\n", len(report.Segments))
	out.printf("writer가 다음 시작에서 잘린 꼬리를 잘라내고 이어 쓴다 (segment-format.md §6).\n")
	if err := out.flush(); err != nil {
		return err
	}
	// 종료 코드로도 알린다. 모니터링이 출력을 파싱하지 않아도 되게 한다.
	return fmt.Errorf("verify: 손상된 세그먼트가 있다")
}
