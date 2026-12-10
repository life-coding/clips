// loggen의 명령줄 설정.
package main

import (
	"flag"
	"fmt"
	"io"
	"io/fs"
	"net"
	"os"
	"strings"
	"time"

	"github.com/life-coding/clips/tools/internal/assets"
	"github.com/life-coding/clips/tools/internal/cli"
	"github.com/life-coding/clips/tools/internal/gen"
	"github.com/life-coding/clips/tools/internal/ingestapi"
	"github.com/life-coding/clips/tools/internal/loadgen"
	"github.com/life-coding/clips/tools/internal/logschema"
	"github.com/life-coding/clips/tools/internal/send"
)

// options는 해석 전의 명령줄 값이다. 검증은 execute에서 한다.
type options struct {
	schemaPath string
	modules    string
	mix        string

	eps      int64
	burst    int64
	duration time.Duration
	count    int64
	start    string
	end      string

	// sourceIP는 보내는 쪽 IP다(B7). ingest는 장비를 송신 주소로 알아보므로 한 PC에서 여러 장비를 흉내 내려면
	// 장비마다 다른 루프백 주소(127.0.0.x)로 보낸다. counters는 자기 --source-ip를 쓴다.
	sourceIP string
	// deviceTZ는 시간대 없는 시각 칸을 쓸 장비 시간대(IANA 이름)다. 비면 UTC(B8).
	deviceTZ string

	proto      string
	addr       string
	outPath    string
	tcpFraming string
	tlsCAFile  string
	tlsName    string
	httpScheme string
	httpPath   string
	httpBody   string
	httpGzip   bool
	// httpTokenEnv는 장비 토큰을 담은 환경 변수의 이름이다. 토큰을 명령줄에 두면 프로세스 목록·셸 이력에 남는다.
	httpTokenEnv string

	httpMaxRequestBytes int
	httpMaxLines        int
	httpMaxLineBytes    int
	httpRetryBuffer     int

	stallTimeout  time.Duration
	batchTimeout  time.Duration
	maxReconnects int

	seed      uint64
	workers   int
	batchSize int

	ipCardinality      int
	zipfS              float64
	userCardinality    int
	domainCardinality  int
	deviceCardinality  int
	sessionCardinality int
	ports              string
	countries          string
	actions            string
	portRandomRatio    float64

	syslogHeader  string
	syslogAppName string
	probeTrailer  bool

	controlAddr string
	progress    time.Duration
	jsonOutput  bool
	printOne    bool
}

// defaultControlAddr는 --control-addr를 포트 없이 쓸 때의 기본값이 아니라
// 도움말에 보여 줄 예시다. 제어 API는 기본으로 꺼져 있다 (B1 §제어 API).
const defaultControlAddr = "127.0.0.1:9900"

