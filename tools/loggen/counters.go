// loggen counters — 카운터·상태 로그를 장비·존마다 주기적으로 만든다 (B5).
//
// 이벤트 생성(EPS 비율로 모듈을 섞는다)과 달리 구간(--interval)마다 장비·존 전체의 줄을 한 묶음으로
// 보낸다. 실시간이면 구간 경계마다 보내고, --start/--end면 그 구간을 기다리지 않고 채운다.
// 생성 규칙은 tools/internal/gen/counter.go, 작업 문서는 docs/plan/tasks/B5.md.
package main

import (
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"net/netip"
	"os"
	"strings"
	"sync/atomic"
	"time"

	"github.com/life-coding/clips/tools/internal/cli"
	"github.com/life-coding/clips/tools/internal/gen"
	"github.com/life-coding/clips/tools/internal/logschema"
	"github.com/life-coding/clips/tools/internal/send"
)

// counterOptions는 카운터 전용 명령줄 값이다.
type counterOptions struct {
	cfg       gen.CounterConfig
	deltaUnit string
	sourceIP  string
}

func parseCounterFlags(args []string, stderr io.Writer) (*options, *counterOptions, error) {
	o := &options{}
	co := &counterOptions{cfg: gen.DefaultCounterConfig()}
	def := co.cfg
	fs := flag.NewFlagSet("loggen counters", flag.ContinueOnError)
	fs.SetOutput(stderr)

	fs.StringVar(&o.schemaPath, "schema", "", "log-schema.json 경로 (기본: 내장 사본 → 상위 디렉터리의 schema/log-schema.json)")
	fs.StringVar(&o.modules, "module", "", "카운터 모듈 키를 쉼표로 (기본: 전부)\n예: Attack_Start,Attack_End,bridgePort,dpxStatus")
	fs.DurationVar(&o.duration, "duration", 0, "실시간: 이 시간이 지나면 멈춘다 (예: 10m). 0이면 Ctrl+C까지")
	fs.StringVar(&o.start, "start", "", "과거 구간 시작 (RFC 3339). --end와 함께 쓰면 기다리지 않고 그 구간을 채운다")
	fs.StringVar(&o.end, "end", "", "과거 구간 끝 (RFC 3339)")

	registerTransportFlags(fs, o)
	fs.StringVar(&co.sourceIP, "source-ip", "", "보내는 쪽 IP (비우면 운영체제가 고른다). ingest는 DDOS 장비를 송신 주소로 알아본다")
	registerDeviceTZFlag(fs, o)

	fs.Uint64Var(&o.seed, "seed", 1, "난수 시드. 같은 시드·설정·구간이면 같은 데이터가 나온다")
	fs.StringVar(&o.syslogHeader, "syslog-header", string(gen.HeaderAuto), fmt.Sprintf("RFC 5424 헤더 %v", gen.HeaderModes))
	fs.StringVar(&o.syslogAppName, "syslog-appname", "", "RFC 5424 APP-NAME. 비우면 장비 종류")

	fs.IntVar(&co.cfg.Devices, "devices", def.Devices, fmt.Sprintf("장비 유형마다 만들 장비 수 (1~%d). 이름은 <유형>-01부터", gen.MaxCounterDevices))
	fs.IntVar(&co.cfg.Zones, "zones", def.Zones, fmt.Sprintf("장비 하나의 존·인터페이스 수 (1~%d)", gen.MaxCounterZones))
	fs.DurationVar(&co.cfg.Interval, "interval", def.Interval, "송출 주기 = 카운터 한 줄이 덮는 구간 (초 단위)")
	fs.StringVar(&co.deltaUnit, "delta-unit", string(def.DeltaUnit), "delta_time 칸의 단위 s 또는 ms (로그 정의의 예시가 서로 달라 어플라이언스에서 확인할 값)")
	fs.Int64Var(&co.cfg.BaseBps, "base-bps", def.BaseBps, "존 하나의 평상시 인바운드 bit/s")
	fs.DurationVar(&co.cfg.AttackEvery, "attack-every", def.AttackEvery, "장비 하나의 평균 공격 간격. 0이면 공격 없음 (Attack_Start·Attack_End 모듈이 있을 때만)")
	fs.DurationVar(&co.cfg.AttackMin, "attack-min", def.AttackMin, "공격 하나의 최소 길이")
	fs.DurationVar(&co.cfg.AttackMax, "attack-max", def.AttackMax, "공격 하나의 최대 길이")
	fs.Float64Var(&co.cfg.AttackFactor, "attack-factor", def.AttackFactor, "공격 중 그 존 인바운드 트래픽의 배수")

	fs.DurationVar(&o.progress, "progress", 0, "진행 상황을 이 주기로 표준오류에 쓴다 (예: 30s)")
	fs.BoolVar(&o.jsonOutput, "json", false, "종료 요약을 JSON으로 표준출력에 쓴다")
	fs.BoolVar(&o.printOne, "print-one", false, "한 구간만 만들어 표준출력에 쓰고 끝낸다 (포맷 확인용)")

	fs.Usage = func() {
		cli.Logf(stderr, "loggen counters — 카운터·상태 로그를 장비·존마다 주기적으로 만든다 (작업 B5)\n\n사용법:\n  loggen counters [옵션]\n\n모듈:\n  %s\n\n옵션:\n",
			strings.Join(gen.CounterModules, ", "))
		fs.PrintDefaults()
	}
	if err := fs.Parse(args); err != nil {
		return nil, nil, err
	}
	if fs.NArg() > 0 {
		return nil, nil, fmt.Errorf("남는 인자가 있다: %v", fs.Args())
	}
	co.cfg.DeltaUnit = gen.DeltaUnit(co.deltaUnit)
	if co.sourceIP != "" {
		if _, err := netip.ParseAddr(co.sourceIP); err != nil {
			return nil, nil, fmt.Errorf("--source-ip %q가 IP 주소가 아니다", co.sourceIP)
		}
	}
	return o, co, nil
}

