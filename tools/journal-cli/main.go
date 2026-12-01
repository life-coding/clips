// journal-cli는 Journal 스트림을 운영자가 들여다보고 손보는 도구다.
// 작업 문서: docs/plan/tasks/C1.md §3 · 형식: spec/journal/segment-format.md
//
// 다섯 명령을 둔다.
//
//	ls      세그먼트 목록, 크기, 시간 범위, 위치(tmpfs/디스크)
//	dump    레코드를 사람이 읽을 수 있게 출력
//	verify  블록·레코드 CRC 검사와 꼬리 손상 보고
//	offset  소비자 offset 조회와 조정
//	stat    스트림별 유입량과 소비자 지연(lag)
//
// # 쓰기에 관한 원칙
//
// offset 조정만 쓰기이고 나머지는 전부 읽기 전용이다. 이 도구는 **writer를
// 열지 않는다** — 스트림 디렉터리 하나에 writer는 하나뿐인데(streams.md §1)
// 운영 중인 ingest가 그 하나다. 여기서 writer를 열면 offset이 겹치고
// 세그먼트가 깨진다. 그래서 복구·보관을 유발하는 명령은 두지 않았다.
package main

import (
	"errors"
	"flag"
	"fmt"
	"io"
	"log/slog"
	"os"
	"strings"
	"time"

	journal "github.com/life-coding/clips/journal/go"
	"github.com/life-coding/clips/journal/go/format"
)

// exitUsage는 사용법 오류의 종료 코드다. 실행 오류(1)와 구분해 두면
// 스크립트가 "내가 잘못 불렀다"와 "스트림에 문제가 있다"를 가를 수 있다.
const exitUsage = 2

func main() {
	if err := run(os.Args[1:], os.Stdout, os.Stderr); err != nil {
		var ue *usageError
		if errors.As(err, &ue) {
			fmt.Fprintf(os.Stderr, "journal-cli: %v\n\n", ue)
			// 사용법 출력이 실패해도 종료 코드는 사용법 오류다. stderr가 막혀
			// 있으면 더 할 수 있는 것이 없다.
			_ = printUsage(os.Stderr) //nolint:errcheck // stderr가 막혔으면 보고할 통로도 없다
			os.Exit(exitUsage)
		}
		fmt.Fprintf(os.Stderr, "journal-cli: %v\n", err)
		os.Exit(1)
	}
}

// usageError는 사용법 오류다. main이 종료 코드를 가르기 위해 쓴다.
type usageError struct{ msg string }

func (e *usageError) Error() string { return e.msg }

func usagef(format string, args ...any) error {
	return &usageError{msg: fmt.Sprintf(format, args...)}
}

// run은 main의 본체다. 출력 대상을 받으므로 테스트가 결과를 검사할 수 있다.
func run(args []string, stdout, stderr io.Writer) error {
	if len(args) == 0 {
		return usagef("명령이 없다")
	}
	command := args[0]
	rest := args[1:]
	if command == "-h" || command == "--help" || command == "help" {
		return printUsage(stdout)
	}

	commands := map[string]func([]string, io.Writer, io.Writer) error{
		"ls":     cmdLs,
		"dump":   cmdDump,
		"verify": cmdVerify,
		"offset": cmdOffset,
		"stat":   cmdStat,
	}
	fn, ok := commands[command]
	if !ok {
		return usagef("모르는 명령 %q", command)
	}
	return fn(rest, stdout, stderr)
}

// printUsage는 사용법을 쓴다. 출력 오류를 돌려주는 이유: `journal-cli | head`가
// EPIPE를 내면 조용히 성공으로 끝나지 않아야 한다.
func printUsage(w io.Writer) error {
	_, err := fmt.Fprint(w, `사용법: journal-cli <명령> [옵션]

명령
  ls        세그먼트 목록(크기, 시간 범위, 위치)
  dump      레코드 출력
  verify    블록·레코드 CRC 검사
  offset    소비자 offset 조회·조정
  stat      유입량과 소비자 지연(lag)

공통 옵션
  -root     primary 루트 디렉터리 (필수). performance 모드에서는 tmpfs
  -spill    spill 루트 디렉터리. performance 모드에서 sealed 세그먼트가 옮겨 간 곳
  -stream   스트림 이름 (기본 received)
  -mode     performance | durable (기본 performance)

명령별 옵션은 "journal-cli <명령> -h"로 본다.
`)
	return err
}

// streamFlags는 모든 명령이 공유하는 스트림 지정 플래그다.
//
// Config의 나머지 필드는 **일부러 받지 않는다.** 이 도구는 읽기 전용이므로
// 세그먼트 크기·압축·보관 같은 쓰기 설정이 결과를 바꾸지 않는다. 형식 값은
// 세그먼트 헤더가 들고 있고 reader가 그것을 따른다 (segment-format.md §4.1).
type streamFlags struct {
	root   string
	spill  string
	stream string
	mode   string
}