func parseFlags(args []string, stderr io.Writer) (*options, error) {
	o := &options{}
	fs := flag.NewFlagSet("loggen", flag.ContinueOnError)
	fs.SetOutput(stderr)

	fs.StringVar(&o.schemaPath, "schema", "", "log-schema.json 경로 (기본: 상위 디렉터리에서 schema/log-schema.json을 찾는다)")
	fs.StringVar(&o.modules, "module", "", "생성할 모듈 키를 쉼표로 (기본: PoC 대상 7개)\n예: traffic_allow,dpxIps")
	fs.StringVar(&o.mix, "mix", "", "모듈별 비율\n예: traffic_allow=60,security_ips=30,dpxIps=10")

	fs.Int64Var(&o.eps, "eps", 0, "목표 EPS. 0이면 제한 없이 최대로 보낸다")
	fs.Int64Var(&o.burst, "burst", loadgen.BurstAuto, "밀린 전송을 몰아서 보낼 수 있는 최대 이벤트 수.\n-1(기본)=자동(목표 속도의 100ms 분량), 0=버스트 없음(2026-12-06 전 기본값, 옛 측정 재현용)")
	fs.DurationVar(&o.duration, "duration", 0, "이 시간이 지나면 멈춘다 (예: 30s)")
	fs.Int64Var(&o.count, "count", 0, "보낼 총 건수. 0이면 제한 없음")
	fs.StringVar(&o.start, "start", "", "과거 구간 시작 (RFC 3339, 예: 2026-11-01T00:00:00Z). --end, --count와 함께 쓴다")
	fs.StringVar(&o.end, "end", "", "과거 구간 끝 (RFC 3339)")

	registerTransportFlags(fs, o)

	fs.Uint64Var(&o.seed, "seed", 1, "난수 시드. 같은 시드·같은 --workers면 같은 데이터가 나온다")
	fs.IntVar(&o.workers, "workers", 1, "생성·전송 워커 수. --out은 1만 쓴다")
	fs.IntVar(&o.batchSize, "batch", 256, "배치 하나의 이벤트 수")

	fs.IntVar(&o.ipCardinality, "ip-cardinality", 1000, "고유 IP 수 (출발지·목적지 각각)")
	fs.Float64Var(&o.zipfS, "zipf-s", 1.1, "IP·사용자 분포의 Zipf 지수. 클수록 상위 소수에 몰린다")
	fs.IntVar(&o.userCardinality, "user-cardinality", 200, "고유 사용자 수")
	fs.IntVar(&o.domainCardinality, "domain-cardinality", 200, "고유 도메인 수")
	fs.IntVar(&o.deviceCardinality, "device-cardinality", 4, "모듈별 장비 수")
	fs.IntVar(&o.sessionCardinality, "session-cardinality", 1<<20, "세션 ID 공간 크기")
	fs.StringVar(&o.ports, "ports", "", "포트 분포 (예: 443=30,80=20). 비우면 기본 분포")
	fs.StringVar(&o.countries, "countries", "", "국가 분포 (예: KR=40,US=20). 비우면 기본 분포")
	fs.StringVar(&o.actions, "actions", "", "action 코드 분포 (예: 3=70,2=30). 비우면 스키마 example 고정")
	fs.Float64Var(&o.portRandomRatio, "port-random-ratio", 0.3, "임의 고위 포트를 쓸 비율 (0~1)")

	fs.StringVar(&o.syslogHeader, "syslog-header", string(gen.HeaderAuto), fmt.Sprintf("RFC 5424 헤더 %v", gen.HeaderModes))
	fs.StringVar(&o.syslogAppName, "syslog-appname", "", "RFC 5424 APP-NAME. 비우면 장비 종류")
	fs.BoolVar(&o.probeTrailer, "probe-trailer", false, "줄 끝에 logsink가 읽을 순번·시각 표시를 붙인다")

	fs.StringVar(&o.controlAddr, "control-addr", "", "제어 API를 열 주소. 루프백만 허용한다 (예: "+defaultControlAddr+")")
	fs.DurationVar(&o.progress, "progress", 0, "진행 상황을 이 주기로 표준오류에 쓴다 (예: 1s)")
	fs.BoolVar(&o.jsonOutput, "json", false, "종료 요약을 JSON으로 표준출력에 쓴다")
	fs.BoolVar(&o.printOne, "print-one", false, "모듈마다 한 줄만 만들어 표준출력에 쓰고 끝낸다 (포맷 확인용)")
	fs.StringVar(&o.sourceIP, "source-ip", "", "보내는 쪽 IP (비우면 운영체제가 고른다). ingest는 장비를 송신 주소로 알아본다")
	registerDeviceTZFlag(fs, o)

	fs.Usage = func() {
		cli.Logf(stderr, "loggen — 스키마 기반 로그 생성기 (작업 B1)\n\n사용법:\n  loggen [옵션]\n\nPoC 대상 모듈:\n  %s\n\n옵션:\n",
			strings.Join(logschema.PoCModules, ", "))
		fs.PrintDefaults()
	}
	if err := fs.Parse(args); err != nil {
		return nil, err
	}
	if fs.NArg() > 0 {
		return nil, fmt.Errorf("남는 인자가 있다: %v", fs.Args())
	}
	if o.sourceIP != "" && net.ParseIP(o.sourceIP) == nil {
		return nil, fmt.Errorf("--source-ip %q가 IP 주소가 아니다", o.sourceIP)
	}
	return o, nil
}

// registerTransportFlags는 전송 플래그를 등록한다. 이벤트 생성(B1)과 카운터 생성(B5, loggen counters)이 함께 쓴다.
// registerDeviceTZFlag는 이벤트·카운터 명령이 함께 쓰는 --device-tz다.
func registerDeviceTZFlag(fs *flag.FlagSet, o *options) {
	fs.StringVar(&o.deviceTZ, "device-tz", "", "시간대 없는 시각 칸(IPS stime, DPX 날짜·시각)을 쓸 장비 시간대 (IANA 이름, 예: Asia/Seoul).\n"+
		"비우면 UTC. 현지 시각으로 보내는 장비를 흉내 낼 때 — ingest 장비 대장의 시간대도 같게 둔다")
}

// deviceZone은 --device-tz를 읽는다. 비면 nil(UTC).
func (o *options) deviceZone() (*time.Location, error) {
	if o.deviceTZ == "" {
		return nil, nil
	}
	loc, err := time.LoadLocation(o.deviceTZ)
	if err != nil {
		return nil, fmt.Errorf("--device-tz %q를 읽지 못했다: %w", o.deviceTZ, err)
	}
	return loc, nil
}