// counterModuleList는 --module을 모듈 목록으로 바꾼다. 비면 gen.CounterModules 전부다.
func counterModuleList(reg *logschema.Registry, list string) ([]*logschema.Module, error) {
	keys := gen.CounterModules
	if strings.TrimSpace(list) != "" {
		keys = strings.Split(list, ",")
	}
	seen := map[string]bool{}
	mods := make([]*logschema.Module, 0, len(keys))
	for _, k := range keys {
		k = strings.TrimSpace(k)
		if k == "" || seen[k] {
			continue
		}
		seen[k] = true
		m, err := reg.Module(k)
		if err != nil {
			return nil, err
		}
		mods = append(mods, m)
	}
	return mods, nil
}

// counterSummary는 --json 종료 요약이다.
type counterSummary struct {
	Ticks           int64               `json:"ticks"`
	Lines           int64               `json:"generated_events_total"`
	Bytes           int64               `json:"generated_bytes_total"`
	SendErrors      int64               `json:"send_errors_total"`
	AttacksStarted  int64               `json:"attacks_started"`
	FirstTickTime   *string             `json:"first_tick_time"`
	LastTickTime    *string             `json:"last_tick_time"`
	ElapsedSeconds  float64             `json:"elapsed_seconds"`
	IntervalSeconds float64             `json:"interval_seconds"`
	HTTP            *send.DeliveryStats `json:"http"`
}

// counterRun은 실행 하나의 상태다. 버퍼는 구간마다 다시 쓴다.
type counterRun struct {
	g      *gen.CounterGenerator
	sink   send.Sink
	buf    []byte
	offs   []int
	frames [][]byte
	sum    counterSummary

	// 진행 표시용. 보내는 goroutine만 쓰고 진행 표시 goroutine이 읽는다.
	progressTicks, progressAttacks atomic.Int64
}

func runCounters(ctx context.Context, args []string, stdout, stderr *os.File) error {
	o, co, err := parseCounterFlags(args, stderr)
	if err != nil {
		return err
	}
	reg, err := o.loadRegistry()
	if err != nil {
		return err
	}
	mods, err := counterModuleList(reg, o.modules)
	if err != nil {
		return err
	}
	opts := gen.DefaultOptions()
	opts.Seed = o.seed
	if opts.DeviceTZ, err = o.deviceZone(); err != nil {
		return err
	}
	opts.SyslogHeader = gen.HeaderMode(o.syslogHeader)
	opts.SyslogAppName = o.syslogAppName
	g, err := gen.NewCounter(mods, co.cfg, opts)
	if err != nil {
		return err
	}
	start, end, err := o.timeRange()
	if err != nil {
		return err
	}
	if o.printOne {
		return printCounterTick(g, start, stdout)
	}

	target, err := o.sendConfig()
	if err != nil {
		return err
	}
	target.LocalAddr = co.sourceIP
	delivery := &send.Delivery{}
	target.Delivery = delivery
	sink, err := send.Open(ctx, target)
	if err != nil {
		return err
	}
	r := &counterRun{
		g:      g,
		sink:   sink,
		offs:   make([]int, 0, g.MaxLinesPerTick()),
		frames: make([][]byte, 0, g.MaxLinesPerTick()),
	}
	r.sum.IntervalSeconds = g.Interval().Seconds()
	began := time.Now()
	if o.progress > 0 {
		go reportCounterProgress(ctx, r, stderr, o.progress)
	}

	if start.IsZero() {
		err = r.realtime(ctx, o.duration)
	} else {
		err = r.backfill(ctx, start, end)
	}
	closeErr := r.close(stderr)
	r.sum.ElapsedSeconds = time.Since(began).Seconds()
	r.sum.AttacksStarted = g.AttacksStarted()
	if target.Kind == send.KindHTTP {
		h := delivery.Snapshot()
		r.sum.HTTP = &h
	}
	if err != nil && !errors.Is(err, context.Canceled) {
		return err
	}
	if closeErr != nil {
		return closeErr
	}
	return writeCounterSummary(r.sum, o.jsonOutput, stdout, stderr)
}

