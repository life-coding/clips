// Package app은 ingest-go 프로세스를 조립하고 정상 종료한다.
//
// 기동: 콘텐츠 팩 표(바닥) → Journal writer 열기(복구 포함) → 격리 보관소 → 파이프라인 → store 소비자(선택)
// → 설정 복원(server 스냅샷 → 로컬 스냅샷 → 씨앗, 리스너 열기) → 지표·내부 경로 → 설정 따라가기(long-poll).
// 종료: 설정 따라가기 멈춤 → 리스너 닫기(새 입력 차단) → 파이프라인 비우기 → 격리 쓰기 비우기 → Journal Close(마지막
// commit, 오류 확인) → store 소비자 정리 → 지표 서버 닫기. 순서를 바꾸면 이미 받은 메시지를 잃는다.
package app

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"net"
	"net/http"
	"net/netip"
	"os"
	"path/filepath"
	"runtime"
	"runtime/debug"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	journal "github.com/life-coding/clips/journal/go"
	"github.com/life-coding/clips/journal/go/store"
	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
	"github.com/life-coding/clips/services/ingest/go/internal/clickhouse"
	"github.com/life-coding/clips/services/ingest/go/internal/config"
	"github.com/life-coding/clips/services/ingest/go/internal/confsync"
	"github.com/life-coding/clips/services/ingest/go/internal/live"
	"github.com/life-coding/clips/services/ingest/go/internal/mapcompile"
	"github.com/life-coding/clips/services/ingest/go/internal/metrics"
	"github.com/life-coding/clips/services/ingest/go/internal/pipeline"
	"github.com/life-coding/clips/services/ingest/go/internal/quarantine"
	"github.com/life-coding/clips/services/ingest/go/internal/storesup"
	"github.com/life-coding/clips/services/ingest/go/internal/unmatched"
)

// Stream은 ingest가 쓰는 Journal 스트림이다 (spec/journal/streams.md §1).
const Stream = "received"

// metricsInterval은 지표 스냅샷 주기다. server가 1초 주기로 pull한다 (ops-metrics.yaml).
const metricsInterval = time.Second

// App은 돌고 있는 ingest 프로세스다.
type App struct {
	cfg      *config.Config
	log      *slog.Logger
	base     *confsync.Base
	active   *live.Active
	jcfg     journal.Config
	writer   *journal.StreamWriter
	pipe     *pipeline.Pipeline
	registry *metrics.Registry
	sync     *confsync.Client
	// quarantine은 처음 보는 로그 종류의 원본 격리 보관이다(§4.10).
	quarantine *quarantine.Store
	candidates *unmatched.Table
	qCancel    context.CancelFunc

	// 리스너. 지금 설정 판(스냅샷 또는 씨앗)으로 연 것이다(listeners.go).
	listeners listenerSet
	serveCtx  context.Context // 설정 따라가기·재처리 고루틴의 ctx. Stop이 맨 먼저 끝낸다
	// recvCtx는 리스너 Serve의 ctx다. serveCtx와 따로 둔다: 종료 때 리스너가 수신 버퍼를 비우며 파이프라인에 넘기는
	// 동안(ST-K3) Submit이 ctx 취소로 배치를 버리면 안 된다. Stop의 ctx가 끝날 때만 끊는다(종료 상한).
	recvCtx    context.Context
	recvCancel context.CancelFunc
	syncDone   chan struct{}

	metricsLn  net.Listener
	metricsSrv *http.Server

	// store 소비자(Journal → ClickHouse)의 감독. 설정에 data.store.clickhouse.url이 없으면 nil이다.
	store *storesup.Supervisor
	// storeDisk는 저장 소비자가 마지막으로 잰 저장소 디스크 상태다(디스크 상한을 정했을 때만, ST-K5). 없으면 nil.
	storeDisk atomic.Pointer[clickhouse.DiskStatus]
	// storeEarlyDeleted는 디스크 상한이 보관 기간 안의 날을 지운 수다(FX11, 지표 io.store_retention_early_deleted_days_total).
	// writer가 아니라 여기 둔다 — 감독이 런너를 다시 띄워도 누적 수가 0으로 돌아가 알람이 기준만 다시 잡지 않게.
	storeEarlyDeleted atomic.Uint64
	// storeEarlyLimit은 디스크 상한을 켰는지다. 꺼져 있으면 그 지표는 null이다.
	storeEarlyLimit bool
	// rawCleaner는 재처리가 성공한 줄의 원문 행(log_raw)을 지운다(H13). 저장을 띄우지 않았으면 nil.
	rawCleaner *clickhouse.RawCleaner
	// rollupWatch는 롤업(MV) 오류를 센다(H39 PA-4, 지표 io.store_rollup_errors_total). 저장을 띄우지 않았으면 nil.
	rollupWatch *clickhouse.RollupWatch
	storeCancel context.CancelFunc
	storeDone   chan error

	cancel  context.CancelFunc
	serveWG sync.WaitGroup
	errMu   sync.Mutex
	errs    []error
}

