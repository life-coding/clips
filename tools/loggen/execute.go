// 설정을 실제 실행으로 옮기는 부분.
package main

import (
	"context"
	"encoding/json"
	"fmt"
	"net"
	"os"
	"strconv"
	"strings"
	"time"

	"github.com/life-coding/clips/tools/internal/cli"
	"github.com/life-coding/clips/tools/internal/gen"
	"github.com/life-coding/clips/tools/internal/ingestapi"
	"github.com/life-coding/clips/tools/internal/loadgen"
	"github.com/life-coding/clips/tools/internal/send"
)

// execute는 설정을 검증하고 부하를 돌린다.
func execute(ctx context.Context, o *options, stdout, stderr *os.File) error {
	reg, err := o.loadRegistry()
	if err != nil {
		return err
	}
	mix, err := cli.ParseModuleMix(reg, o.modules, o.mix)
	if err != nil {
		return err
	}
	genOpts, err := o.genOptions()
	if err != nil {
		return err
	}

	if o.printOne {
		return printSamples(mix, genOpts, stdout)
	}

	target, err := o.sendConfig()
	if err != nil {
		return err
	}
	if o.burst < loadgen.BurstAuto {
		return fmt.Errorf("--burst는 -1(자동), 0(없음) 또는 양수다: %d", o.burst)
	}
	cfg := loadgen.Config{
		Mix:         mix.Mix,
		GenOptions:  genOpts,
		Target:      target,
		TargetEPS:   o.eps,
		Unlimited:   o.eps == 0,
		BurstEvents: o.burst,
		BatchSize:   o.batchSize,
		Workers:     o.workers,
		Count:       o.count,
		Duration:    o.duration,
		APIModules:  mix.APIModules,
	}
	if cfg.TimeStart, cfg.TimeEnd, err = o.timeRange(); err != nil {
		return err
	}

	runner := loadgen.New()

	var control *loadgen.ControlServer
	if o.controlAddr != "" {
		// 모듈을 직접 지정하지 않았는데 기본 구성이 제어 API로 표현할 수
		// 없으면(Aips_Event의 logId가 숫자가 아니다) 표현할 수 있는 모듈만
		// 남긴다. 그러지 않으면 --control-addr를 기본값으로 쓰는 것 자체가
		// 실패한다. 직접 지정한 구성은 손대지 않고 그대로 거절한다 —
		// 요청한 것과 다른 것을 생성하면 안 된다.
		if cfg.APIModules == nil && o.modules == "" && o.mix == "" {
			fallback, dropped, ferr := cli.ControlRepresentableMix(reg)
			if ferr != nil {
				return ferr
			}
			cli.Logf(stderr, "제어 API: 기본 구성에서 %v를 뺐다. "+
				"module_id가 숫자가 아니어서 명세(LoadgenModule.module_id: integer)로 표현할 수 없다. "+
				"이 모듈을 생성하려면 --control-addr 없이 --mix로 지정한다\n", dropped)
			cfg.Mix, cfg.APIModules = fallback.Mix, fallback.APIModules
		}
		control, err = loadgen.NewControlServer(runner, reg, cfg, o.controlAddr)
		if err != nil {
			return err
		}
		if err := control.Listen(o.controlAddr); err != nil {
			return err
		}
		control.Serve()
		cli.Logf(stderr, "제어 API: http://%s%s\n", control.Addr(), loadgen.ControlPath)
		defer func() {
			if cerr := control.Close(); cerr != nil {
				cli.Logf(stderr, "제어 API 종료: %v\n", cerr)
			}
		}()
	}

	// 제어 API만 열고 기다리는 모드: --eps를 주지 않고 --control-addr만 주면
	// 콘솔이 start를 보낼 때까지 생성을 시작하지 않는다.
	if control == nil || o.eps != 0 || o.duration != 0 || o.count != 0 {
		if err := runner.Start(ctx, cfg); err != nil {
			return err
		}
	}

	if o.progress > 0 {
		// ctx가 끝나면 끝나는 goroutine이다.
		go reportProgress(ctx, runner, stderr, o.progress)
	}

	if control != nil {
		<-ctx.Done() // Ctrl+C나 SIGTERM까지 제어 API를 열어 둔다
	} else if err := runner.Wait(ctx); err != nil && ctx.Err() == nil {
		return err
	}
	// 신호로 끊긴 경우를 포함해 항상 정리한다. 요약은 그 뒤에 출력한다.
	stopCtx, cancel := context.WithTimeout(context.Background(), stopTimeout)
	defer cancel()
	if err := runner.Stop(stopCtx); err != nil {
		cli.Logf(stderr, "정지 대기 중 끊겼다: %v\n", err)
	}

	return writeSummary(runner.Snapshot(), o, stdout, stderr)
}

