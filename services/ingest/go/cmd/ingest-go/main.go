// ingest-go는 Go/Java 언어 스파이크(D1)의 Go 쪽 수신 프로세스다.
//
//	ingest-go -config ingest.json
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
	"syscall"

	"github.com/life-coding/clips/services/ingest/go/internal/app"
	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
	"github.com/life-coding/clips/services/ingest/go/internal/config"
)

func main() {
	os.Exit(run())
}

func run() int {
	configPath := flag.String("config", "", "설정 파일(JSON) 경로. 형식은 internal/config 패키지 주석")
	logLevel := flag.String("log-level", "info", "debug | info | warn | error")
	flag.Parse()

	var level slog.Level
	if err := level.UnmarshalText([]byte(*logLevel)); err != nil {
		fmt.Fprintln(os.Stderr, "log-level:", err)
		return 2
	}
	log := slog.New(slog.NewJSONHandler(os.Stderr, &slog.HandlerOptions{Level: level}))
	if *configPath == "" {
		fmt.Fprintln(os.Stderr, "-config가 필요하다")
		return 2
	}
	cfg, err := config.Load(*configPath)
	if err != nil {
		log.Error("설정 오류", "err", err)
		return 2
	}

	// TODO(A4): 생성물이 매핑 표를 내보내면 catalog.Generated()가 그것을 쓴다. 그 전에는 공통·
	// 카테고리 필드 없이 category와 장비 고유 필드만 담는다(catalog.Content 주석).
	a, err := app.Start(cfg, catalog.Generated(), log)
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
