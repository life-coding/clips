// `journal-cli ls` — 세그먼트 목록, 크기, 시간 범위, 위치(tmpfs/디스크).
// 작업 문서: docs/plan/tasks/C1.md §3
package main

import (
	"flag"
	"io"

	journal "github.com/life-coding/clips/journal/go"
)

func cmdLs(args []string, stdout, stderr io.Writer) error {
	fs := flag.NewFlagSet("ls", flag.ContinueOnError)
	var sf streamFlags
	sf.register(fs)
	paths := fs.Bool("paths", false, "파일 경로를 함께 보여준다")
	if err := parse(fs, args, stderr); err != nil {
		return err
	}
	cfg, err := sf.config(stderr)
	if err != nil {
		return err
	}

	segments, err := journal.ListSegments(cfg)
	if err != nil {
		return err
	}

	out := newPrinter(stdout)
	if len(segments) == 0 {
		out.printf("세그먼트가 없다 (stream=%s, root=%s)\n", cfg.Stream, cfg.Root)
		return out.flush()
	}

	out.printf("%-20s %-8s %-6s %9s %9s %7s %-6s %-28s %-28s\n",
		"BASE_OFFSET", "위치", "SEALED", "데이터", "파일", "블록", "압축", "MIN_EVENT_TIME", "MAX_EVENT_TIME")
	for _, seg := range segments {
		sealed := "no"
		if seg.Sealed {
			sealed = "yes"
		}
		out.printf("%-20d %-8s %-6s %9s %9s %7d %-6s %-28s %-28s\n",
			seg.BaseOffset, seg.Location, sealed,
			humanBytes(seg.DataBytes), humanBytes(seg.FileBytes),
			seg.Blocks, seg.Compression,
			formatTimeUS(seg.MinEventTimeUS), formatTimeUS(seg.MaxEventTimeUS))
		if seg.IndexEntries != int(seg.Blocks) {
			// .idx는 파생 파일이고 뒤처지는 것이 허용된다 (segment-format.md §5).
			// 그래도 운영자에게는 알린다. 시간 기준 탐색의 정확도가 떨어진다.
			out.printf("  색인이 뒤처져 있다: .idx 항목 %d개 < 블록 %d개. 시간 탐색이 넓게 잡힌다\n",
				seg.IndexEntries, seg.Blocks)
		}
		if seg.Note != "" {
			// Note는 꼬리를 못 읽는 등의 사정이다. 조용히 빠뜨리지 않는다.
			out.printf("  주의: %s\n", escapeText([]byte(seg.Note), maxTextRunes))
		}
		if *paths {
			out.printf("  %s\n", seg.Path)
		}
	}
	out.printf("\n세그먼트 %d개\n", len(segments))
	return out.flush()
}