// Start는 프로세스를 띄운다. 실패하면 연 것을 닫고 오류를 돌려준다.
func Start(cfg *config.Config, log *slog.Logger) (a *App, err error) {
	tables := catalog.Generated()
	cat, err := catalog.BuildFrom(tables)
	if err != nil {
		return nil, fmt.Errorf("스키마 표: %w", err)
	}
	var ref *mapcompile.Reference
	if dir := cfg.Ingest.ContentDir; dir != "" {
		if ref, err = mapcompile.LoadReference(dir); err != nil {
			return nil, fmt.Errorf("%s: %w", config.KeyContentDir, err)
		}
	}
	jcfg, err := journal.LoadConfig(Stream, cfg.Raw)
	if err != nil {
		return nil, fmt.Errorf("journal 설정: %w", err)
	}
	jcfg.Logger = log
	openStart := time.Now()
	// 모드를 바꿔 다시 띄웠으면 옛 모드 자리의 Journal을 writer를 열기 전에 옮긴다(C10, docs/poc/journal-mode-compare.md §5.3·§6.2).
	// 리스너는 아래 설정 복원(a.sync.Start)에서 처음 열리므로 **옮긴 뒤에 받는다.** 그동안 포트가 닫혀 있어 UDP는 받지 못하고
	// TCP 장비는 다시 접속한다 — 옮기기 전에 받으면 레코드가 옛 자리와 새 자리로 갈라진다. 옮기지 못하면 MigrateMode가 돌려준
	// 옛 모드 설정으로 열어 옛 자리를 그대로 읽는다(결과 로그는 journal이 남긴다). 걸린 시간은 last_recovery_ms에 들어간다.
	configuredRoot := jcfg.Root
	jcfg, _, err = journal.MigrateMode(jcfg)
	if err != nil {
		return nil, fmt.Errorf("journal 모드 전환: %w", err)
	}
	w, err := journal.OpenWriter(jcfg)
	if err != nil {
		return nil, fmt.Errorf("journal writer 열기: %w", err)
	}

	for _, l := range cfg.Listeners {
		if l.DeviceType != "" || l.FormatVersion != "" {
			log.Warn("리스너의 device_type·format_version은 S5에서 뺐다. 무시한다 — 로그 유형은 장비가 고른다(IC-R1·R6)", "listener", l.ID)
		}
	}
	base := confsync.NewBase(tables, cat, ref)
	seed, _ := base.Seed(&config.Config{}) //nolint:errcheck // 빈 씨앗은 실패하지 않는다
	reg := metrics.New(cat.SchemaVersion, seed.Modules, cat.DeviceTypeName, metricsInterval)

	ctx, cancel := context.WithCancel(context.Background())
	recvCtx, recvCancel := context.WithCancel(context.Background())
	a = &App{cfg: cfg, log: log, base: base, active: live.NewActive(seed.State), jcfg: jcfg, writer: w, registry: reg,
		cancel: cancel, serveCtx: ctx, recvCtx: recvCtx, recvCancel: recvCancel, candidates: unmatched.New(cfg.Ingest.CandidatesMax)}
	a.listeners.init()
	reg.Journal = a.journalMetrics
	defer func() {
		if err != nil {
			err = errors.Join(err, a.Stop(context.Background()))
		}
	}()

	qdir := cfg.Ingest.QuarantineDir
	if qdir == "" {
		qdir = siblingDir(configuredRoot, "ingest-quarantine")
	}
	if a.quarantine, err = quarantine.Open(quarantine.Config{Dir: qdir, Retention: cfg.Ingest.QuarantineRetention,
		MaxBytes: cfg.Ingest.QuarantineMaxBytes, MaxCandidates: cfg.Ingest.CandidatesMax, Logger: log}); err != nil {
		return a, err
	}
	qctx, qcancel := context.WithCancel(context.Background())
	a.qCancel = qcancel
	go a.quarantine.Run(qctx)

	workers := cfg.Ingest.ParseWorkers
	if workers == 0 {
		workers = runtime.GOMAXPROCS(0)
	}
	a.pipe = pipeline.New(pipeline.Options{
		Catalog: cat, Active: a.active, Unmatched: a.candidates, Quarantine: a.quarantine,
		Writer: w, Metrics: reg, Workers: workers,
		QueueBatches: cfg.Ingest.QueueBatches, MaxRawBytes: cfg.Ingest.MaxRawBytes, Logger: log,
		EventTimeMaxPast: cfg.Ingest.EventTimeMaxPast, EventTimeMaxFuture: cfg.Ingest.EventTimeMaxFuture,
		// 레코드 기준 역압(expand.md §5): 펼치기가 없을 때 큐가 담는 양(배치 수 × 배치 줄 수)만큼의 레코드로 묶는다.
		MaxQueuedRecords: cfg.Ingest.QueueBatches * cfg.Ingest.BatchMaxLines,
	})
	a.wireMetrics()

	if serr := a.startStore(); serr != nil {
		return a, serr
	}

	cdir := cfg.Ingest.ConfigDir
	if cdir == "" {
		cdir = siblingDir(configuredRoot, "ingest-config")
	}
	token := cfg.Ingest.InternalToken.OrDevelopment()
	a.sync = confsync.New(confsync.Options{ServerURL: strings.TrimRight(cfg.Ingest.ConfigServerURL, "/"), Dir: cdir, Token: token,
		Wait: cfg.Ingest.ConfigWait, MaxBytes: cfg.Ingest.ConfigMaxSnapshotBytes, Process: metrics.ProcessName,
		Instance: metrics.Instance, Base: base, Seed: cfg, Target: a, Logger: log})
	if err = a.sync.Start(ctx); err != nil {
		return a, fmt.Errorf("설정 복원: %w", err)
	}
	recoveryMS := float64(time.Since(openStart).Microseconds()) / 1000
	reg.LastRecoveryMS.Store(&recoveryMS)

	a.metricsLn, err = net.Listen("tcp", cfg.Ingest.MetricsAddr)
	if err != nil {
		return a, fmt.Errorf("지표 리스너 %s: %w", cfg.Ingest.MetricsAddr, err)
	}
	mux := http.NewServeMux()
	mux.Handle("/internal/metrics", reg)
	if isLoopback(a.metricsLn.Addr()) {
		// 리스너 조회·격리 원본 경로는 루프백에서만 연다. 격리 원본은 관리자만 볼 원문이라(IC-N13), 지표 주소를 바깥 인터페이스로
		// 바꾼 설정에서 함께 노출되면 안 된다. 루프백만으로는 같은 장비의 다른 계정·프로세스를 막지 못하므로 내부 토큰도 요구한다
		// (FX10, common.yaml internalToken — 본문을 읽기 전에 보고 틀리면 401). 지표(/internal/metrics)는 조회만이라 토큰 없이 연다.
		guarded := http.NewServeMux()
		a.mountListenerAPI(guarded)
		a.mountQuarantineAPI(guarded)
		for _, path := range []string{listenersPath, listenersPath + "/", quarantinePath, reprocessPath} {
			mux.Handle(path, token.Require(guarded))
		}
	} else {
		log.Warn("지표 주소가 루프백이 아니라 /internal/listeners·/internal/quarantine을 열지 않는다", "addr", a.metricsLn.Addr().String())
	}
	// ReadTimeout은 요청 본문(최대 4 KiB)까지 받는 상한이다. 느리게 보내 연결을 붙잡지 못하게 한다.
	a.metricsSrv = &http.Server{Handler: mux, ReadHeaderTimeout: 5 * time.Second, ReadTimeout: 30 * time.Second, MaxHeaderBytes: 64 << 10}
	a.goServe(func() error {
		if err := a.metricsSrv.Serve(a.metricsLn); err != nil && !errors.Is(err, http.ErrServerClosed) {
			return err
		}
		return nil
	})
	a.goServe(func() error { reg.Run(ctx); return nil })
	a.syncDone = make(chan struct{})
	go func() { // 설정 따라가기. Stop이 ctx로 끝낸다
		defer close(a.syncDone)
		a.sync.Run(ctx)
	}()
	return a, nil
}