// stopTimeout은 정지 후 워커가 끝나길 기다리는 시간이다. 배치 하나를 보내고
// 버퍼를 비우는 데 충분하다.
const stopTimeout = 10 * time.Second

// printSamples는 모듈마다 한 줄씩 만들어 보여 준다.
//
// 포맷을 눈으로 확인하거나 수신 측 파서에 붙여 보는 데 쓴다.
func printSamples(mix cli.ModuleMix, opts gen.Options, stdout *os.File) error {
	for _, mw := range mix.Mix {
		g, err := gen.New([]gen.ModuleWeight{{Module: mw.Module, Weight: 1}}, opts)
		if err != nil {
			return err
		}
		line := g.Append(nil, 1, time.Now())
		if _, err := fmt.Fprintf(stdout, "%s\t%s\n", mw.Module.Key, line); err != nil {
			return fmt.Errorf("표준출력 쓰기: %w", err)
		}
	}
	return nil
}

// reportProgress는 진행 상황을 주기적으로 알린다. ctx가 끝나면 돌아온다.
func reportProgress(ctx context.Context, runner *loadgen.Runner, stderr *os.File, every time.Duration) {
	ticker := time.NewTicker(every)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			s := runner.Snapshot()
			eps := "모름"
			if s.ActualEPSValid {
				eps = strconv.FormatFloat(s.ActualEPS, 'f', 0, 64)
			}
			cli.Logf(stderr, "[%s] 건수=%d 바이트=%d 실제EPS=%s 전송실패=%d\n",
				s.State, s.Events, s.Bytes, eps, s.SendErrors)
		}
	}
}

// summary는 --json이 출력하는 요약이다. bench 리포트와 같은 이름을 쓴다.
type summary struct {
	State                string   `json:"state"`
	TargetEPS            *int64   `json:"target_eps"`
	ActualEPS            *float64 `json:"actual_eps"`
	GeneratedEventsTotal int64    `json:"generated_events_total"`
	GeneratedBytesTotal  int64    `json:"generated_bytes_total"`
	SendErrorsTotal      int64    `json:"send_errors_total"`
	ElapsedSeconds       float64  `json:"elapsed_seconds"`
	BytesPerEvent        *float64 `json:"bytes_per_event"`
	// HTTP는 HTTP 수집 응답에서 읽은 결과다. HTTP가 아니면 null이다.
	HTTP *send.DeliveryStats `json:"http"`
	// Stream은 TCP·TLS 전송의 느린 쓰기·재연결·잘린 프레임·끝내 못 보낸 건수다.
	// TCP·TLS가 아니면 null이다. generated_events_total은 끝까지 나간 이벤트만 센다.
	Stream *send.StreamStats `json:"stream"`
}

