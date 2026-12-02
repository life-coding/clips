// bench는 선언형 시나리오로 부하를 걸고 측정값을 리포트로 떨어뜨린다
// (docs/architecture.md §11.3, 작업 B1).
//
// v0의 목표는 "loggen을 돌리고 결과를 리포트로 떨어뜨리는 것까지"다. 쿼리
// 세트 Q1~Q12 실행은 인터페이스만 있고 흐름 I가 채운다.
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

	"github.com/life-coding/clips/tools/internal/cli"
	"github.com/life-coding/clips/tools/internal/logschema"
)

func main() {
	if err := run(os.Args[1:], os.Stdout, os.Stderr); err != nil {
		if errors.Is(err, flag.ErrHelp) {
			return
		}
		cli.Logf(os.Stderr, "bench: %v\n", err)
		os.Exit(1)
	}
}

func run(args []string, stdout, stderr *os.File) error {
	if len(args) == 0 {
		usage(stderr)
		return fmt.Errorf("하위 명령이 필요하다")
	}
	switch args[0] {
	case "run":
		return runCommand(args[1:], stderr)
	case "compare":
		return compareCommand(args[1:], stdout, stderr)
	case "query":
		return queryCommand(args[1:], stderr)
	case "freshness":
		return freshnessCommand(args[1:], stderr)
	case "watch":
		return watchCommand(args[1:], stderr)
	case "env":
		return envCommand(args[1:], stderr)
	case "metric":
		return metricCommand(args[1:], stdout, stderr)
	case "report":
		return reportCommand(args[1:], stderr)
	case "catalog":
		return catalogCommand(args[1:], stdout, stderr)
	case "-h", "--help", "help":
		usage(stderr)
		return nil
	default:
		usage(stderr)
		return fmt.Errorf("모르는 하위 명령이다: %q", args[0])
	}
}

func usage(stderr *os.File) {
	cli.Logf(stderr, `bench — 부하·측정 리포트 (작업 B1)

사용법:
  bench run -scenario <파일.json> [-out <디렉터리>] [-schema <경로>]
  bench compare <리포트.json> <리포트.json> [...]
  bench query     -server <URL> -engine <이름> -event-anchor <시각> -out <파일>   Q1~Q12 (I1)
  bench freshness -server <URL> -engine <이름> -duration <시간> -out <파일>      수신→검색 가능 지연
  bench watch     -target 이름=URL -pid 이름=PID -disk <장치> -out <파일>     측정 대상 자원
  bench env       -data-dir <경로> -out <파일>                                   측정 환경
  bench metric    -url <URL>|-file <파일> -suffix <경로 끝> [-agg sum|max]          스크립트용 값 읽기
  bench report    -results <결과 폴더> [-results <폴더2>] -out <파일.md>       I1 리포트
  bench catalog   list|check|export|report ...                                  검색·통계 질의 목록 (docs/poc/query-catalog.md)

`)
}

func runCommand(args []string, stderr *os.File) error {
	fs := flag.NewFlagSet("bench run", flag.ContinueOnError)
	fs.SetOutput(stderr)
	scenarioPath := fs.String("scenario", "", "시나리오 JSON 경로 (필수)")
	outDir := fs.String("out", "bench-out", "리포트를 저장할 디렉터리")
	schemaPath := fs.String("schema", "", "log-schema.json 경로 (기본: 상위 디렉터리에서 찾는다)")
	if err := fs.Parse(args); err != nil {
		return err
	}
	if *scenarioPath == "" {
		fs.Usage()
		return fmt.Errorf("-scenario가 필요하다")
	}

	sc, err := LoadScenario(*scenarioPath)
	if err != nil {
		return err
	}
	resolved := *schemaPath
	if resolved == "" {
		cwd, cwdErr := os.Getwd()
		if cwdErr != nil {
			return fmt.Errorf("작업 디렉터리를 알 수 없다: %w", cwdErr)
		}
		if resolved, err = logschema.FindPath(cwd); err != nil {
			return err
		}
	}
	reg, err := logschema.Load(resolved)
	if err != nil {
		return err
	}

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	rep, err := runScenario(ctx, sc, reg, stderr)
	if err != nil {
		return err
	}
	jsonPath, mdPath, err := writeReport(rep, *outDir)
	if err != nil {
		return err
	}
	cli.Logf(stderr, "리포트: %s\n리포트: %s\n", jsonPath, mdPath)
	return nil
}

func compareCommand(args []string, stdout, stderr *os.File) error {
	fs := flag.NewFlagSet("bench compare", flag.ContinueOnError)
	fs.SetOutput(stderr)
	if err := fs.Parse(args); err != nil {
		return err
	}
	return compareReports(fs.Args(), stdout)
}