// siblingDir는 Journal 디렉터리 옆 디렉터리다(같은 볼륨, ingest-config.md §4.10 "Journal과 같은 볼륨, 별도 디렉터리").
// 설정한 root를 기준으로 한다 — 모드 전환 이전이 실패해 옛 자리로 열어도 격리·설정 디렉터리는 옮겨 다니지 않는다.
func siblingDir(journalRoot, name string) string {
	return filepath.Join(filepath.Dir(filepath.Clean(journalRoot)), name)
}

// Swap은 설정 판을 바꾼다(confsync.Target). 다음 배치부터 새 판이다. 지표의 모듈 목록을 맞추고, 새 판에서 등록 장비가 된
// 출발지를 미등록 표에서, 사라진 장비를 장비별 수신에서 뺀다.
func (a *App) Swap(b *confsync.Built) {
	st := b.State
	a.active.Store(st)
	a.registry.SetModules(uint32(st.Revision), b.Modules, st.Catalog.DeviceTypeName)
	a.pipe.Unregistered().Forget(func(addr netip.Addr) bool { return st.Devices.Identify(addr, nil) == nil })
	a.pipe.Devices().Retain(func(id uint64) bool { return st.Devices.ByID(id) != nil })
}

// Config는 설정 적용 상태다(시험용).
func (a *App) Config() *metrics.ConfigApplyState { return a.sync.State() }