func writeSummary(s loadgen.Stats, o *options, stdout, stderr *os.File) error {
	out := summary{
		State:                string(s.State),
		GeneratedEventsTotal: s.Events,
		GeneratedBytesTotal:  s.Bytes,
		SendErrorsTotal:      s.SendErrors,
		ElapsedSeconds:       s.Elapsed.Seconds(),
		HTTP:                 s.HTTP,
		Stream:               s.Stream,
	}
	if !s.Unlimited && s.Configured {
		out.TargetEPS = &s.TargetEPS
	}
	if s.ActualEPSValid {
		out.ActualEPS = &s.ActualEPS
	}
	if s.Events > 0 {
		perEvent := float64(s.Bytes) / float64(s.Events)
		out.BytesPerEvent = &perEvent
	}

	if o.jsonOutput {
		enc := json.NewEncoder(stdout)
		enc.SetIndent("", "  ")
		if err := enc.Encode(out); err != nil {
			return fmt.Errorf("요약 출력: %w", err)
		}
		return nil
	}

	eps := "모름"
	if out.ActualEPS != nil {
		eps = strconv.FormatFloat(*out.ActualEPS, 'f', 0, 64)
	}
	perEvent := "모름"
	if out.BytesPerEvent != nil {
		perEvent = strconv.FormatFloat(*out.BytesPerEvent, 'f', 1, 64)
	}
	cli.Logf(stderr, "끝: 상태=%s 건수=%d 바이트=%d 평균EPS=%s 이벤트당바이트=%s 전송실패=%d 소요=%.1fs\n",
		out.State, out.GeneratedEventsTotal, out.GeneratedBytesTotal, eps, perEvent,
		out.SendErrorsTotal, out.ElapsedSeconds)
	if h := out.HTTP; h != nil {
		cli.Logf(stderr, "HTTP: 받음=%d 거절=%d%s 길이초과미전송=%d 버퍼넘침버림=%d 재전송안함=%d "+
			"재전송=%d 역압=%d 종료시미전송=%d 응답해석실패=%d\n",
			h.Accepted, h.Rejected, formatReasons(*h), h.OversizeDropped, h.RetryBufferDropped,
			h.NotRetried, h.Retries, h.Backpressure, h.UnsentAtClose, h.BadResponses)
	}
	if st := out.Stream; st != nil {
		cli.Logf(stderr, "TCP: 느린쓰기=%d 재시도=%d 재연결=%d 잘린프레임=%d 끝내못보낸건수=%d\n",
			st.SlowWrites, st.Retries, st.Reconnects, st.TruncatedFrames, st.FailedEvents)
	}
	if s.Error != "" {
		cli.Logf(stderr, "오류: %s\n", s.Error)
	}
	return nil
}

// formatReasons는 사유별 거절 수를 " (사유=수, ...)"로 만든다. 없으면 빈 문자열이다.
// 사유 이름은 send.Delivery가 [a-z0-9_]로 다듬은 값이라 그대로 찍어도 된다.
func formatReasons(h send.DeliveryStats) string {
	keys := h.SortedReasons()
	if len(keys) == 0 {
		return ""
	}
	parts := make([]string, 0, len(keys))
	for _, k := range keys {
		parts = append(parts, k+"="+strconv.FormatInt(h.RejectedByReason[k], 10))
	}
	return " (" + strings.Join(parts, ", ") + ")"
}

// genOptions는 분포 설정을 만든다.
func (o *options) genOptions() (gen.Options, error) {
	opts := gen.DefaultOptions()
	opts.Seed = o.seed
	zone, err := o.deviceZone()
	if err != nil {
		return opts, err
	}
	opts.DeviceTZ = zone
	opts.IPCardinality = o.ipCardinality
	opts.ZipfS = o.zipfS
	opts.UserCardinality = o.userCardinality
	opts.DomainCardinality = o.domainCardinality
	opts.DeviceCardinality = o.deviceCardinality
	opts.SessionCardinality = o.sessionCardinality
	opts.PortRandomRatio = o.portRandomRatio
	opts.SyslogHeader = gen.HeaderMode(o.syslogHeader)
	opts.SyslogAppName = o.syslogAppName
	opts.ProbeTrailer = o.probeTrailer

	if opts.Ports, err = cli.ParseWeighted(o.ports); err != nil {
		return opts, fmt.Errorf("--ports: %w", err)
	}
	if opts.Countries, err = cli.ParseWeighted(o.countries); err != nil {
		return opts, fmt.Errorf("--countries: %w", err)
	}
	if opts.Actions, err = cli.ParseWeighted(o.actions); err != nil {
		return opts, fmt.Errorf("--actions: %w", err)
	}
	return opts, nil
}

