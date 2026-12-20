// Package send는 생성한 로그 프레임을 대상으로 보낸다.
//
// 지원 방식은 docs/architecture.md §4.1의 수신 방식과 같다: Syslog UDP(RFC 5426),
// TCP(RFC 6587 octet-counting / 줄바꿈), TLS(RFC 5425), HTTP(S) NDJSON
// (spec/openapi/ingest.yaml). 파일
// 출력도 같은 인터페이스로 둔다(과거 구간 데이터셋 만들기).
//
// 배치 단위로 보낸다. 이벤트마다 버퍼를 만들지 않는다 (AGENTS.md §5.6).
package send

import (
	"context"
	"fmt"
	"time"

	"github.com/life-coding/clips/tools/internal/ingestapi"
)

// Kind는 전송 방식이다. opsapi.Protocol에 파일 출력을 더한 집합이다.
type Kind string

const (
	KindUDP  Kind = "udp"
	KindTCP  Kind = "tcp"
	KindTLS  Kind = "tls"
	KindHTTP Kind = "http"
	// KindFile은 파일(또는 표준출력)에 줄 단위로 쓴다. 전송이 아니라 데이터셋
	// 생성용이다.
	KindFile Kind = "file"
)

// Kinds는 Kind의 값 전부다. CLI 검증과 도움말에 쓴다.
var Kinds = []Kind{KindUDP, KindTCP, KindTLS, KindHTTP, KindFile}

// Framing은 TCP·TLS의 프레이밍 방식이다 (RFC 6587).
type Framing string

const (
	// FramingOctetCounting은 "<길이> <메시지>"다 (RFC 6587 §3.4.1).
	// 메시지에 개행이 들어가도 경계가 흔들리지 않아 권장 방식이다.
	FramingOctetCounting Framing = "octet-counting"
	// FramingNewline은 메시지 뒤에 LF를 붙인다 (RFC 6587 §3.4.2).
	FramingNewline Framing = "newline"
)

// Framings는 Framing의 값 전부다.
var Framings = []Framing{FramingOctetCounting, FramingNewline}

// BodyKind는 HTTP 본문 형식이다.
//
// 계약은 spec/openapi/ingest.yaml의 NDJSON(BodyRawNDJSON) 하나다. BodyLines는
// **계약 밖**이다 — 계약을 따르는 대상은 415로 거절한다. 계약 없는 수신기(예:
// 다른 제품의 원본 줄 수집기)를 시험할 때만 쓴다.
type BodyKind string

const (
	// BodyRawNDJSON은 한 줄에 {"raw":"<로그 한 줄>"}을 담는다 (ingest.yaml IngestLine).
	BodyRawNDJSON BodyKind = "ndjson-raw"
	// BodyLines는 로그 줄을 개행으로 이어 text/plain으로 보낸다. 계약 밖이다.
	BodyLines BodyKind = "lines"
)

// BodyKinds는 BodyKind의 값 전부다.
var BodyKinds = []BodyKind{BodyRawNDJSON, BodyLines}