func (f *streamFlags) register(fs *flag.FlagSet) {
	fs.StringVar(&f.root, "root", "", "primary 루트 디렉터리 (필수)")
	fs.StringVar(&f.spill, "spill", "", "spill 루트 디렉터리")
	fs.StringVar(&f.stream, "stream", format.StreamReceived, "스트림 이름 (received 또는 event)")
	fs.StringVar(&f.mode, "mode", string(journal.ModePerformance), "performance 또는 durable")
}

// config는 플래그를 Config로 바꾼다.
//
// Logger를 stderr로 보낸다. journal 패키지는 건너뛴 레코드와 되돌린 offset을
// 경고로 알리는데, 그것이 stdout으로 섞이면 dump 출력을 파이프로 넘길 수 없다.
func (f *streamFlags) config(stderr io.Writer) (journal.Config, error) {
	if f.root == "" {
		return journal.Config{}, usagef("-root가 필요하다")
	}
	if f.spill == "" && journal.Mode(f.mode) == journal.ModePerformance {
		return journal.Config{}, usagef(
			"-spill이 필요하다. performance 모드는 sealed 세그먼트를 디스크로 옮기므로 " +
				"그 위치를 모르면 과거 세그먼트를 찾을 수 없다 (segment-format.md §2.1). " +
				"디스크만 쓰는 저널이면 -mode durable을 준다")
	}
	cfg := journal.Config{
		Root:      f.root,
		SpillRoot: f.spill,
		Stream:    f.stream,
		Mode:      journal.Mode(f.mode),
		Logger: slog.New(slog.NewTextHandler(stderr, &slog.HandlerOptions{
			Level: slog.LevelWarn,
		})),
	}
	return cfg, nil
}

// parse는 플래그를 읽고 남은 인자가 없는지 확인한다.
//
// 남은 인자를 조용히 버리면 오타(`-consumer store extra`)가 "아무 일도
// 일어나지 않았다"로 끝난다.
func parse(fs *flag.FlagSet, args []string, stderr io.Writer) error {
	fs.SetOutput(stderr)
	if err := fs.Parse(args); err != nil {
		// flag가 이미 메시지를 냈다. 사용법 오류로 올린다.
		return usagef("%s 옵션 해석 실패", fs.Name())
	}
	if fs.NArg() > 0 {
		return usagef("%s: 남은 인자 %v", fs.Name(), fs.Args())
	}
	return nil
}

// --- 시간 표현 ---------------------------------------------------------------

// timeFlagFormats는 -from-time 같은 플래그가 받는 형식이다.
// RFC3339를 먼저 본다. 운영자가 로그에서 복사해 붙이는 값이 그 꼴이다.
var timeFlagFormats = []string{
	time.RFC3339Nano,
	time.RFC3339,
	"2006-01-02T15:04:05",
	"2006-01-02 15:04:05",
	"2006-01-02",
}

// parseTimeUS는 시간 플래그를 epoch 마이크로초로 바꾼다.
//
// 순수한 숫자는 epoch 마이크로초로 본다. 레코드와 세그먼트 헤더가 그 단위이므로
// (segment-format.md §1) 도구가 찍은 값을 그대로 되돌려 넣을 수 있어야 한다.
// 시간대가 없는 형식은 UTC로 본다 — 형식의 모든 시간이 UTC다.
func parseTimeUS(value string) (int64, error) {
	trimmed := strings.TrimSpace(value)
	if trimmed == "" {
		return 0, fmt.Errorf("빈 시각")
	}
	if isAllDigits(trimmed) {
		us, err := parseInt64(trimmed)
		if err != nil {
			return 0, fmt.Errorf("epoch 마이크로초 %q 해석 실패: %w", trimmed, err)
		}
		return us, nil
	}
	for _, layout := range timeFlagFormats {
		if t, err := time.Parse(layout, trimmed); err == nil {
			return t.UTC().UnixMicro(), nil
		}
	}
	return 0, fmt.Errorf("시각 %q을 해석할 수 없다. "+
		"RFC3339(2025-12-01T00:00:00Z), \"2025-12-01 00:00:00\", 또는 epoch 마이크로초를 쓴다", trimmed)
}

// formatTimeUS는 epoch 마이크로초를 사람이 읽는 UTC 문자열로 바꾼다.
// 0은 "모름"이다 (segment-format.md §9의 last_event_time_us 규칙).
func formatTimeUS(us int64) string {
	if us == 0 {
		return "-"
	}
	return time.UnixMicro(us).UTC().Format("2006-01-02T15:04:05.000000Z")
}