// sendConfig는 전송 설정을 만든다.
func (o *options) sendConfig() (send.Config, error) {
	kind := send.Kind(o.proto)
	if o.outPath != "" {
		kind = send.KindFile
	}
	cfg := send.Config{
		Kind:          kind,
		LocalAddr:     o.sourceIP,
		FilePath:      o.outPath,
		Framing:       send.Framing(o.tcpFraming),
		TLSCAFile:     o.tlsCAFile,
		TLSServerName: o.tlsName,
		HTTPScheme:    o.httpScheme,
		HTTPPath:      o.httpPath,
		HTTPBody:      send.BodyKind(o.httpBody),
		HTTPGzip:      o.httpGzip,
		HTTPLimits: ingestapi.Limits{
			MaxRequestBytes: o.httpMaxRequestBytes,
			MaxLines:        o.httpMaxLines,
			MaxLineBytes:    o.httpMaxLineBytes,
		},
		HTTPRetryBufferBytes: o.httpRetryBuffer,
		StallTimeout:         o.stallTimeout,
		BatchTimeout:         o.batchTimeout,
		MaxReconnects:        o.maxReconnects,
	}
	if o.stallTimeout <= 0 || o.batchTimeout <= 0 || o.maxReconnects < 0 {
		return cfg, fmt.Errorf("--stall-timeout·--batch-timeout은 0보다 커야 하고 --max-reconnects는 0 이상이어야 한다")
	}
	if o.httpTokenEnv != "" {
		tok, ok := os.LookupEnv(o.httpTokenEnv)
		if !ok || tok == "" {
			return cfg, fmt.Errorf("--http-token-env: 환경 변수 %s가 비어 있다", o.httpTokenEnv)
		}
		// 헤더에 그대로 들어가므로 줄바꿈 같은 글자를 막는다(헤더 주입). 장비 토큰은 base64url 43자다.
		for _, c := range tok {
			if c <= ' ' || c > '~' {
				return cfg, fmt.Errorf("--http-token-env: 환경 변수 %s의 값에 출력할 수 없는 글자가 있다", o.httpTokenEnv)
			}
		}
		cfg.HTTPToken = tok
	}
	if o.maxReconnects == 0 {
		cfg.MaxReconnects = -1 // send.Config에서 0은 "기본값"이다. 0을 준 사람은 재연결을 끄려는 것이다
	}
	if o.httpMaxRequestBytes < 1 || o.httpMaxLines < 1 || o.httpMaxLineBytes < 1 || o.httpRetryBuffer < 1 {
		return cfg, fmt.Errorf("--http-max-*와 --http-retry-buffer는 1 이상이어야 한다")
	}
	if kind == send.KindFile {
		return cfg, nil
	}

	host, portText, err := net.SplitHostPort(o.addr)
	if err != nil {
		return cfg, fmt.Errorf("--addr %q를 host:port로 읽을 수 없다: %w", o.addr, err)
	}
	port, err := strconv.Atoi(portText)
	if err != nil || port < 1 || port > 65535 {
		return cfg, fmt.Errorf("--addr의 포트 %q가 1~65535가 아니다", portText)
	}
	cfg.Host, cfg.Port = host, port
	return cfg, nil
}

// timeRange는 --start/--end를 읽는다. 둘 다 비어 있으면 영 값을 돌려준다.
func (o *options) timeRange() (time.Time, time.Time, error) {
	var zero time.Time
	if o.start == "" && o.end == "" {
		return zero, zero, nil
	}
	start, err := parseTime(o.start, "--start")
	if err != nil {
		return zero, zero, err
	}
	end, err := parseTime(o.end, "--end")
	if err != nil {
		return zero, zero, err
	}
	return start, end, nil
}

func parseTime(s, flagName string) (time.Time, error) {
	if s == "" {
		return time.Time{}, fmt.Errorf("%s가 필요하다 (RFC 3339)", flagName)
	}
	// 시각 표기는 RFC 3339 UTC다 (spec/openapi/common.yaml §3).
	t, err := time.Parse(time.RFC3339, s)
	if err != nil {
		return time.Time{}, fmt.Errorf("%s %q를 RFC 3339로 읽을 수 없다: %w", flagName, s, err)
	}
	return t.UTC(), nil
}
