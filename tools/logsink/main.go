// logsink는 로그를 받아 건수·EPS·유실·지연을 센다. loggen -> logsink 왕복으로
// 생성기 자체의 상한을 먼저 재는 것이 주 용도다 (작업 B1 §logsink).
//
// 느린 대상·실패하는 대상 흉내(--delay, --fail-rate)는 forwarder 시험용이다.
// 사용법은 tools/README.md를 본다.
package main

import (
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"net/http"
	"os"
	"os/signal"
	"strconv"
	"syscall"
	"time"

	"github.com/life-coding/clips/tools/internal/cli"
	"github.com/life-coding/clips/tools/internal/ingestapi"
	"github.com/life-coding/clips/tools/internal/opsapi"
	"github.com/life-coding/clips/tools/internal/recv"
)

func main() {
	if err := run(os.Args[1:], os.Stdout, os.Stderr); err != nil {
		if errors.Is(err, flag.ErrHelp) {
			return
		}
		cli.Logf(os.Stderr, "logsink: %v\n", err)
		os.Exit(1)
	}
}

type options struct {
	proto      string
	bind       string
	framing    string
	tlsCert    string
	tlsKey     string
	tlsCertOut string
	delay      time.Duration
	failRate   float64
	httpPath   string
	failStatus int
	failFirst  int
	partial    int
	retryAfter time.Duration
	maxReqB    int
	maxLines   int
	maxLineB   int

	duration      time.Duration
	statsInterval time.Duration
	jsonOutput    bool
}

func run(args []string, stdout, stderr *os.File) error {
	o := &options{}
	fs := flag.NewFlagSet("logsink", flag.ContinueOnError)
	fs.SetOutput(stderr)
	fs.StringVar(&o.proto, "proto", string(opsapi.ProtocolUDP), fmt.Sprintf("수신 프로토콜 %v", opsapi.Protocols))
	fs.StringVar(&o.bind, "addr", "127.0.0.1:5514", "바인드 host:port")
	fs.StringVar(&o.framing, "tcp-framing", string(recv.FramingAuto), fmt.Sprintf("TCP·TLS 프레이밍 %v (RFC 6587)", recv.Framings))
	fs.StringVar(&o.tlsCert, "tls-cert", "", "TLS 인증서 PEM. 비우면 자체 서명 인증서를 만든다")
	fs.StringVar(&o.tlsKey, "tls-key", "", "TLS 비밀 키 PEM")
	fs.StringVar(&o.tlsCertOut, "tls-cert-out", "", "만든 자체 서명 인증서를 저장할 경로. 보내는 쪽이 --tls-ca로 쓴다")
	fs.DurationVar(&o.delay, "delay", 0, "응답·처리를 이만큼 늦춘다 (느린 대상 흉내)")
	fs.Float64Var(&o.failRate, "fail-rate", 0, "이 비율로 실패를 흉내낸다 (0~1)")
	fs.StringVar(&o.httpPath, "http-path", ingestapi.Path, "HTTP 수신 경로 (spec/openapi/ingest.yaml)")
	fs.IntVar(&o.failFirst, "fail-first", 0, "처음 이만큼의 요청(HTTP)·연결(TCP·TLS)을 실패로 흉내낸다")
	fs.IntVar(&o.failStatus, "fail-status", http.StatusServiceUnavailable, "HTTP 실패 흉내의 상태 (429 또는 503)")
	fs.IntVar(&o.partial, "partial-first", 0, "처음 이만큼의 HTTP 200 응답에서 줄의 앞 절반만 처리하고 unprocessed_from_line을 준다")
	fs.DurationVar(&o.retryAfter, "retry-after", recv.DefaultRetryAfter, "HTTP 실패·부분 처리 응답의 Retry-After (초 단위로 내림, 최소 1s)")
	fs.IntVar(&o.maxReqB, "max-request-bytes", ingestapi.DefaultMaxRequestBytes, "HTTP 요청 본문 상한 (압축 전·후 모두). 넘으면 413")
	fs.IntVar(&o.maxLines, "max-lines", ingestapi.DefaultMaxLines, "HTTP 요청당 줄 수 상한. 넘으면 413")
	fs.IntVar(&o.maxLineB, "max-line-bytes", ingestapi.DefaultMaxLineBytes, "HTTP 줄 하나의 상한. 넘은 줄만 line_too_long으로 거절")
	fs.DurationVar(&o.duration, "duration", 0, "이 시간이 지나면 멈춘다. 0이면 신호까지 기다린다")
	fs.DurationVar(&o.statsInterval, "stats-interval", time.Second, "측정값을 표준오류에 쓰는 주기. 0이면 쓰지 않는다")
	fs.BoolVar(&o.jsonOutput, "json", false, "종료 요약을 JSON으로 표준출력에 쓴다")
	fs.Usage = func() {
		cli.Logf(stderr, "logsink — 로그 수신·측정 (작업 B1)\n\n사용법:\n  logsink [옵션]\n\n옵션:\n")
		fs.PrintDefaults()
	}
	if err := fs.Parse(args); err != nil {
		return err
	}
	if fs.NArg() > 0 {
		return fmt.Errorf("남는 인자가 있다: %v", fs.Args())
	}

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	if o.duration > 0 {
		var cancel context.CancelFunc
		ctx, cancel = context.WithTimeout(ctx, o.duration)
		defer cancel()
	}

	counter := recv.NewCounter()
	server, err := recv.NewServer(recv.Config{
		Protocol:          opsapi.Protocol(o.proto),
		Bind:              o.bind,
		Framing:           recv.Framing(o.framing),
		TLSCertFile:       o.tlsCert,
		TLSKeyFile:        o.tlsKey,
		SelfSignedCertOut: o.tlsCertOut,
		Delay:             o.delay,
		FailRate:          o.failRate,
		HTTPPath:          o.httpPath,
		FailFirst:         o.failFirst,
		FailStatus:        o.failStatus,
		PartialFirst:      o.partial,
		RetryAfter:        o.retryAfter,
		HTTPLimits: ingestapi.Limits{
			MaxRequestBytes: o.maxReqB,
			MaxLines:        o.maxLines,
			MaxLineBytes:    o.maxLineB,
		},
	}, counter)
	if err != nil {
		return err
	}
	if err := server.Start(ctx); err != nil {
		return err
	}
	cli.Logf(stderr, "수신 중: %s %s\n", o.proto, server.Addr())

	started := time.Now()
	if o.statsInterval > 0 {
		// ctx가 끝나면 끝나는 goroutine이다.
		go reportStats(ctx, counter, stderr, o.statsInterval)
	}
	<-ctx.Done()

	if err := server.Close(); err != nil {
		cli.Logf(stderr, "수신 종료: %v\n", err)
	}
	return writeSummary(counter.Snapshot(), time.Since(started), o, stdout, stderr)
}