// Active는 지금 설정 판의 참조다(시험용).
func (a *App) Active() *live.Active { return a.active }

// Quarantine은 격리 보관소다(시험용).
func (a *App) Quarantine() *quarantine.Store { return a.quarantine }

// Candidates는 처음 보는 로그 종류 후보 표다(시험용).
func (a *App) Candidates() *unmatched.Table { return a.candidates }

// wireMetrics는 지표 응답에 장비 단위 표·격리 사용량·설정 상태를 잇는다.
func (a *App) wireMetrics() {
	unreg, devs, cands, q := a.pipe.Unregistered(), a.pipe.Devices(), a.candidates, a.quarantine
	a.registry.Extras = metrics.Extras{
		Config: func() *metrics.ConfigApplyState {
			if a.sync == nil {
				return nil
			}
			return a.sync.State()
		},
		DevicesTick: devs.Tick,
		Devices: func(since string) metrics.DeviceTable {
			rows, changed, cursor := devs.Since(since)
			out := make([]metrics.DeviceCounter, 0, len(rows))
			for _, r := range rows {
				out = append(out, metrics.DeviceCounter{DeviceID: r.DeviceID, EventsTotal: metrics.U64(r.Count),
					EPS: metrics.F64(r.EPS), LastReceivedAt: metrics.Str(r.LastSeen.Format(time.RFC3339Nano)),
					ParseFailedTotal: metrics.U64(r.Failed), ParsePartialTotal: metrics.U64(r.Partial)})
			}
			return metrics.DeviceTable{Rows: out, Changed: changed, Cursor: cursor}
		},
		Unregistered: func(rows bool) *metrics.UnregisteredTable {
			tracked, limit, evicted, since := unreg.Stats()
			t := &metrics.UnregisteredTable{Tracked: uint64(tracked), Limit: uint64(limit), EvictedTotal: metrics.U64(evicted),
				Since: metrics.Str(since.Format(time.RFC3339Nano))}
			if rows {
				t.Sources = []metrics.UnregisteredSourceCounter{}
				for _, s := range unreg.Snapshot() {
					r := metrics.UnregisteredSourceCounter{SourceIP: s.Addr.String(), EventsTotal: s.Count,
						FirstSeen: s.FirstSeen.Format(time.RFC3339Nano), LastSeen: s.LastSeen.Format(time.RFC3339Nano)}
					if s.Hostname != "" {
						r.Hostname = metrics.Str(strings.ToValidUTF8(s.Hostname, "\uFFFD"))
					}
					if s.ListenerID != "" {
						r.ListenerID = metrics.Str(s.ListenerID)
					}
					t.Sources = append(t.Sources, r)
				}
			}
			return t
		},
		Candidates: func(rows bool) *metrics.CandidateTable {
			tracked, limit, evicted, since := cands.Stats()
			t := &metrics.CandidateTable{Tracked: uint64(tracked), Limit: uint64(limit), EvictedTotal: metrics.U64(evicted),
				Since: metrics.Str(since.Format(time.RFC3339Nano))}
			if rows {
				t.Items = []metrics.CandidateCounter{}
				for _, c := range cands.Snapshot() {
					r := metrics.CandidateCounter{CandidateID: c.ID.String(), DeviceID: c.DeviceID, LogTypeID: c.LogTypeID,
						EventsTotal: c.Count, FirstSeen: c.FirstSeen.Format(time.RFC3339Nano), LastSeen: c.LastSeen.Format(time.RFC3339Nano)}
					if c.ModuleValue != nil {
						r.ModuleValue = metrics.Str(strings.ToValidUTF8(*c.ModuleValue, "\uFFFD"))
					}
					if c.ListenerID != "" {
						r.ListenerID = metrics.Str(c.ListenerID)
					}
					if c.Detection.Format != "" {
						conf := c.Detection.Confidence
						r.Format, r.FormatConfidence, r.Signature = metrics.Str(c.Detection.Format), &conf,
							metrics.Str(c.Detection.Signature)
					}
					r.SenderCount = metrics.U64(uint64(c.SenderCount))
					for _, snd := range c.Senders {
						r.Senders = append(r.Senders, metrics.CandidateSender{IP: snd.Addr.Unmap().String(), EventsTotal: snd.Count})
					}
					if q != nil {
						sum := q.CandidateSummary(c.ID)
						r.QuarantinedLines, r.QuarantinedBytes = metrics.U64(uint64(sum.Lines)), metrics.U64(uint64(sum.Bytes))
					}
					t.Items = append(t.Items, r)
				}
			}
			return t
		},
	}
	a.registry.Extras.IO = a.ioMetrics
	if q != nil {
		a.registry.Extras.Quarantine = func() *metrics.QuarantineUsage {
			u := q.Usage()
			out := &metrics.QuarantineUsage{BytesUsed: metrics.U64(uint64(u.BytesUsed)), BytesLimit: metrics.U64(uint64(u.BytesLimit)),
				RetentionSeconds: metrics.U64(uint64(u.Retention / time.Second)), Lines: metrics.U64(uint64(u.Lines)),
				Files: metrics.U64(uint64(u.Files)), WrittenLinesTotal: metrics.U64(u.WrittenLines),
				DeletedLinesTotal: metrics.U64(u.DeletedLines), DeletedBytesTotal: metrics.U64(u.DeletedBytes),
				DroppedTotal: metrics.U64(u.Dropped), ReprocessedLinesTotal: metrics.U64(u.ReprocessedLines)}
			if u.Oldest != 0 {
				out.OldestReceivedAt = metrics.Str(time.UnixMicro(u.Oldest).UTC().Format(time.RFC3339Nano))
			}
			return out
		}
	}
}

