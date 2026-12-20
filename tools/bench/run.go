// bench run: 시나리오 하나를 돌려 리포트를 만든다.
package main

import (
	"context"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"time"

	"github.com/life-coding/clips/tools/internal/cli"
	"github.com/life-coding/clips/tools/internal/loadgen"
	"github.com/life-coding/clips/tools/internal/logschema"
	"github.com/life-coding/clips/tools/internal/queryset"
	"github.com/life-coding/clips/tools/internal/recv"
	"github.com/life-coding/clips/tools/internal/report"
	"github.com/life-coding/clips/tools/internal/send"
)

// runScenario는 시나리오를 돌리고 리포트를 돌려준다.
//
// 수신기를 함께 띄우는 시나리오면 생성기보다 먼저 띄우고 나중에 닫는다.
// ctx가 끝나면 그때까지의 측정으로 리포트를 만든다(Ctrl+C로 끊어도 결과가 남는다).
func runScenario(ctx context.Context, sc *Scenario, reg *logschema.Registry, stderr *os.File) (*report.Report, error) {
	mix, err := cli.ParseModuleMix(reg, "", sc.Load.Modules)
	if err != nil {
		return nil, err
	}
	genOpts, err := sc.Load.genOptions()
	if err != nil {
		return nil, err
	}
	target, err := sc.Target.sendConfig()
	if err != nil {
		return nil, err
	}

	var (
		counter *recv.Counter
		server  *recv.Server
	)
	if sc.Sink.Enabled {
		counter = recv.NewCounter()
		server, err = recv.NewServer(sc.Sink.recvConfig(), counter)
		if err != nil {
			return nil, err
		}
		if err := server.Start(ctx); err != nil {
			return nil, err
		}
		defer func() {
			if cerr := server.Close(); cerr != nil {
				cli.Logf(stderr, "수신기 종료: %v\n", cerr)
			}
		}()
		cli.Logf(stderr, "수신기: %s %s\n", sc.Sink.Protocol, server.Addr())
	}

	runner := loadgen.New()
	cfg := loadgen.Config{
		Mix:         mix.Mix,
		GenOptions:  genOpts,
		Target:      target,
		TargetEPS:   sc.Load.TargetEPS,
		Unlimited:   sc.Load.Unlimited,
		BurstEvents: sc.Load.BurstEvents,
		BatchSize:   sc.Load.BatchSize,
		Workers:     sc.Load.Workers,
		Duration:    sc.duration(),
		APIModules:  mix.APIModules,
	}
	startedAt := time.Now()
	if err := runner.Start(ctx, cfg); err != nil {
		return nil, err
	}

	// 준비 구간이 지난 뒤의 값만 측정에 넣는다. 그래서 준비 구간이 끝나는
	// 시점의 누적값을 기준점으로 잡아 둔다.
	var warmupLoad loadgen.Stats
	var warmupSink recv.Stats
	if w := sc.warmup(); w > 0 {
		if !sleepCtx(ctx, w) {
			cli.Logf(stderr, "준비 구간에서 끊겼다\n")
		}
		warmupLoad = runner.Snapshot()
		if counter != nil {
			warmupSink = counter.Snapshot()
		}
		cli.Logf(stderr, "준비 구간 끝: 건수=%d\n", warmupLoad.Events)
	}

	measureStart := time.Now()
	if counter != nil {
		// ctx가 끝나면 끝나는 goroutine이다. EPS 표본이 없으면 수신 EPS가
		// 영원히 "모름"으로 남는다.
		go sampleSinkRate(ctx, counter)
	}
	if err := runner.Wait(ctx); err != nil && !errors.Is(err, context.Canceled) && !errors.Is(err, context.DeadlineExceeded) {
		return nil, err
	}
	stopCtx, cancel := context.WithTimeout(context.Background(), stopTimeout)
	defer cancel()
	if err := runner.Stop(stopCtx); err != nil {
		cli.Logf(stderr, "정지 대기 중 끊겼다: %v\n", err)
	}
	// 남은 데이터그램이 수신기에 닿을 시간을 준다. 이 시간을 주지 않으면
	// 마지막 배치가 유실로 잡힌다.
	_ = sleepCtx(context.Background(), sinkDrainWait)

	finishedAt := time.Now()
	loadStats := runner.Snapshot()

	rep := &report.Report{
		SchemaVersion:  report.SchemaVersion,
		Scenario:       sc.Name,
		Description:    sc.Description,
		Tool:           "bench",
		StartedAt:      report.FormatTime(startedAt),
		FinishedAt:     report.FormatTime(finishedAt),
		DurationSecond: finishedAt.Sub(measureStart).Seconds(),
		Load:           buildLoadReport(sc, target, loadStats, warmupLoad, finishedAt.Sub(measureStart)),
		Process:        report.CollectProcess(),
		Disk:           report.CollectDisk(),
		Queries:        runQueries(ctx, sc),
	}
	if counter != nil {
		rep.Sink = buildSinkReport(counter.Snapshot(), warmupSink, finishedAt.Sub(measureStart))
	}
	return rep, nil
}

