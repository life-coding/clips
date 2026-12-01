// Package app은 ingest-go 프로세스를 조립하고 정상 종료한다.
//
// 기동: 스키마 표 컴파일 → Journal writer 열기(복구 포함) → 파이프라인 → 리스너 → 지표.
// 종료: 리스너 닫기(새 입력 차단) → 파이프라인 비우기 → Journal Close(마지막 commit, 오류 확인)
// → 지표 서버 닫기. 순서를 바꾸면 이미 받은 메시지를 잃는다.
package app

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"net"
	"net/http"
	"runtime"
	"sync"
	"time"

	journal "github.com/life-coding/clips/journal/go"
	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
	"github.com/life-coding/clips/services/ingest/go/internal/config"
	"github.com/life-coding/clips/services/ingest/go/internal/metrics"
	"github.com/life-coding/clips/services/ingest/go/internal/pipeline"
	"github.com/life-coding/clips/services/ingest/go/internal/recv"
)

// Stream은 ingest가 쓰는 Journal 스트림이다 (spec/journal/streams.md §1).
const Stream = "received"

// metricsInterval은 지표 스냅샷 주기다. server가 1초 주기로 pull한다 (ops-metrics.yaml).
const metricsInterval = time.Second

// App은 돌고 있는 ingest 프로세스다.
type App struct {
	cfg      *config.Config
	log      *slog.Logger
	catalog  *catalog.Catalog
	jcfg     journal.Config
	writer   *journal.StreamWriter
	pipe     *pipeline.Pipeline
	registry *metrics.Registry

	udp   []*recv.UDP
	tcp   []*recv.TCP
	http  []*recv.HTTP
	addrs map[string]net.Addr

	metricsLn  net.Listener
	metricsSrv *http.Server

	cancel  context.CancelFunc
	serveWG sync.WaitGroup
	errMu   sync.Mutex
	errs    []error
}

// Start는 프로세스를 띄운다. 실패하면 연 것을 닫고 오류를 돌려준다.
// content는 생성물 밖의 표다(catalog.Content 주석, A4 대기). 보통 catalog.Generated().
func Start(cfg *config.Config, content *catalog.Content, log *slog.Logger) (a *App, err error) {
	cat, err := catalog.Build(content)
	if err != nil {
		return nil, fmt.Errorf("스키마 표: %w", err)
	}
	jcfg, err := journal.LoadConfig(Stream, cfg.Raw)
	if err != nil {
		return nil, fmt.Errorf("journal 설정: %w", err)
	}
	jcfg.Logger = log
	openStart := time.Now()
	w, err := journal.OpenWriter(jcfg)
	if err != nil {
		return nil, fmt.Errorf("journal writer 열기: %w", err)
	}
	recoveryMS := float64(time.Since(openStart).Microseconds()) / 1000

	ids := make([]uint32, len(cat.Modules))
	labels := make([]string, len(cat.Modules))
	for i, m := range cat.Modules {
		ids[i], labels[i] = m.ID, m.Key
	}
	reg := metrics.New(cat.SchemaVersion, ids, labels, cat.DeviceTypeName, metricsInterval)
	reg.LastRecoveryMS.Store(&recoveryMS)

	ctx, cancel := context.WithCancel(context.Background())
	a = &App{cfg: cfg, log: log, catalog: cat, jcfg: jcfg, writer: w, registry: reg, cancel: cancel, addrs: map[string]net.Addr{}}
	reg.Journal = a.journalMetrics
	defer func() {
		if err != nil {
			err = errors.Join(err, a.Stop(context.Background()))
		}
	}()

	workers := cfg.Ingest.ParseWorkers
	if workers == 0 {
		workers = runtime.GOMAXPROCS(0)
	}
	a.pipe = pipeline.New(pipeline.Options{
		Catalog: cat, Writer: w, Metrics: reg, Workers: workers,
		QueueBatches: cfg.Ingest.QueueBatches, MaxRawBytes: cfg.Ingest.MaxRawBytes, Logger: log,
	})

	for _, l := range cfg.Listeners {
		if !l.IsEnabled() {
			continue
		}
		if lerr := a.startListener(ctx, l); lerr != nil {
			return a, lerr
		}
	}

	a.metricsLn, err = net.Listen("tcp", cfg.Ingest.MetricsAddr)
	if err != nil {
		return a, fmt.Errorf("지표 리스너 %s: %w", cfg.Ingest.MetricsAddr, err)
	}
	mux := http.NewServeMux()
	mux.Handle("/internal/metrics", reg)
	a.metricsSrv = &http.Server{Handler: mux, ReadHeaderTimeout: 5 * time.Second}
	a.goServe(func() error {
		if err := a.metricsSrv.Serve(a.metricsLn); err != nil && !errors.Is(err, http.ErrServerClosed) {
			return err
		}
		return nil
	})
	a.goServe(func() error { reg.Run(ctx); return nil })
	return a, nil
}