// startStore는 store 소비자 런너를 띄운다(D1 산출물 4). Journal을 읽어 ClickHouse에 넣는다.
// 런너는 C3의 것을 그대로 쓴다 — offset 커밋·재시도·배치 규칙이 저장소마다 달라지지 않게 한다.
func (a *App) startStore() error {
	chCfg, enabled, err := clickhouse.LoadConfig(a.cfg.Raw)
	if err != nil || !enabled {
		return err
	}
	chCfg.ObserveInsert = a.registry.Store.Observe
	chCfg.ObserveDisk = func(st clickhouse.DiskStatus) { a.storeDisk.Store(&st) }
	chCfg.EarlyDeleted = &a.storeEarlyDeleted
	a.storeEarlyLimit = chCfg.DiskMaxUsedRatio > 0
	chCfg.Logger = a.log
	chCfg.Modules = liveModules{a.active}
	w, err := clickhouse.New(chCfg)
	if err != nil {
		return err
	}
	// 스키마 적용은 ClickHouse가 떠 있어야 한다. 기동 때 DB가 아직 안 떴으면(전원 복구 뒤 DB가 늦게 뜨는 경우) 기동을 실패시키지
	// 않고 감독이 런너를 열 때마다 다시 시도한다 — 그동안 수신·Journal은 돈다(ST-K4). DDL 파일을 못 읽는 것은 설정 오류라 바로 실패한다.
	var ddl string
	if chCfg.CreateDDL != "" {
		b, rerr := os.ReadFile(chCfg.CreateDDL) // #nosec G304 -- 운영자가 설정으로 준 DDL 파일이다
		if rerr != nil {
			return errors.Join(fmt.Errorf("DDL 파일: %w", rerr), w.Close())
		}
		ddl = string(b)
	}
	schemaReady := false
	ensureSchema := func() error {
		if schemaReady {
			return nil
		}
		if ddl != "" {
			ctx, cancel := context.WithTimeout(context.Background(), time.Minute)
			derr := w.EnsureSchema(ctx, ddl)
			cancel()
			if derr != nil {
				return fmt.Errorf("ClickHouse 스키마 적용: %w", derr)
			}
		}
		schemaReady = true
		a.checkInsertDurability(w)
		return nil
	}
	if serr := ensureSchema(); serr != nil {
		a.log.Warn("ClickHouse에 스키마를 적용하지 못했다. 수신은 계속하고 저장 소비자가 붙을 때 다시 시도한다", "err", serr)
	}
	// 저장 소비자는 감독 아래에서 돈다(ST-K4). DB가 런너의 재시도 상한(약 8분)보다 오래 멈춰 런너가 멈춰도 감독이 새 런너를
	// 열어 커밋된 offset부터 따라잡는다 — ingest를 재기동할 필요가 없다. 첫 런너는 위에서 만든 writer를 쓰고, 다시 띄울 때는
	// 새 writer를 만든다(끝난 런너가 자기 writer를 닫는다). 첫 런너를 여기서 열어 보아 Journal 오류는 기동 실패로 드러낸다.
	// 아래 클로저들은 감독 고루틴 하나에서만 불린다(schemaReady·first를 잠그지 않는 이유).
	first, err := store.NewRunner(a.jcfg, w, store.RunnerConfig{Logger: a.log})
	if err != nil {
		return errors.Join(err, w.Close()) // NewRunner가 실패하면 writer는 호출자가 닫는다
	}
	newRunner := func() (*store.Runner, error) {
		// 스키마 적용은 첫 writer로 한다. writer.Close는 유휴 연결만 닫으므로 첫 런너가 끝난 뒤에도 요청할 수 있다.
		if serr := ensureSchema(); serr != nil {
			return nil, serr
		}
		if first != nil {
			r := first
			first = nil
			return r, nil
		}
		nw, nerr := clickhouse.New(chCfg)
		if nerr != nil {
			return nil, nerr
		}
		r, nerr := store.NewRunner(a.jcfg, nw, store.RunnerConfig{Logger: a.log})
		if nerr != nil {
			return nil, errors.Join(nerr, nw.Close())
		}
		return r, nil
	}
	sup, err := storesup.New(storesup.Config{NewRunner: newRunner, Logger: a.log})
	if err != nil {
		return errors.Join(err, first.Close())
	}
	ctx, cancel := context.WithCancel(context.Background())
	a.store, a.storeCancel, a.storeDone = sup, cancel, make(chan error, 1)
	// 원문 지우기는 첫 writer의 HTTP 클라이언트를 계속 쓴다. writer.Close는 유휴 연결만 닫으므로 그 뒤에도 요청할 수 있다.
	a.rawCleaner = clickhouse.NewRawCleaner(w, func() uint64 {
		m, _ := sup.Metrics()
		return m.CommittedNextOffset
	}, a.log)
	a.goServe(func() error { a.rawCleaner.Run(ctx); return nil })
	// MV 오류는 INSERT를 실패시키지 않는다(writer.go insert) — 빠진 롤업을 여기서 세어 지표·알람으로 알린다.
	a.rollupWatch = clickhouse.NewRollupWatch(w, time.Now(), a.log)
	a.goServe(func() error { a.rollupWatch.Run(ctx); return nil })
	a.registry.Store.Enabled.Store(true)
	go func() {
		// 감독은 ctx가 끝날 때까지 돌아온다. 멈춘 런너의 오류는 감독이 로그에 남기고 다시 띄운다.
		err := safeRun(a.log, "store 소비자 감독", func() error { return sup.Run(ctx) })
		if first != nil {
			// 스키마를 한 번도 적용하지 못한 채 끝났다. 띄우지 못한 첫 런너의 Journal reader·writer를 닫는다.
			err = errors.Join(err, first.Close())
		}
		a.storeDone <- err
	}()
	a.goServe(func() error { a.syncStoreMetrics(ctx); return nil })
	a.log.Info("store 소비자를 띄웠다", "writer", clickhouse.Name, "database", chCfg.Database)
	return nil
}