// stopTimeout은 정지 후 워커가 끝나길 기다리는 시간이다.
const stopTimeout = 10 * time.Second

// sinkDrainWait은 전송을 멈춘 뒤 남은 패킷이 수신기에 닿을 시간이다.
// 로컬 루프백에서 1ms 아래이지만 여유를 둔다.
const sinkDrainWait = 300 * time.Millisecond

// sinkRateInterval은 수신 EPS 표본 간격이다.
const sinkRateInterval = 500 * time.Millisecond

func sampleSinkRate(ctx context.Context, counter *recv.Counter) {
	ticker := time.NewTicker(sinkRateInterval)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case now := <-ticker.C:
			counter.SampleRate(now)
		}
	}
}

func sleepCtx(ctx context.Context, d time.Duration) bool {
	timer := time.NewTimer(d)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return false
	case <-timer.C:
		return true
	}
}

func buildLoadReport(sc *Scenario, target send.Config,
	stats, warmup loadgen.Stats, measured time.Duration) report.Load {
	events := stats.Events - warmup.Events
	bytes := stats.Bytes - warmup.Bytes

	out := report.Load{
		Modules:              sc.Load.Modules,
		Target:               describeTarget(target),
		Workers:              sc.Load.Workers,
		BatchSize:            sc.Load.BatchSize,
		Seed:                 sc.Load.Seed,
		GeneratedEventsTotal: events,
		GeneratedBytesTotal:  bytes,
		SendErrorsTotal:      stats.SendErrors - warmup.SendErrors,
	}
	if stats.HTTP != nil {
		var base send.DeliveryStats
		if warmup.HTTP != nil {
			base = *warmup.HTTP
		}
		d := stats.HTTP.Sub(base)
		out.HTTP = &d
	}
	if stats.Stream != nil {
		var base send.StreamStats
		if warmup.Stream != nil {
			base = *warmup.Stream
		}
		d := stats.Stream.Sub(base)
		out.Stream = &d
	}
	if !sc.Load.Unlimited {
		eps := sc.Load.TargetEPS
		out.TargetEPS = &eps
	}
	if measured > 0 {
		eps := float64(events) / measured.Seconds()
		out.ActualEPS = &eps
	}
	if events > 0 {
		perEvent := float64(bytes) / float64(events)
		out.BytesPerEvent = &perEvent
	}
	return out
}

func describeTarget(cfg send.Config) string {
	if cfg.Kind == send.KindFile {
		return fmt.Sprintf("file %s", cfg.FilePath)
	}
	return fmt.Sprintf("%s %s:%d", cfg.Kind, cfg.Host, cfg.Port)
}

func buildSinkReport(stats, warmup recv.Stats, measured time.Duration) *report.Sink {
	frames := stats.Frames - warmup.Frames
	out := &report.Sink{
		FramesTotal:    frames,
		BytesTotal:     stats.Bytes - warmup.Bytes,
		MalformedTotal: stats.Malformed - warmup.Malformed,
		RejectedTotal:  stats.Rejected - warmup.Rejected,
	}
	if measured > 0 {
		eps := float64(frames) / measured.Seconds()
		out.AverageEPS = &eps
	}
	if stats.LossValid {
		// 유실은 전체 실행 기준이다. 준비 구간만 빼면 순번 공간이 어긋난다.
		lost, ratio := stats.Lost, stats.LossRatio
		out.LostFrames, out.LossRatio = &lost, &ratio
	}
	if stats.Latency.Count > 0 {
		out.LatencyP50Ms = toMillis(stats.Latency.P50)
		out.LatencyP95Ms = toMillis(stats.Latency.P95)
		out.LatencyP99Ms = toMillis(stats.Latency.P99)
	}
	return out
}

func toMillis(d time.Duration) *float64 {
	v := float64(d) / float64(time.Millisecond)
	return &v
}

