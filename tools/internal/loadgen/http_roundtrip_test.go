// loggen -> logsink HTTP 왕복 테스트. 계약은 spec/openapi/ingest.yaml이다.
//
// 완료 기준(docs/plan/tasks/B2.md): 정상, 줄 일부 거절, unprocessed_from_line,
// 429 + Retry-After, 413을 덮는다. 모두 127.0.0.1 포트 0이다 (AGENTS.md §6).
package loadgen

import (
	"context"
	"net/http"
	"strings"
	"testing"
	"time"

	"github.com/life-coding/clips/tools/internal/ingestapi"
	"github.com/life-coding/clips/tools/internal/opsapi"
	"github.com/life-coding/clips/tools/internal/recv"
	"github.com/life-coding/clips/tools/internal/send"
)

// httpRoundTripEvents는 HTTP 왕복 한 번에 보낼 건수다. 배치 64건이라 요청이 수십 개다.
const httpRoundTripEvents = 1000

// runHTTP는 sinkCfg로 logsink를 띄우고 loggen을 Count만큼 돌린 뒤 양쪽 측정값을 돌려준다.
func runHTTP(t *testing.T, sinkCfg recv.Config, target send.Config) (Stats, recv.Stats) {
	t.Helper()
	sinkCfg.Protocol = opsapi.ProtocolHTTP
	sinkCfg.HTTPPath = ingestapi.Path
	counter, host, port := startSink(t, sinkCfg)

	target.Kind = send.KindHTTP
	target.Host, target.Port = host, port
	mix := testMix(t)
	runner := New()
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	if err := runner.Start(ctx, Config{
		Mix:        mix.Mix,
		GenOptions: probeOptions(),
		Target:     target,
		Unlimited:  true,
		Count:      httpRoundTripEvents,
		BatchSize:  64,
		Workers:    1,
		APIModules: mix.APIModules,
	}); err != nil {
		t.Fatalf("생성을 시작하지 못했다: %v", err)
	}
	if err := runner.Wait(ctx); err != nil {
		t.Fatalf("생성이 끝나지 않았다: %v", err)
	}
	load := runner.Snapshot()
	if load.HTTP == nil {
		t.Fatal("HTTP 대상인데 전달 결과(Stats.HTTP)가 없다")
	}
	return load, counter.Snapshot()
}

// expectAllDeliveredOnce는 모든 줄이 **정확히 한 번** 도착했는지 본다.
// 재전송이 있었던 경우에도 중복이 없어야 한다(그 줄부터만 다시 보낸다).
func expectAllDeliveredOnce(t *testing.T, load Stats, sink recv.Stats) {
	t.Helper()
	if load.State != opsapi.StateStopped {
		t.Errorf("상태가 %s다 (오류: %s)", load.State, load.Error)
	}
	if load.Events != httpRoundTripEvents || load.HTTP.Accepted != httpRoundTripEvents {
		t.Errorf("보낸 건수 %d, accepted %d다. 둘 다 %d여야 한다", load.Events, load.HTTP.Accepted, httpRoundTripEvents)
	}
	if sink.Frames != httpRoundTripEvents || sink.Probed != httpRoundTripEvents {
		t.Errorf("받은 건수 %d(꼬리표 %d)다. %d여야 한다 — 중복이나 유실이 있다",
			sink.Frames, sink.Probed, httpRoundTripEvents)
	}
	if !sink.LossValid || sink.Lost != 0 {
		t.Errorf("유실 %d (유효 %v)", sink.Lost, sink.LossValid)
	}
	if sink.Rejected != 0 || load.HTTP.Rejected != 0 {
		t.Errorf("거절이 있다: 수신 %d, 응답 %d", sink.Rejected, load.HTTP.Rejected)
	}
	if load.HTTP.UnsentAtClose != 0 || load.HTTP.RetryBufferDropped != 0 || load.HTTP.NotRetried != 0 {
		t.Errorf("버린 줄이 있다: %+v", *load.HTTP)
	}
}

func TestHTTPRoundTripNormal(t *testing.T) {
	for _, gzip := range []bool{false, true} {
		name := "plain"
		if gzip {
			name = "gzip"
		}
		t.Run(name, func(t *testing.T) {
			load, sink := runHTTP(t, recv.Config{}, send.Config{HTTPGzip: gzip})
			expectAllDeliveredOnce(t, load, sink)
			if load.SendErrors != 0 || load.HTTP.Retries != 0 || load.HTTP.Backpressure != 0 {
				t.Errorf("정상 경로인데 실패 %d, 재전송 %d, 역압 %d", load.SendErrors, load.HTTP.Retries, load.HTTP.Backpressure)
			}
		})
	}
}

// TestHTTPRoundTripRetryAfter는 429 + Retry-After 뒤에 같은 줄을 다시 보내는지 본다.
// 429는 아무 줄도 넣지 않았으므로 전부 다시 보내도 중복이 아니다.
func TestHTTPRoundTripRetryAfter(t *testing.T) {
	for _, status := range []int{http.StatusTooManyRequests, http.StatusServiceUnavailable} {
		t.Run(http.StatusText(status), func(t *testing.T) {
			started := time.Now()
			load, sink := runHTTP(t, recv.Config{
				FailFirst: 1, FailStatus: status, RetryAfter: time.Second,
			}, send.Config{})
			expectAllDeliveredOnce(t, load, sink)
			if load.HTTP.Backpressure != 1 || load.HTTP.Retries < 1 {
				t.Errorf("역압 %d, 재전송 %d다. 역압 1, 재전송 1 이상이어야 한다", load.HTTP.Backpressure, load.HTTP.Retries)
			}
			// Retry-After(1초)를 지켰다면 1초보다 빨리 끝날 수 없다.
			if elapsed := time.Since(started); elapsed < time.Second {
				t.Errorf("%s 만에 끝났다. Retry-After 1초를 지키지 않았다", elapsed)
			}
			if load.SendErrors != 0 {
				t.Errorf("역압은 전송 실패가 아니다. 실패 %d", load.SendErrors)
			}
		})
	}
}