// checkInsertDurability는 ClickHouse가 INSERT를 디스크에 확정(fsync)하는지 보고, 아니면 경고한다(D7 할 일 4). 기동을 막지는
// 않는다 — 개발·시험 환경은 끈 채로 쓸 수 있다. 확인 자체가 실패해도(권한 등) 경고만 한다.
func (a *App) checkInsertDurability(w *clickhouse.Writer) {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	off, err := w.InsertDurabilityOff(ctx)
	switch {
	case err != nil:
		a.log.Warn("ClickHouse INSERT 확정(fsync) 설정을 확인하지 못했다", "err", err)
	case len(off) > 0:
		a.log.Warn("ClickHouse가 INSERT를 디스크에 확정(fsync)하지 않는다. 전원·OS 장애 때 저장 소비자가 커밋한 구간을 잃을 수 있다 — "+
			"서버 설정 merge_tree에서 켠다(deploy/compose/clickhouse/config/config.d/02-insert-durability.xml)", "off", off)
	}
}

// syncStoreMetrics는 런너 지표를 store_insert 단계로 옮긴다(ctx가 끝날 때까지 1초마다).
func (a *App) syncStoreMetrics(ctx context.Context) {
	t := time.NewTicker(metricsInterval)
	defer t.Stop()
	for {
		m, ok := a.store.Metrics()
		if !ok {
			m.State = store.StateStopped // 아직 런너를 하나도 열지 못했다
		}
		s := &a.registry.Store
		s.Events.Store(m.RecordsWritten)
		s.Dropped.Store(m.RecordsRejected)
		s.Errors.Store(m.Retries)
		s.Batches.Store(m.Batches)
		s.Backpressure.Store(m.State == store.StateRetrying || m.State == store.StateStopped)
		select {
		case <-ctx.Done():
			return
		case <-t.C:
		}
	}
}