// runQueries는 쿼리 세트를 돌린다.
//
// v0의 Runner는 ErrNotImplemented만 돌려준다. 흐름 I가 Runner를 바꿔 끼운다
// (docs/plan/tasks/B1.md §범위 밖).
func runQueries(ctx context.Context, sc *Scenario) []report.Query {
	specs := queryset.Set
	if len(sc.Queries.IDs) > 0 {
		wanted := make(map[string]bool, len(sc.Queries.IDs))
		for _, id := range sc.Queries.IDs {
			wanted[id] = true
		}
		specs = nil
		for _, s := range queryset.Set {
			if wanted[string(s.ID)] {
				specs = append(specs, s)
			}
		}
	}
	if !sc.Queries.Enabled {
		out := make([]report.Query, 0, len(specs))
		for _, s := range specs {
			out = append(out, report.Query{
				ID: string(s.ID), Kind: string(s.Kind),
				Status: report.QueryNotImplemented,
				Note:   "시나리오의 queries.enabled가 false다",
			})
		}
		return out
	}

	iterations := sc.Queries.Iterations
	if iterations < 1 {
		iterations = 1
	}
	runner := queryset.NotImplemented()
	out := make([]report.Query, 0, len(specs))
	for _, s := range specs {
		result, err := runner.Run(ctx, s, iterations)
		q := report.Query{ID: string(s.ID), Kind: string(s.Kind), Samples: result.Samples}
		switch {
		case errors.Is(err, queryset.ErrNotImplemented):
			q.Status = report.QueryNotImplemented
			q.Note = err.Error()
		case err != nil:
			q.Status = report.QueryFailed
			q.Note = err.Error()
		default:
			q.Status = report.QueryOK
			q.P50Ms, q.P95Ms, q.P99Ms = toMillis(result.P50), toMillis(result.P95), toMillis(result.P99)
		}
		out = append(out, q)
	}
	return out
}

// writeReport는 리포트를 JSON과 Markdown으로 저장한다.
//
// 파일 이름은 시나리오 이름에서 만든다. 경로 조작을 막기 위해 디렉터리
// 구분자를 걷어낸다 (docs/coding-rules.md §3.1).
func writeReport(rep *report.Report, outDir string) (string, string, error) {
	if err := os.MkdirAll(outDir, reportDirPerm); err != nil {
		return "", "", fmt.Errorf("출력 디렉터리 %s 만들기: %w", outDir, err)
	}
	base := safeFileName(rep.Scenario)
	jsonPath := filepath.Join(outDir, base+".json")
	mdPath := filepath.Join(outDir, base+".md")

	if err := writeFile(jsonPath, rep.WriteJSON); err != nil {
		return "", "", err
	}
	if err := writeFile(mdPath, rep.WriteMarkdown); err != nil {
		return "", "", err
	}
	return jsonPath, mdPath, nil
}

// reportDirPerm은 리포트 디렉터리 권한이다. 측정 결과를 다른 사용자가 읽을
// 이유가 없다(gosec G301은 0750 이하를 요구한다).
const reportDirPerm = 0o750

// writeFile은 리포트 파일 하나를 쓴다.
//
// path는 writeReport가 outDir와 safeFileName으로 조립한 값이다. 시나리오
// 이름에서 디렉터리 구분자를 걷어냈으므로 outDir 밖으로 나갈 수 없다.
func writeFile(path string, write func(io.Writer) error) error {
	f, err := os.Create(path) //nolint:gosec // G304: safeFileName으로 걸러 outDir 안에서 조립한 경로다
	if err != nil {
		return fmt.Errorf("%s 만들기: %w", path, err)
	}
	if err := write(f); err != nil {
		// 쓰기가 이미 실패했다. Close 오류는 그 원인을 덮을 뿐이다.
		_ = f.Close() //nolint:errcheck // 위 주석 참고
		return err
	}
	if err := f.Close(); err != nil {
		return fmt.Errorf("%s 닫기: %w", path, err)
	}
	return nil
}

// safeFileName은 시나리오 이름을 파일 이름으로 쓸 수 있게 만든다.
func safeFileName(name string) string {
	out := make([]byte, 0, len(name))
	for i := 0; i < len(name); i++ {
		c := name[i]
		switch {
		case c >= 'a' && c <= 'z', c >= 'A' && c <= 'Z', c >= '0' && c <= '9', c == '-', c == '_':
			out = append(out, c)
		default:
			out = append(out, '-')
		}
	}
	if len(out) == 0 {
		return "report"
	}
	return string(out)
}