// Config는 대상 하나의 전송 설정이다.
type Config struct {
	Kind Kind
	Host string
	Port int

	// LocalAddr는 보내는 쪽 IP다(비우면 운영체제가 고른다). ingest는 장비를 송신 주소로
	// 알아보므로, 실행 전용 장비(device_id)를 만들 때 쓴다 (B3 §결정 3).
	LocalAddr string

	// FilePath는 Kind가 KindFile일 때 쓴다. "-"는 표준출력이다.
	FilePath string

	Framing Framing

	// TLSCAFile은 대상 인증서를 검증할 CA 묶음이다. 비우면 시스템 신뢰
	// 저장소를 쓴다. **검증을 끄는 설정은 두지 않는다** (docs/coding-rules.md §3.6).
	TLSCAFile     string
	TLSServerName string

	HTTPScheme string // "http" 또는 "https"
	// HTTPPath가 비어 있으면 ingestapi.Path(/api/v1/ingest/raw)다.
	HTTPPath string
	HTTPBody BodyKind
	// HTTPGzip이면 본문을 gzip으로 압축해 Content-Encoding: gzip으로 보낸다.
	HTTPGzip bool
	// HTTPToken은 HTTP 수집의 장비 토큰이다(spec/openapi/ingest.yaml "장비 식별과 테넌트", IC-R17). 비어 있지 않으면
	// 요청마다 Authorization: Bearer <토큰>을 보낸다. 대상은 토큰으로 장비를 정하고, 없거나 틀리면 401이다(다시 보내지 않는다).
	// 비밀값이다 — 로그·요약·오류 문구에 넣지 않는다.
	HTTPToken string
	// HTTPLimits는 대상의 수집 상한이다. 0인 필드는 명세 기본값이다. 대상 설정이
	// 기본값보다 작으면 맞춰 줘야 413을 받지 않는다.
	HTTPLimits ingestapi.Limits
	// HTTPRetryBufferBytes는 Sink 하나의 재시도 대기 버퍼 상한이다. 0이면
	// DefaultRetryBufferBytes다.
	HTTPRetryBufferBytes int
	// HTTPDrainTimeout은 Close가 남은 줄을 보내려고 기다리는 최대 시간이다.
	// 0이면 DefaultDrainTimeout이다.
	HTTPDrainTimeout time.Duration
	// Delivery는 HTTP 응답에서 읽은 결과를 모을 곳이다. 여러 Sink가 함께 쓸 수
	// 있다. nil이면 Sink가 따로 만들어 쓰고 밖에서는 볼 수 없다.
	Delivery *Delivery

	// Timeout은 연결 시도 하나의 제한 시간이다. TCP·TLS 쓰기에서는 "느린 쓰기"를
	// 세는 기준이자, 정지(ctx 취소) 뒤 보내던 배치를 마저 보내도록 주는 유예 시간이다.
	// 쓰기를 **포기하는** 기준은 아니다(StallTimeout·BatchTimeout). 0이면 DefaultTimeout이다.
	Timeout time.Duration

	// StallTimeout은 TCP·TLS에서 쓰기가 **나아가지 않고** 기다리는 최대 시간이다.
	// 쓰기 조각 하나(64 KiB)가 이 시간 안에 다 나가지 않으면 연결이 죽었다고 보고 다시
	// 연결한다. 수신 쪽이 느려지는 것(정상적인 backpressure)은 조금씩이라도 나아가므로
	// 여기에 걸리지 않는다. 0이면 DefaultStallTimeout이다.
	StallTimeout time.Duration
	// BatchTimeout은 TCP·TLS 배치 하나에 쓰는 시간의 총 상한이다(기다림·재연결 포함).
	// 넘으면 남은 이벤트를 실패로 세고 다음 배치로 간다. 0이면 DefaultBatchTimeout이다.
	BatchTimeout time.Duration
	// MaxReconnects는 TCP·TLS 배치 하나에서 다시 연결을 시도하는 최대 횟수다.
	// 0이면 DefaultMaxReconnects다. 음수면 다시 연결하지 않는다.
	MaxReconnects int
	// Stream은 TCP·TLS 전송의 기다림·재연결·실패 수를 모을 곳이다. 여러 Sink가
	// 함께 쓸 수 있다. nil이면 Sink가 따로 만들어 쓰고 밖에서는 볼 수 없다.
	Stream *StreamCounters
}

// DefaultTimeout은 연결 시도 하나의 제한 시간이다. 로컬 측정이 주 용도라 짧게 둔다.
const DefaultTimeout = 5 * time.Second

// DefaultStallTimeout은 진척 없는 쓰기를 기다리는 기본 상한이다.
//
// I1 WSL D3에서 ingest가 ClickHouse writer와 디스크를 나눠 쓰는 동안 쓰기 한 번이
// 5초를 넘긴 일이 있었다(그때 20배치를 버렸다). 그보다 넉넉하게 두되, 정말 멈춘
// 대상을 1분 넘게 붙잡지는 않는다.
const DefaultStallTimeout = 60 * time.Second

