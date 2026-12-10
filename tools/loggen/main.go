// loggen은 schema/log-schema.json을 읽어 장비 포맷 그대로의 로그를 원하는
// EPS로 만들어 보낸다 (docs/architecture.md §11.3, 작업 B1).
//
// 사용법은 tools/README.md를 본다.
package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"os"
	"os/signal"
	"syscall"
	// --device-tz(IANA 시간대)를 Go가 깔리지 않은 PC(Windows 어플라이언스 등)에서도 읽게 시간대 자료를 실행 파일에 넣는다(약 450 KB).
	_ "time/tzdata"

	"github.com/life-coding/clips/tools/internal/cli"
)

func main() {
	if err := run(os.Args[1:], os.Stdout, os.Stderr); err != nil {
		if errors.Is(err, flag.ErrHelp) {
			return
		}
		cli.Logf(os.Stderr, "loggen: %v\n", err)
		os.Exit(1)
	}
}

// run은 main의 알맹이다. 테스트가 종료 코드 없이 부를 수 있게 분리한다.
//
// 첫 인자가 serve·run이면 B3의, counters면 B5의 서브명령이다. 그 밖(플래그로 시작)은 B1의 명령줄 그대로다 —
// 기존 플래그와 스크립트가 계속 돈다.
func run(args []string, stdout, stderr *os.File) error {
	// SIGINT·SIGTERM으로 멈추면 요약을 출력한다. 측정 중 Ctrl+C로 끊어도
	// 그때까지의 EPS를 알아야 한다.
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	if len(args) > 0 {
		switch args[0] {
		case "serve":
			return runServe(ctx, args[1:], stderr)
		case "run":
			return runScenario(ctx, args[1:], stdout, stderr)
		case "counters":
			return runCounters(ctx, args[1:], stdout, stderr)
		case "version":
			_, err := fmt.Fprintln(stdout, "loggen", version)
			return err
		}
	}
	opts, err := parseFlags(args, stderr)
	if err != nil {
		return err
	}
	return execute(ctx, opts, stdout, stderr)
}
