// forwarder는 Journal을 읽어 전송 규칙대로 외부(SIEM 등)에 로그를 보내는 프로세스다(docs/spec/forwarding.md, 작업 K1).
//
//	forwarder -config /etc/forwarder/forwarder.json [-journal-config /etc/clips/journal.json]
//
// 설정 파일은 부트스트랩 값만 가진다(server 주소·내부 포트·Journal 위치). 규칙은 server에서 스냅샷으로 받는다(§4.9).
// SIGINT·SIGTERM이면 러너를 멈추고 끝낸다. 확정하지 않은 구간은 다음 기동 때 다시 보낸다(최소 1회, FW-N10).
package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"log/slog"
	"net"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"

	"github.com/life-coding/clips/services/forwarder/go/internal/app"
	"github.com/life-coding/clips/services/forwarder/go/internal/config"
	"github.com/life-coding/clips/services/forwarder/go/internal/internaltoken"
	"github.com/life-coding/clips/services/forwarder/go/internal/metrics"
	"github.com/life-coding/clips/services/forwarder/go/internal/snapshot"
)

func main() {
	if err := run(os.Args[1:]); err != nil {
		if errors.Is(err, flag.ErrHelp) {
			return
		}
		fmt.Fprintf(os.Stderr, "forwarder: %v\n", err)
		os.Exit(1)
	}
}

func run(args []string) error {
	fs := flag.NewFlagSet("forwarder", flag.ContinueOnError)
	path := fs.String("config", "forwarder.json", "설정 파일(JSON)")
	sharedJournal := fs.String("journal-config", "", "공유 Journal 설정 파일(JSON, data.journal.*만). 주면 자기 설정 파일보다 먼저 읽는다(operations.md §4.4)")
	if err := fs.Parse(args); err != nil {
		return err
	}
	cfg, err := config.LoadWithShared(*path, *sharedJournal)
	if err != nil {
		return err
	}
	log := slog.New(slog.NewJSONHandler(os.Stderr, nil))
	// 내부 API 공유 토큰(FX10)은 환경 변수로만 받는다. 설치물(PLATFORM_INTERNAL_TOKEN_REQUIRED=true)은 없으면 여기서 멈춘다.
	token, err := internaltoken.FromEnv(os.LookupEnv)
	if err != nil {
		return err
	}
	if token.Development() {
		log.Warn("내부 API 토큰(" + internaltoken.EnvToken + ")이 없어 개발 기본값을 쓴다 — 개발 실행 전용이다")
	}

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	a := app.New(ctx, app.Options{JournalConfig: cfg.JournalConfig, Logger: log, Token: token})
	defer a.Stop()

	ln, err := net.Listen("tcp", cfg.MetricsAddr)
	if err != nil {
		return fmt.Errorf("내부 포트 %s를 열 수 없다: %w", cfg.MetricsAddr, err)
	}
	srv := &http.Server{Handler: a.Handler(), ReadHeaderTimeout: 5 * time.Second}
	go func() {
		// srv.Shutdown이 끝낸다.
		if err := srv.Serve(ln); err != nil && !errors.Is(err, http.ErrServerClosed) {
			log.Error("내부 API가 멈췄다", "err", err)
			stop()
		}
	}()
	go a.RunMetrics(ctx) // ctx가 끝나면 돌아온다

	client := snapshot.NewClient(snapshot.Options{
		Target: a, Logger: log, ServerURL: cfg.ServerURL, Token: token, Dir: cfg.ConfigDir, Process: metrics.ProcessName,
		Instance: cfg.Instance, Wait: cfg.Wait, MaxBytes: cfg.MaxSnapshotBytes,
	})
	client.Start(ctx)
	log.Info("forwarder를 시작했다", "internal_addr", cfg.MetricsAddr, "server", cfg.ServerURL != "")
	client.Run(ctx)
	<-ctx.Done()

	sctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	if err := srv.Shutdown(sctx); err != nil {
		log.Warn("내부 API를 닫지 못했다", "err", err)
	}
	log.Info("forwarder를 멈췄다")
	return nil
}