// TestHTTPRoundTripUnprocessedFromLine은 부분 처리 뒤 **그 줄부터만** 다시 보내는지 본다.
// 전체를 다시 보내면 앞 절반이 두 번 들어가 받은 건수가 보낸 건수보다 많아진다.
func TestHTTPRoundTripUnprocessedFromLine(t *testing.T) {
	load, sink := runHTTP(t, recv.Config{PartialFirst: 1, RetryAfter: time.Second}, send.Config{})
	expectAllDeliveredOnce(t, load, sink)
	if load.HTTP.Backpressure != 1 || load.HTTP.Retries != 1 {
		t.Errorf("역압 %d, 재전송 %d다. 둘 다 1이어야 한다", load.HTTP.Backpressure, load.HTTP.Retries)
	}
}

// TestHTTPRoundTrip413은 413을 다시 보내지 않는지 본다.
// 대상의 줄 수 상한(10)이 보내는 쪽(배치 64)보다 작은 설정 어긋남이다.
func TestHTTPRoundTrip413(t *testing.T) {
	load, sink := runHTTP(t, recv.Config{HTTPLimits: ingestapi.Limits{MaxLines: 10}}, send.Config{})
	if sink.Frames != 0 {
		t.Errorf("413인데 %d건이 들어갔다. 아무 줄도 넣지 않아야 한다", sink.Frames)
	}
	if load.HTTP.NotRetried != httpRoundTripEvents {
		t.Errorf("다시 보내지 않은 줄이 %d다. %d여야 한다", load.HTTP.NotRetried, httpRoundTripEvents)
	}
	if load.HTTP.Retries != 0 || load.Events != 0 {
		t.Errorf("413을 다시 보냈거나 처리된 것으로 셌다: 재전송 %d, 건수 %d", load.HTTP.Retries, load.Events)
	}
	if load.SendErrors == 0 {
		t.Error("413은 전송 실패로 세야 한다")
	}

	// 보내는 쪽 상한을 대상에 맞추면 나눠 보내서 통과한다 (계약: "다시 보내지 말고 나눈다").
	load, sink = runHTTP(t, recv.Config{HTTPLimits: ingestapi.Limits{MaxLines: 10}},
		send.Config{HTTPLimits: ingestapi.Limits{MaxLines: 10}})
	expectAllDeliveredOnce(t, load, sink)
}

// TestHTTPRoundTripRejectedLines는 줄 일부가 거절될 때 사유별로 세는지 본다.
//
// 계약대로 인코딩하는 송신기가 만들 수 있는 거절은 line_too_long뿐이다(봉투가
// 항상 올바르다). 대상의 줄 상한이 보내는 쪽보다 작은 경우로 만든다.
func TestHTTPRoundTripRejectedLines(t *testing.T) {
	counter, host, port := startSink(t, recv.Config{
		Protocol: opsapi.ProtocolHTTP, HTTPPath: ingestapi.Path,
		HTTPLimits: ingestapi.Limits{MaxLineBytes: 100},
	})
	var delivery send.Delivery
	sink, err := send.Open(context.Background(), send.Config{
		Kind: send.KindHTTP, Host: host, Port: port, Delivery: &delivery,
		// 보내는 쪽 상한(200)은 대상(100)보다 크다. 150바이트 줄은 보내지만 거절된다.
		// 300바이트 줄은 보내는 쪽에서 걸러 보내지 않는다.
		HTTPLimits: ingestapi.Limits{MaxLineBytes: 200},
	})
	if err != nil {
		t.Fatal(err)
	}
	frames := [][]byte{
		[]byte("short-1"),
		[]byte(strings.Repeat("a", 150)),
		[]byte("short-2"),
		[]byte(strings.Repeat("b", 300)),
		[]byte("short-3"),
	}
	events, _, err := sink.SendBatch(context.Background(), frames)
	if err != nil {
		t.Fatalf("전송: %v", err)
	}
	if err := sink.Close(); err != nil {
		t.Fatalf("닫기: %v", err)
	}
	// 거절도 "대상이 처리한" 줄이다. 300바이트 줄은 보내지 않았다.
	if events != 4 {
		t.Errorf("처리된 줄이 %d다. 4여야 한다", events)
	}
	got := delivery.Snapshot()
	if got.Accepted != 3 || got.Rejected != 1 || got.RejectedByReason[ingestapi.ReasonLineTooLong] != 1 {
		t.Errorf("받음 %d, 거절 %d, 사유 %v다. 3, 1, line_too_long=1이어야 한다",
			got.Accepted, got.Rejected, got.RejectedByReason)
	}
	if got.OversizeDropped != 1 {
		t.Errorf("보내는 쪽에서 거른 줄이 %d다. 1이어야 한다", got.OversizeDropped)
	}
	rs := counter.Snapshot()
	if rs.Frames != 3 || rs.Rejected != 1 {
		t.Errorf("수신 %d건, 거절 %d건이다. 3, 1이어야 한다", rs.Frames, rs.Rejected)
	}
}