func registerTransportFlags(fs *flag.FlagSet, o *options) {
	fs.StringVar(&o.proto, "proto", string(send.KindUDP), fmt.Sprintf("전송 방식 %v", send.Kinds))
	fs.StringVar(&o.addr, "addr", "127.0.0.1:5514", "대상 host:port")
	fs.StringVar(&o.outPath, "out", "", "파일 출력 경로 (-는 표준출력). 주면 --proto file과 같다")
	fs.StringVar(&o.tcpFraming, "tcp-framing", string(send.FramingOctetCounting), fmt.Sprintf("TCP·TLS 프레이밍 %v (RFC 6587)", send.Framings))
	fs.StringVar(&o.tlsCAFile, "tls-ca", "", "TLS 대상 인증서를 검증할 CA PEM 파일. 비우면 시스템 신뢰 저장소")
	fs.StringVar(&o.tlsName, "tls-server-name", "", "TLS 인증서에서 확인할 이름. 비우면 --addr의 호스트")
	fs.StringVar(&o.httpScheme, "http-scheme", "http", "HTTP 전송 스킴 (http 또는 https)")
	fs.StringVar(&o.httpPath, "http-path", ingestapi.Path, "HTTP 수집 경로 (spec/openapi/ingest.yaml)")
	fs.StringVar(&o.httpBody, "http-body", string(send.BodyRawNDJSON), fmt.Sprintf("HTTP 본문 형식 %v.\n"+
		"%s가 계약(NDJSON {\"raw\":...})이다. %s(text/plain 줄)는 계약 밖이라 계약을 따르는 대상은 415로 거절한다",
		send.BodyKinds, send.BodyRawNDJSON, send.BodyLines))
	fs.BoolVar(&o.httpGzip, "http-gzip", false, "HTTP 본문을 gzip으로 압축한다 (Content-Encoding: gzip)")
	fs.StringVar(&o.httpTokenEnv, "http-token-env", "", "HTTP 수집 장비 토큰을 담은 환경 변수 이름 (Authorization: Bearer).\n"+
		"대상 ingest는 토큰으로 장비를 정한다. 토큰 자체는 명령줄에 두지 않는다\n예: LOGGEN_DEVICE_TOKEN")
	fs.IntVar(&o.httpMaxRequestBytes, "http-max-request-bytes", ingestapi.DefaultMaxRequestBytes,
		"요청 하나의 본문 상한(압축 전). 대상의 data.ingest.http.max_request_bytes에 맞춘다")
	fs.IntVar(&o.httpMaxLines, "http-max-lines", ingestapi.DefaultMaxLines,
		"요청 하나의 줄 수 상한. 대상의 data.ingest.http.max_lines에 맞춘다")
	fs.IntVar(&o.httpMaxLineBytes, "http-max-line-bytes", ingestapi.DefaultMaxLineBytes,
		"줄 하나(JSON 줄 전체)의 상한. 넘는 줄은 보내지 않고 센다 (data.ingest.http.max_line_bytes)")
	fs.IntVar(&o.httpRetryBuffer, "http-retry-buffer", send.DefaultRetryBufferBytes,
		"워커 하나의 재시도 대기 버퍼 상한(바이트). 429·503 동안 넘친 줄은 버리고 센다")

	fs.DurationVar(&o.stallTimeout, "stall-timeout", send.DefaultStallTimeout,
		"TCP·TLS: 쓰기가 이 시간 동안 나아가지 않으면 연결이 죽었다고 보고 다시 연결한다.\n"+
			"수신이 느린 것(backpressure)은 나아가는 동안 기다리므로 건수를 잃지 않는다")
	fs.DurationVar(&o.batchTimeout, "batch-timeout", send.DefaultBatchTimeout,
		"TCP·TLS: 배치 하나에 쓰는 시간의 총 상한(기다림·재연결 포함). 넘으면 남은 건수를 실패로 센다")
	fs.IntVar(&o.maxReconnects, "max-reconnects", send.DefaultMaxReconnects,
		"TCP·TLS: 배치 하나에서 다시 연결을 시도하는 최대 횟수. 다시 연결하면 남은 프레임만 이어 보낸다")
}

// loadRegistry는 원천 스키마를 읽는다. 순서: --schema → 바이너리에 넣은 사본(build.sh, B3) →
// 상위 디렉터리의 schema/log-schema.json. 다른 기계에 바이너리만 옮겨도 그대로 돌게 하려는 순서다.
func (o *options) loadRegistry() (*logschema.Registry, error) {
	if o.schemaPath == "" && assets.HasSchema() {
		raw, err := fs.ReadFile(assets.Schema(), "log-schema.json")
		if err != nil {
			return nil, fmt.Errorf("내장 log-schema: %w", err)
		}
		return logschema.Parse("embedded:log-schema.json", raw)
	}
	path := o.schemaPath
	if path == "" {
		cwd, err := os.Getwd()
		if err != nil {
			return nil, fmt.Errorf("작업 디렉터리를 알 수 없다: %w", err)
		}
		if path, err = logschema.FindPath(cwd); err != nil {
			return nil, err
		}
	}
	return logschema.Load(path)
}