// printCounterTick은 구간 하나를 표준출력에 쓴다. at이 비면 지금 시각을 구간 경계로 내린 값이다.
func printCounterTick(g *gen.CounterGenerator, at time.Time, stdout io.Writer) error {
	if at.IsZero() {
		at = time.Now().Truncate(g.Interval())
	}
	buf, offs := g.AppendTick(nil, nil, at)
	for i, off := range offs {
		end := len(buf)
		if i+1 < len(offs) {
			end = offs[i+1]
		}
		if _, err := fmt.Fprintf(stdout, "%s\n", buf[off:end]); err != nil {
			return fmt.Errorf("표준출력 쓰기: %w", err)
		}
	}
	return nil
}

// realtime은 구간 경계(벽시계)마다 한 구간을 보낸다. 줄의 시각은 그 경계다.
func (r *counterRun) realtime(ctx context.Context, limit time.Duration) error {
	interval := r.g.Interval()
	next := time.Now().Truncate(interval).Add(interval)
	var deadline time.Time
	if limit > 0 {
		deadline = time.Now().Add(limit)
	}
	timer := time.NewTimer(time.Until(next))
	defer timer.Stop()
	for {
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-timer.C:
		}
		if !deadline.IsZero() && next.After(deadline) {
			return nil
		}
		r.emit(ctx, next)
		next = next.Add(interval)
		timer.Reset(time.Until(next))
	}
}

// backfill은 (start, end] 구간을 기다리지 않고 채운다. 줄의 시각은 각 구간의 끝이다.
func (r *counterRun) backfill(ctx context.Context, start, end time.Time) error {
	interval := r.g.Interval()
	for t := start.Add(interval); !t.After(end); t = t.Add(interval) {
		if err := ctx.Err(); err != nil {
			return err
		}
		r.emit(ctx, t)
	}
	return nil
}

// emit은 구간 하나를 만들어 한 배치로 보낸다.
func (r *counterRun) emit(ctx context.Context, at time.Time) {
	r.buf, r.offs = r.g.AppendTick(r.buf[:0], r.offs[:0], at)
	r.progressTicks.Store(r.g.Ticks())
	r.progressAttacks.Store(r.g.AttacksStarted())
	// 프레임은 생성이 끝난 뒤에 자른다. 생성 중 buf가 늘면 먼저 자른 조각이 옛 배열을 가리킨다.
	r.frames = r.frames[:0]
	for i, off := range r.offs {
		end := len(r.buf)
		if i+1 < len(r.offs) {
			end = r.offs[i+1]
		}
		r.frames = append(r.frames, r.buf[off:end])
	}
	n, b, err := r.sink.SendBatch(ctx, r.frames)
	r.sum.Ticks++
	r.sum.Lines += int64(n)
	r.sum.Bytes += b
	if err != nil && ctx.Err() == nil {
		// 전송 실패는 치명적이지 않다. 다음 구간을 계속 보내고 수를 요약에 남긴다(B1과 같다).
		r.sum.SendErrors++
	}
	ts := at.UTC().Format(time.RFC3339)
	if r.sum.FirstTickTime == nil {
		r.sum.FirstTickTime = &ts
	}
	r.sum.LastTickTime = &ts
}

// close는 HTTP 재시도 버퍼를 비우고 Sink를 닫는다.
func (r *counterRun) close(stderr io.Writer) error {
	if f, ok := r.sink.(send.Flusher); ok {
		ctx, cancel := context.WithTimeout(context.Background(), f.DrainTimeout())
		n, b, err := f.Flush(ctx)
		cancel()
		r.sum.Lines += int64(n)
		r.sum.Bytes += b
		if err != nil {
			cli.Logf(stderr, "남은 줄 보내기: %v\n", err)
		}
	}
	if err := r.sink.Close(); err != nil {
		return fmt.Errorf("전송 닫기: %w", err)
	}
	return nil
}

// reportCounterProgress는 진행 상황을 알린다. ctx가 끝나면 돌아온다.
func reportCounterProgress(ctx context.Context, r *counterRun, stderr io.Writer, every time.Duration) {
	ticker := time.NewTicker(every)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			cli.Logf(stderr, "[counters] 구간=%d 공격=%d\n", r.progressTicks.Load(), r.progressAttacks.Load())
		}
	}
}

func writeCounterSummary(s counterSummary, asJSON bool, stdout, stderr io.Writer) error {
	if asJSON {
		enc := json.NewEncoder(stdout)
		enc.SetIndent("", "  ")
		if err := enc.Encode(s); err != nil {
			return fmt.Errorf("요약 출력: %w", err)
		}
		return nil
	}
	cli.Logf(stderr, "끝: 구간=%d 줄=%d 바이트=%d 공격=%d 전송실패=%d 소요=%.1fs\n",
		s.Ticks, s.Lines, s.Bytes, s.AttacksStarted, s.SendErrors, s.ElapsedSeconds)
	return nil
}
