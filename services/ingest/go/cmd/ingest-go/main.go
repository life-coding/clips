// ingest-go는 Go/Java 언어 스파이크(D1)의 Go 쪽 수신 프로세스다.
//
//	ingest-go -config ingest.json [-journal-config /etc/clips/journal.json]
//	ingest-go rollup-recompute -config ingest.json -from YYYY-MM-DD -to YYYY-MM-DD [-table …] [-yes]
//
// SIGINT·SIGTERM을 받으면 정상 종료한다: 리스너를 닫고, 받은 메시지를 Journal에 다 쓰고,
// Journal을 닫는다(마지막 commit). 종료 오류가 있으면 0이 아닌 코드로 끝난다.
package main

import (
	"context"
	"flag"
	"fmt"
	"log/slog"
	"os"
	"os/signal"
	"runtime/debug"
	"syscall"

	"github.com/life-coding/clips/services/ingest/go/internal/app"
	"github.com/life-coding/clips/services/ingest/go/internal/config"
	"github.com/life-coding/clips/services/ingest/go/internal/internaltoken"
	"github.com/life-coding/clips/services/ingest/go/internal/rollupcmd"
)

func main() {
	os.Exit(run())
}

func run() int {
	// 하위 명령: 롤업 재계산(H39). 수신 프로세스를 띄우지 않고 한 번 돌고 끝난다.
	if len(os.Args) > 1 && os.Args[1] == rollupcmd.Name {
		ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
		defer stop()
		return rollupcmd.Run(ctx, os.Args[2:], os.Stdout, os.Stderr)
	}
	configPath := flag.String("config", "", "설정 파일(JSON) 경로. 형식은 internal/config 패키지 주석")
	sharedJournal := flag.String("journal-config", "", "공유 Journal 설정 파일(JSON, data.journal.*만). 주면 설정 파일보다 먼저 읽는다(operations.md §4.4)")
	logLevel := flag.String("log-level", "info", "debug | info | warn | error")
	crashLog := flag.String("crash-log", "", "잡지 못한 panic·런타임 치명 오류의 스택을 덧붙일 파일. 표준 오류를 모으지 않는 실행(서비스·작업 스케줄러)에서 쓴다")
	flag.Parse()

	var level slog.Level
	if err := level.UnmarshalText([]byte(*logLevel)); err != nil {
		fmt.Fprintln(os.Stderr, "log-level:", err)
		return 2
	}
	log := slog.New(slog.NewJSONHandler(os.Stderr, &slog.HandlerOptions{Level: level}))
	if *crashLog != "" {
		// 고루틴의 잡지 못한 panic이나 런타임 치명 오류는 로그를 거치지 않고 표준 오류에 스택만 쓰고 끝난다. 표준 오류를 버리는
		// 실행에서는 "로그 없이 종료"로 보인다(J11). 그 출력을 파일에도 남긴다.
		f, err := os.OpenFile(*crashLog, os.O_WRONLY|os.O_CREATE|os.O_APPEND, 0o640) //nolint:gosec // 운영자가 플래그로 준 경로
		if err != nil {
			log.Error("crash-log 파일을 열지 못했다", "path", *crashLog, "err", err)
			return 2
		}
		if err := debug.SetCrashOutput(f, debug.CrashOptions{}); err != nil {
			log.Error("crash-log를 걸지 못했다", "err", err)
			return 2
		}
		_ = f.Close() //nolint:errcheck // SetCrashOutput이 복제본을 들고 있다
	}
	defer func() {
		// main 고루틴의 panic은 로그에 남기고 다시 던진다(종료 코드와 스택은 런타임이 낸다).
		if p := recover(); p != nil {
			log.Error("panic으로 끝난다", "panic", fmt.Sprint(p), "stack", string(debug.Stack()))
			panic(p)
		}
	}()
	log.Info("기동", "pid", os.Getpid())
	if *configPath == "" {
		fmt.Fprintln(os.Stderr, "-config가 필요하다")
		return 2
	}
	cfg, err := config.LoadWithShared(*configPath, *sharedJournal)
	if err != nil {
		log.Error("설정 오류", "err", err)
		return 2
	}

	// 내부 API 공유 토큰(FX10)은 환경 변수로만 받는다. 설치물(PLATFORM_INTERNAL_TOKEN_REQUIRED=true)은 없으면 여기서 멈춘다.
	token, err := internaltoken.FromEnv(os.LookupEnv)
	if err != nil {
		log.Error("설정 오류", "err", err)
		return 2
	}
	if token.Development() {
		log.Warn("내부 API 토큰(" + internaltoken.EnvToken + ")이 없어 개발 기본값을 쓴다 — 개발 실행 전용이다")
	}
	cfg.Ingest.InternalToken = token

	a, err := app.Start(cfg, log)
	if err != nil {
		log.Error("기동 실패", "err", err)
		return 1
	}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	<-ctx.Done()
	log.Info("종료 신호를 받았다. 받은 메시지를 Journal에 쓰고 닫는다")

	stopCtx, cancel := context.WithTimeout(context.Background(), cfg.Ingest.ShutdownTimeout)
	defer cancel()
	if err := a.Stop(stopCtx); err != nil {
		log.Error("종료 중 오류", "err", err)
		return 1
	}
	log.Info("정상 종료")
	return 0
}