// StoreMetrics는 store 소비자 런너의 지표다. 저장을 띄우지 않았으면 ok=false.
func (a *App) StoreMetrics() (store.RunnerMetrics, bool) {
	if a.store == nil {
		return store.RunnerMetrics{}, false
	}
	return a.store.Metrics()
}

// StoreRestarts는 저장 소비자를 다시 띄운 횟수다(시험용). 저장을 띄우지 않았으면 0.
func (a *App) StoreRestarts() uint64 {
	if a.store == nil {
		return 0
	}
	return a.store.Restarts()
}

// goServe는 고루틴을 띄우고 오류를 모은다. Stop이 기다린다.
func (a *App) goServe(fn func() error) {
	a.serveWG.Add(1)
	go func() {
		defer a.serveWG.Done()
		if err := safeRun(a.log, "수신 고루틴", fn); err != nil {
			a.log.Error("수신 고루틴이 오류로 끝났다", "err", err)
			a.errMu.Lock()
			a.errs = append(a.errs, err)
			a.errMu.Unlock()
		}
	}()
}

// Addr는 리스너 id의 실제 주소다(포트 0으로 열었을 때 테스트가 쓴다). 없으면 nil.
func (a *App) Addr(id string) net.Addr {
	if l := a.listeners.get(id); l != nil {
		return l.addr
	}
	return nil
}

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
	// 파이프라인이 막혀 넘기지 못하는 채로 ctx(종료 상한)가 끝나면 수신 ctx를 끊어 종료를 붙잡지 않는다. 설정 따라가기를
	// 기다리기 전에 건다 — 따라가기가 리스너 교체 중이면 그 닫기도 수신 ctx에 막혀 있을 수 있다.
	releaseRecv := context.AfterFunc(ctx, a.recvCancel)
	// 0. 설정 따라가기를 멈춘다(이 뒤로 리스너를 바꾸지 않는다). 교체 중인 닫기는 따라가기 ctx가 끝나 바로 수신을 끊는다.
	a.cancel()
	if a.syncDone != nil {
		<-a.syncDone
	}
	// 1. 새 입력을 막는다. TCP·UDP는 커널 수신 버퍼에 남은 것까지 읽어 파이프라인에 넘긴 뒤, HTTP는 받던 요청을 끝낸 뒤
	// 닫는다(ST-K3).
	errs = append(errs, a.closeAllListeners(ctx))
	releaseRecv()
	a.recvCancel()
	// 2. 받은 배치를 끝까지 append한다. 파싱 일꾼이 격리 묶음을 넘긴 뒤 격리 쓰기를 비운다.
	if a.pipe != nil {
		a.pipe.Close()
	}
	if a.quarantine != nil && a.qCancel != nil {
		a.qCancel()
		<-a.quarantine.Done()
	}
	// 3. 마지막 commit과 close. 오류를 반드시 본다.
	if a.writer != nil {
		if err := a.writer.Close(); err != nil {
			errs = append(errs, fmt.Errorf("journal close: %w", err))
		}
	}
	// 4. store 소비자를 멈춘다. 런너가 Flush → 커밋 → writer Close 순서로 정리한다. 아직 넣지 못한
	// 레코드는 Journal에 남아 다음 기동 때 커밋된 offset부터 다시 넣는다(최소 1회).
	if a.store != nil {
		a.storeCancel()
		if err := <-a.storeDone; err != nil {
			errs = append(errs, fmt.Errorf("store 소비자: %w", err))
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

// ioMetrics는 저장소 디스크 상태와 디스크 상한 삭제 지표다(ops-metrics.yaml IoMetrics, ST-K5). 저장을 띄우지 않았으면 nil.
// 지우기 전 경고는 둘이다: 경고선(기본 80%)을 넘으면 경고 로그, 그리고 이 칸들로 보이는 사용률 = 1 − free ÷ total을 기본 알람
// sys.disk_low(85% 중간)가 본다. 상한을 알람선보다 높게(예: 0.9) 두면 지우기 전에 알람이 먼저 뜬다.
func (a *App) ioMetrics() *metrics.IOMetrics {
	if a.store == nil {
		return nil
	}
	out := &metrics.IOMetrics{}
	if m, ok := a.store.Metrics(); ok {
		out.RetentionDeleteActive = metrics.Bool(m.RetentionActive)
		out.RetentionDeletedBytesTotal = metrics.U64(m.RetentionDeletedBytes)
	}
	if a.storeEarlyLimit {
		// 디스크 상한을 쓸 때만 낸다 — 상한이 없으면 지우는 일도 없어 null(모른다/해당 없음)이다.
		out.StoreRetentionEarlyDeletedDaysTotal = metrics.U64(a.storeEarlyDeleted.Load())
	}
	if a.rollupWatch != nil {
		if n, ok := a.rollupWatch.Total(); ok {
			out.StoreRollupErrorsTotal = metrics.U64(n)
		}
		if v := a.rollupWatch.LastView(); v != "" {
			out.StoreRollupLastErrorView = metrics.Str(v)
		}
	}
	if st := a.storeDisk.Load(); st != nil {
		out.StoreDiskUsedBytes = metrics.U64(st.UsedBytes)
		out.StoreDiskTotalBytes = metrics.U64(st.TotalBytes)
		out.StoreDiskFreeBytes = metrics.U64(st.FreeBytes)
	}
	return out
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
		// 지운 분량·보류(S29). 강제 삭제 레코드 수가 0이 아니면 저장되지 않은 로그를 잃었다(streams.md §3.2).
		SegmentsDeletedBytesTotal:          metrics.U64(wm.SegmentsDeletedBytesTotal),
		SegmentsForceDeletedBytesTotal:     metrics.U64(wm.SegmentsForceDeletedBytesTotal),
		RecordsForceDeletedUnconsumedTotal: metrics.U64(wm.ForceDeletedUnconsumedRecordsTotal),
		HoldBytes:                          metrics.U64(uint64(max(wm.HoldBytes, 0))),
		HoldLimitBytes:                     metrics.U64(uint64(max(wm.HoldLimitBytes, 0))),
		HoldReleased:                       holdReleases(wm.HoldReleasedTotal),
		BytesUsed:                          metrics.U64(uint64(max(stats.BytesUsed, 0))),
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

// maxHoldReleases는 ops-metrics.yaml JournalStream.hold_released maxItems다.
const maxHoldReleases = 256

// holdReleases는 보류 해제 횟수를 계약 모양(소비자·이유 순, 상한 256)으로 바꾼다. 없으면 빈 배열이다 — null이 아니라
// "아직 풀린 적 없음"이다. 소비자 이름은 Journal이 offset 파일 이름(forward-*)으로 정한 것이라 바깥 입력이 아니다.
func holdReleases(totals map[journal.HoldReleaseKey]uint64) []metrics.HoldRelease {
	out := make([]metrics.HoldRelease, 0, min(len(totals), maxHoldReleases))
	for key, total := range totals {
		out = append(out, metrics.HoldRelease{Consumer: key.Consumer, Reason: key.Reason, Total: total})
	}
	sort.Slice(out, func(i, j int) bool {
		if out[i].Consumer != out[j].Consumer {
			return out[i].Consumer < out[j].Consumer
		}
		return out[i].Reason < out[j].Reason
	})
	if len(out) > maxHoldReleases {
		out = out[:maxHoldReleases]
	}
	return out
}

// liveModules는 저장 소비자에게 지금 판의 사용자 모듈을 알려 준다(clickhouse.ModuleSource). 사용자 로그 유형은 실행 중에
// 등록되므로 빌드 표에 없다 — 이것이 없으면 그 레코드는 테이블을 못 찾아 거절된다(H12).
type liveModules struct{ active *live.Active }

func (m liveModules) Generation() uint64 { return m.active.Load().Revision }

func (m liveModules) Module(id uint32) (clickhouse.ModuleShape, bool) {
	// 판 하나의 모듈 수는 콘텐츠 + 사용자 묶음(상한 있음)이라 훑어도 된다. 모듈마다 판마다 한 번만 불린다.
	for _, mod := range m.active.Load().Catalog.Modules {
		if mod.ID != id {
			continue
		}
		cols := make([]schemagen.Column, len(mod.Columns))
		for i := range mod.Columns {
			cols[i] = mod.Columns[i].Column
		}
		return clickhouse.ModuleShape{Key: mod.Key, Category: string(mod.Category), Columns: cols}, true
	}
	return clickhouse.ModuleShape{}, false
}

// safeRun은 fn의 panic을 오류로 바꾸고 스택과 함께 로그에 남긴다. 고루틴 하나의 panic이 프로세스를 로그 없이(표준 오류의
// 스택만 남기고) 끝내지 않게 한다 — 그 고루틴만 멈추고 Stop이 오류를 돌려준다.
func safeRun(log *slog.Logger, what string, fn func() error) (err error) {
	defer func() {
		if p := recover(); p != nil {
			err = fmt.Errorf("%s panic: %v", what, p)
			log.Error("고루틴이 panic으로 멈췄다", "what", what, "panic", fmt.Sprint(p), "stack", string(debug.Stack()))
		}
	}()
	return fn()
}
