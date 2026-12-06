// loggen -> logsink 로컬 왕복 테스트.
//
// 완료 기준(docs/plan/tasks/B1.md): "loggen -> logsink 로컬 왕복으로 UDP·TCP
// 전송이 동작한다(단위·로컬 테스트. 외부 네트워크 의존 없음)".
//
// 모두 127.0.0.1에 포트 0으로 바인드한다. 외부 네트워크에 나가지 않는다
// (AGENTS.md §6).
package loadgen

import (
	"context"
	"net"
	"os"
	"path/filepath"
	"strconv"
	"testing"
	"time"

	"github.com/life-coding/clips/tools/internal/cli"
	"github.com/life-coding/clips/tools/internal/gen"
	"github.com/life-coding/clips/tools/internal/logschema"
	"github.com/life-coding/clips/tools/internal/opsapi"
	"github.com/life-coding/clips/tools/internal/recv"
	"github.com/life-coding/clips/tools/internal/send"
)

// roundTripEvents는 왕복 테스트가 보낼 건수다. 다른 흐름이 동시에 돌고 있을
// 수 있으므로 머신을 포화시키지 않을 만큼만 보낸다 (B1 §측정).
const roundTripEvents = 2000

// drainWait은 마지막 배치가 수신기에 닿기를 기다리는 시간이다. UDP는 커널
// 버퍼를 지나므로 보내는 쪽이 끝난 직후에는 아직 도착하지 않았을 수 있다.
const drainWait = 500 * time.Millisecond

func testRegistry(t *testing.T) *logschema.Registry {
	t.Helper()
	path, err := logschema.FindPath(".")
	if err != nil {
		t.Fatalf("원천 스키마를 찾지 못했다: %v", err)
	}
	reg, err := logschema.Load(path)
	if err != nil {
		t.Fatalf("원천 스키마를 읽지 못했다: %v", err)
	}
	return reg
}

// testMix는 모듈 두 개짜리 작은 구성이다. 포맷 검증은 gen 패키지가 하므로
// 여기서는 전송 경로만 본다.
func testMix(t *testing.T) cli.ModuleMix {
	t.Helper()
	mix, err := cli.ParseModuleMix(testRegistry(t), "", "traffic_allow=60,dpxIps=40")
	if err != nil {
		t.Fatalf("모듈 구성: %v", err)
	}
	if len(mix.APIModules) != 2 {
		t.Fatalf("제어 API로 표현할 수 있는 구성이어야 한다: %+v", mix.APIModules)
	}
	return mix
}