func reportStats(ctx context.Context, counter *recv.Counter, stderr *os.File, every time.Duration) {
	ticker := time.NewTicker(every)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case now := <-ticker.C:
			counter.SampleRate(now)
			s := counter.Snapshot()
			cli.Logf(stderr, "건수=%d 바이트=%d EPS=%s 유실=%s p99=%s 깨짐=%d 거절=%d\n",
				s.Frames, s.Bytes, formatRate(s.EPS, s.EPSValid), formatLoss(s), s.Latency.P99,
				s.Malformed, s.Rejected)
		}
	}
}

// summary는 --json이 출력하는 요약이다. bench 리포트와 이름을 맞춘다.
type summary struct {
	Frames          int64    `json:"frames_total"`
	Bytes           int64    `json:"bytes_total"`
	Malformed       int64    `json:"malformed_total"`
	Rejected        int64    `json:"rejected_total"`
	ElapsedSeconds  float64  `json:"elapsed_seconds"`
	AverageEPS      *float64 `json:"average_eps"`
	ProbedFrames    int64    `json:"probed_frames_total"`
	LostFrames      *int64   `json:"lost_frames_total"`
	LossRatio       *float64 `json:"loss_ratio"`
	LatencyP50Milli *float64 `json:"latency_p50_ms"`
	LatencyP95Milli *float64 `json:"latency_p95_ms"`
	LatencyP99Milli *float64 `json:"latency_p99_ms"`
}

func writeSummary(s recv.Stats, elapsed time.Duration, o *options, stdout, stderr *os.File) error {
	out := summary{
		Frames:         s.Frames,
		Bytes:          s.Bytes,
		Malformed:      s.Malformed,
		Rejected:       s.Rejected,
		ElapsedSeconds: elapsed.Seconds(),
		ProbedFrames:   s.Probed,
	}
	if elapsed > 0 {
		avg := float64(s.Frames) / elapsed.Seconds()
		out.AverageEPS = &avg
	}
	if s.LossValid {
		lost := s.Lost
		ratio := s.LossRatio
		out.LostFrames, out.LossRatio = &lost, &ratio
	}
	if s.Latency.Count > 0 {
		out.LatencyP50Milli = millis(s.Latency.P50)
		out.LatencyP95Milli = millis(s.Latency.P95)
		out.LatencyP99Milli = millis(s.Latency.P99)
	}

	if o.jsonOutput {
		enc := json.NewEncoder(stdout)
		enc.SetIndent("", "  ")
		if err := enc.Encode(out); err != nil {
			return fmt.Errorf("요약 출력: %w", err)
		}
		return nil
	}
	cli.Logf(stderr, "끝: 건수=%d 바이트=%d 평균EPS=%s 유실=%s 지연p50/p95/p99=%s/%s/%s 깨짐=%d 거절=%d\n",
		s.Frames, s.Bytes, formatRate(derefFloat(out.AverageEPS), out.AverageEPS != nil),
		formatLoss(s), s.Latency.P50, s.Latency.P95, s.Latency.P99, s.Malformed, s.Rejected)
	return nil
}

func millis(d time.Duration) *float64 {
	v := float64(d) / float64(time.Millisecond)
	return &v
}

func derefFloat(p *float64) float64 {
	if p == nil {
		return 0
	}
	return *p
}

// formatRate는 "모른다"와 0을 구분해 보여 준다 (spec/openapi/common.yaml §6).
func formatRate(v float64, valid bool) string {
	if !valid {
		return "모름"
	}
	return strconv.FormatFloat(v, 'f', 0, 64)
}

func formatLoss(s recv.Stats) string {
	if !s.LossValid {
		return "모름(--probe-trailer 없이 보냈다)"
	}
	return fmt.Sprintf("%d (%.3f%%)", s.Lost, s.LossRatio*100)
}