// DefaultBatchTimeout은 배치 하나의 총 상한 기본값이다. 진척이 있는 한 기다리는 것이
// 원칙이지만 무한히 기다리지는 않는다.
const DefaultBatchTimeout = 10 * time.Minute

// DefaultMaxReconnects는 배치 하나의 재연결 시도 기본 상한이다.
const DefaultMaxReconnects = 10

// Sink는 프레임 묶음을 대상으로 보낸다.
//
// 구현은 **스레드 안전하지 않다.** 워커마다 Sink 하나를 연다. 호출자는 끝나면
// Close를 불러야 한다(파일·HTTP 버퍼가 비워진다).
type Sink interface {
	// SendBatch는 frames를 순서대로 보낸다.
	//
	// 돌려주는 값은 (보낸 이벤트 수, 보낸 바이트 수, 오류)다. 오류가 나도
	// 그때까지 보낸 수는 유효하다. frames와 그 안의 바이트는 호출이 끝나면
	// 호출자가 다시 쓴다 — 구현이 보관해서는 안 된다.
	SendBatch(ctx context.Context, frames [][]byte) (int, int64, error)

	// Close는 남은 버퍼를 비우고 자원을 닫는다. 두 번 불러도 안전하다.
	Close() error
}

// Flusher는 보내지 못한 줄을 버퍼에 들고 있는 Sink다(HTTP 재시도 버퍼).
//
// 호출자는 Close 전에 Flush를 불러 남은 줄을 보내고, 돌려받은 수를 SendBatch의
// 결과처럼 센다. Close만 부르면 줄은 나가더라도 그 수를 호출자가 알 수 없다.
// Sink와 마찬가지로 스레드 안전하지 않다.
type Flusher interface {
	// Flush는 ctx가 끝날 때까지 남은 줄을 보낸다. 반환값은 SendBatch와 같다.
	Flush(ctx context.Context) (int, int64, error)
	// DrainTimeout은 Flush에 줄 시간의 권장값이다(설정값).
	DrainTimeout() time.Duration
}

// Open은 설정에 맞는 Sink를 연다.
//
// 연결형(TCP·TLS)은 여기서 한 번 연결한다. 연결이 끊기면 SendBatch가 다시 연결해
// 남은 프레임만 이어 보낸다(stream.go). ctx는 연결에만 쓰인다.
func Open(ctx context.Context, cfg Config) (Sink, error) {
	if cfg.Timeout <= 0 {
		cfg.Timeout = DefaultTimeout
	}
	if cfg.StallTimeout <= 0 {
		cfg.StallTimeout = DefaultStallTimeout
	}
	if cfg.BatchTimeout <= 0 {
		cfg.BatchTimeout = DefaultBatchTimeout
	}
	if cfg.MaxReconnects == 0 {
		cfg.MaxReconnects = DefaultMaxReconnects
	}
	if cfg.Stream == nil {
		cfg.Stream = &StreamCounters{}
	}
	if cfg.Framing == "" {
		cfg.Framing = FramingOctetCounting
	}
	if cfg.HTTPBody == "" {
		cfg.HTTPBody = BodyRawNDJSON
	}
	switch cfg.Kind {
	case KindFile:
		return openFile(cfg)
	case KindUDP:
		return openDatagram(ctx, cfg)
	case KindTCP, KindTLS:
		return openStream(ctx, cfg)
	case KindHTTP:
		return openHTTP(cfg)
	default:
		return nil, fmt.Errorf("전송 방식 %q를 모른다 (쓸 수 있는 값: %v)", cfg.Kind, Kinds)
	}
}

// address는 "host:port"를 만든다.
func (c Config) address() string {
	return fmt.Sprintf("%s:%d", c.Host, c.Port)
}