// startSink는 수신기를 띄우고 바인드된 host/port를 돌려준다.
func startSink(t *testing.T, cfg recv.Config) (*recv.Counter, string, int) {
	t.Helper()
	counter := recv.NewCounter()
	cfg.Bind = "127.0.0.1:0" // 포트 0: 커널이 빈 포트를 준다
	server, err := recv.NewServer(cfg, counter)
	if err != nil {
		t.Fatalf("수신기를 만들지 못했다: %v", err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	if err := server.Start(ctx); err != nil {
		cancel()
		t.Fatalf("수신기를 띄우지 못했다: %v", err)
	}
	t.Cleanup(func() {
		cancel()
		if err := server.Close(); err != nil {
			t.Errorf("수신기 종료: %v", err)
		}
	})

	host, port := splitHostPort(t, server.Addr())
	return counter, host, port
}

func splitHostPort(t *testing.T, addr string) (string, int) {
	t.Helper()
	host, portText, err := net.SplitHostPort(addr)
	if err != nil {
		t.Fatalf("주소 %q를 host:port로 읽을 수 없다: %v", addr, err)
	}
	port, err := strconv.Atoi(portText)
	if err != nil {
		t.Fatalf("포트 %q를 숫자로 읽을 수 없다: %v", portText, err)
	}
	return host, port
}

// TestRoundTrip은 전송 방식마다 보낸 건수가 그대로 도착하는지 본다.
//
// UDP는 로컬 루프백에서도 커널 버퍼가 넘치면 유실될 수 있다. 그래서
// 건수를 정확히 비교하지 않고 **대부분 도착했는지**만 본다. TCP는 신뢰
// 전송이므로 정확히 비교한다.
func TestRoundTrip(t *testing.T) {
	for _, tc := range []struct {
		name string
		// 수신·전송 설정
		protocol opsapi.Protocol
		kind     send.Kind
		framing  send.Framing
		// exact가 true면 보낸 건수와 받은 건수가 같아야 한다
		exact bool
	}{
		{"udp", opsapi.ProtocolUDP, send.KindUDP, "", false},
		{"tcp-octet-counting", opsapi.ProtocolTCP, send.KindTCP, send.FramingOctetCounting, true},
		{"tcp-newline", opsapi.ProtocolTCP, send.KindTCP, send.FramingNewline, true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			counter, host, port := startSink(t, recv.Config{
				Protocol: tc.protocol,
				Framing:  recv.FramingAuto,
			})

			mix := testMix(t)
			runner := New()
			cfg := Config{
				Mix:        mix.Mix,
				GenOptions: probeOptions(),
				Target: send.Config{
					Kind: tc.kind, Host: host, Port: port, Framing: tc.framing,
				},
				Unlimited:  true,
				Count:      roundTripEvents,
				BatchSize:  64,
				Workers:    1,
				APIModules: mix.APIModules,
			}
			ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
			defer cancel()
			if err := runner.Start(ctx, cfg); err != nil {
				t.Fatalf("생성을 시작하지 못했다: %v", err)
			}
			if err := runner.Wait(ctx); err != nil {
				t.Fatalf("생성이 끝나지 않았다: %v", err)
			}
			time.Sleep(drainWait)

			load := runner.Snapshot()
			if load.State != opsapi.StateStopped {
				t.Errorf("상태가 %s다. stopped를 기대했다 (오류: %s)", load.State, load.Error)
			}
			if load.Events != roundTripEvents {
				t.Errorf("보낸 건수가 %d다. %d를 기대했다", load.Events, roundTripEvents)
			}
			if load.SendErrors != 0 {
				t.Errorf("전송 실패가 %d건이다", load.SendErrors)
			}

			sink := counter.Snapshot()
			if sink.Malformed != 0 || sink.Rejected != 0 {
				t.Errorf("깨진 프레임 %d건, 거절 %d건", sink.Malformed, sink.Rejected)
			}
			if tc.exact {
				if sink.Frames != load.Events {
					t.Errorf("받은 건수가 %d다. 보낸 %d와 같아야 한다", sink.Frames, load.Events)
				}
			} else if sink.Frames == 0 {
				t.Errorf("한 건도 받지 못했다")
			}
			// 꼬리표를 붙여 보냈으므로 유실을 셀 수 있어야 한다.
			if !sink.LossValid {
				t.Errorf("유실을 셀 수 없다. 꼬리표(ProbeTrailer)가 붙지 않았다")
			}
			if sink.Probed != sink.Frames {
				t.Errorf("꼬리표가 있는 프레임이 %d건이다. 받은 %d건 전부여야 한다", sink.Probed, sink.Frames)
			}
		})
	}
}

// TestRoundTripRespectsTargetEPS는 목표 EPS가 실제 전송 속도를 묶는지 본다.
//
// 상한만 본다. 아래쪽은 머신 상태에 따라 흔들리므로 단위 테스트에서
// 단정할 수 없다 (다른 흐름이 같은 머신에서 동시에 돈다).
func TestRoundTripRespectsTargetEPS(t *testing.T) {
	counter, host, port := startSink(t, recv.Config{Protocol: opsapi.ProtocolUDP})

	const targetEPS = 500
	const duration = 2 * time.Second

	mix := testMix(t)
	runner := New()
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	if err := runner.Start(ctx, Config{
		Mix:        mix.Mix,
		GenOptions: probeOptions(),
		Target:     send.Config{Kind: send.KindUDP, Host: host, Port: port},
		TargetEPS:  targetEPS,
		Duration:   duration,
		BatchSize:  64,
		Workers:    1,
		APIModules: mix.APIModules,
	}); err != nil {
		t.Fatalf("생성을 시작하지 못했다: %v", err)
	}
	if err := runner.Wait(ctx); err != nil {
		t.Fatalf("생성이 끝나지 않았다: %v", err)
	}
	time.Sleep(drainWait)

	load := runner.Snapshot()
	// 버스트를 0으로 두었으므로 측정 구간 분량 + 배치 하나를 넘을 수 없다.
	maxEvents := int64(targetEPS*duration.Seconds()) + int64(load.TargetEPS/2)
	if load.Events > maxEvents {
		t.Errorf("%d건을 보냈다. 목표 %d EPS에서 %d건을 넘을 수 없다", load.Events, targetEPS, maxEvents)
	}
	if load.Events == 0 {
		t.Fatalf("한 건도 보내지 않았다 (오류: %s)", load.Error)
	}
	if got := counter.Snapshot().Frames; got == 0 {
		t.Errorf("수신기가 한 건도 받지 못했다")
	}
}

// TestDurationStopIsNotASendError는 정상 종료를 전송 실패로 세지 않는지 본다.
//
// --duration이 만료되면 ctx가 취소되고 Sink가 배치 중간에 멈춘다. 그것을
// 전송 실패로 세면 시간을 정해 돌린 **모든** 측정에 send_errors_total=1이
// 찍히고, 부하를 받는 쪽(흐름 D·E)이 전송이 실패했다고 읽게 된다.
func TestDurationStopIsNotASendError(t *testing.T) {
	counter, host, port := startSink(t, recv.Config{Protocol: opsapi.ProtocolUDP})

	mix := testMix(t)
	runner := New()
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	if err := runner.Start(ctx, Config{
		Mix:        mix.Mix,
		GenOptions: probeOptions(),
		Target:     send.Config{Kind: send.KindUDP, Host: host, Port: port},
		TargetEPS:  2000,
		Duration:   time.Second,
		BatchSize:  256, // 배치가 커야 종료가 배치 중간에 걸린다
		Workers:    1,
		APIModules: mix.APIModules,
	}); err != nil {
		t.Fatalf("생성을 시작하지 못했다: %v", err)
	}
	if err := runner.Wait(ctx); err != nil {
		t.Fatalf("생성이 끝나지 않았다: %v", err)
	}
	time.Sleep(drainWait)

	load := runner.Snapshot()
	if load.SendErrors != 0 {
		t.Errorf("전송 실패가 %d건이다. 시간 만료는 실패가 아니다", load.SendErrors)
	}
	if load.Events == 0 {
		t.Fatalf("한 건도 보내지 않았다 (오류: %s)", load.Error)
	}
	// 보내지 않은 프레임은 순번만 받았고 나가지 않았다. 그래서 수신 측
	// 유실 집계도 어긋나지 않아야 한다.
	sink := counter.Snapshot()
	if !sink.LossValid {
		t.Fatalf("유실을 셀 수 없다")
	}
	if sink.Lost != 0 {
		t.Errorf("유실이 %d건이다. 보낸 %d건이 모두 도착해야 한다", sink.Lost, load.Events)
	}
}

// TestFileSinkIsSeedReproducible은 --seed를 고정하면 같은 파일이 나오는지 본다.
//
// 완료 기준: "--seed 고정 시 같은 출력이 나온다". gen 패키지에도 같은
// 성질의 테스트가 있지만(TestSeedReproducible) 여기서는 **파일 출력까지
// 지나간 결과**를 본다 — 배치 경계와 워커 수가 결과를 바꾸지 않아야 한다.
func TestFileSinkIsSeedReproducible(t *testing.T) {
	mix := testMix(t)
	// 시각이 결과에 섞이지 않게 과거 구간 채우기를 쓴다. 실시간 모드는
	// event_time에 time.Now()가 들어가 같은 출력이 나올 수 없다.
	start := time.Date(2026, 11, 1, 0, 0, 0, 0, time.UTC)
	end := start.Add(24 * time.Hour)

	run := func(batchSize int) []byte {
		t.Helper()
		path := filepath.Join(t.TempDir(), "out.log")
		runner := New()
		ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
		defer cancel()
		opts := probeOptions()
		opts.ProbeTrailer = false // 꼬리표에는 보낸 시각이 들어간다
		if err := runner.Start(ctx, Config{
			Mix:        mix.Mix,
			GenOptions: opts,
			Target:     send.Config{Kind: send.KindFile, FilePath: path},
			Unlimited:  true,
			Count:      500,
			BatchSize:  batchSize,
			Workers:    1,
			TimeStart:  start,
			TimeEnd:    end,
			APIModules: mix.APIModules,
		}); err != nil {
			t.Fatalf("생성을 시작하지 못했다: %v", err)
		}
		if err := runner.Wait(ctx); err != nil {
			t.Fatalf("생성이 끝나지 않았다: %v", err)
		}
		content, err := os.ReadFile(path)
		if err != nil {
			t.Fatalf("출력 파일 읽기: %v", err)
		}
		return content
	}

	first := run(64)
	second := run(64)
	if string(first) != string(second) {
		t.Errorf("같은 시드로 두 번 돌렸는데 출력이 다르다")
	}
	// 배치 크기는 전송 묶음 단위일 뿐 데이터 내용을 바꾸지 않아야 한다.
	if third := run(7); string(third) != string(first) {
		t.Errorf("배치 크기가 출력을 바꿨다")
	}
}

// probeOptions는 왕복 측정용 생성 설정이다.
//
// 꼬리표를 붙여야 logsink가 유실과 지연을 셀 수 있다. 카디널리티는 테스트가
// 빨리 끝나게 작게 둔다.
func probeOptions() gen.Options {
	opts := gen.DefaultOptions()
	opts.Seed = 42
	opts.ProbeTrailer = true
	opts.IPCardinality = 64
	opts.UserCardinality = 16
	opts.DomainCardinality = 16
	return opts
}