func (a *App) startListener(ctx context.Context, l config.Listener) error {
	ep, err := recv.NewEndpoint(a.catalog, l, a.cfg.Ingest, a.cfg.Devices, a.registry, a.pipe)
	if err != nil {
		return err
	}
	switch l.Protocol {
	case "udp":
		u, err := recv.ListenUDP(ep)
		if err != nil {
			return err
		}
		a.udp = append(a.udp, u)
		a.addrs[l.ID] = u.Addr()
		a.goServe(func() error { return u.Serve(ctx) })
	case "tcp":
		t, err := recv.ListenTCP(ep, a.log)
		if err != nil {
			return err
		}
		a.tcp = append(a.tcp, t)
		a.addrs[l.ID] = t.Addr()
		a.goServe(func() error { return t.Serve(ctx) })
	case "http":
		h, err := recv.ListenHTTP(ep, a.log)
		if err != nil {
			return err
		}
		a.http = append(a.http, h)
		a.addrs[l.ID] = h.Addr()
		a.goServe(h.Serve)
	}
	a.registry.AddListener(ep.Metrics)
	a.log.Info("리스너를 열었다", "id", l.ID, "protocol", l.Protocol, "addr", a.addrs[l.ID].String(), "device_type", l.DeviceType)
	return nil
}

// goServe는 고루틴을 띄우고 오류를 모은다. Stop이 기다린다.
func (a *App) goServe(fn func() error) {
	a.serveWG.Add(1)
	go func() {
		defer a.serveWG.Done()
		if err := fn(); err != nil {
			a.log.Error("수신 고루틴이 오류로 끝났다", "err", err)
			a.errMu.Lock()
			a.errs = append(a.errs, err)
			a.errMu.Unlock()
		}
	}()
}

// Addr는 리스너 id의 실제 주소다(포트 0으로 열었을 때 테스트가 쓴다).
func (a *App) Addr(id string) net.Addr { return a.addrs[id] }

// MetricsAddr는 지표 서버 주소다.
func (a *App) MetricsAddr() net.Addr { return a.metricsLn.Addr() }

// Registry는 지표 카운터다(테스트용).
func (a *App) Registry() *metrics.Registry { return a.registry }

// JournalConfig는 writer가 쓰는 Journal 설정이다(테스트가 reader를 열 때 쓴다).
func (a *App) JournalConfig() journal.Config { return a.jcfg }

// Stop은 정상 종료한다. 두 번 불러도 안전하지 않다 — 한 번만 부른다.
// 돌려준 오류에는 Journal Close 오류가 들어 있다. 그것을 버리면 append가 성공했다고 믿은
// 레코드가 사라졌는지 모른다 (journal.Writer Close 계약).
func (a *App) Stop(ctx context.Context) error {
	var errs []error
	// 1. 새 입력을 막는다. TCP·HTTP는 이미 읽은 메시지를 파이프라인에 넘긴 뒤 끝난다.
	for _, h := range a.http {
		errs = append(errs, h.Close(ctx))
	}
	for _, t := range a.tcp {
		errs = append(errs, t.Close())
	}
	for _, u := range a.udp {
		errs = append(errs, u.Close())
	}
	a.cancel()
	// 2. 받은 배치를 끝까지 append한다.
	if a.pipe != nil {
		a.pipe.Close()
	}
	// 3. 마지막 commit과 close. 오류를 반드시 본다.
	if a.writer != nil {
		if err := a.writer.Close(); err != nil {
			errs = append(errs, fmt.Errorf("journal close: %w", err))
		}
	}
	if a.metricsSrv != nil {
		errs = append(errs, a.metricsSrv.Shutdown(ctx))
	}
	a.serveWG.Wait()
	a.errMu.Lock()
	errs = append(errs, a.errs...)
	a.errMu.Unlock()
	return errors.Join(errs...)
}

func (a *App) journalMetrics() (*metrics.JournalStream, []metrics.ConsumerLag) {
	stats, lags, err := journal.Stat(a.jcfg)
	if err != nil {
		return nil, nil
	}
	wm := a.writer.Metrics()
	stream := &metrics.JournalStream{
		Stream:                    stats.Stream,
		HeadNextOffset:            metrics.U64(stats.HeadNextOffset),
		EarliestOffset:            metrics.U64(stats.EarliestOffset),
		Segments:                  metrics.U64(uint64(stats.Segments)),
		SegmentsDeletedTotal:      metrics.U64(wm.SegmentsDeletedTotal),
		SegmentsForceDeletedTotal: metrics.U64(wm.SegmentsForceDeletedTotal),
		BytesUsed:                 metrics.U64(uint64(max(stats.BytesUsed, 0))),
	}
	out := make([]metrics.ConsumerLag, 0, len(lags))
	for _, l := range lags {
		out = append(out, metrics.ConsumerLag{
			Stream: l.Stream, Consumer: l.Consumer, Required: metrics.Bool(l.Required),
			CommittedNextOffset: metrics.U64(l.CommittedNextOffset), HeadNextOffset: metrics.U64(l.HeadNextOffset),
			LagRecords: metrics.U64(l.LagRecords), LagSeconds: l.LagSeconds, Status: "ok",
		})
	}
	return stream, out
}
