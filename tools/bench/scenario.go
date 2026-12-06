// bench 시나리오 정의 (선언형 JSON).
//
// 형식을 YAML이 아니라 JSON으로 둔 이유: 표준 라이브러리로 읽을 수 있어
// tools 모듈에 의존성을 더하지 않는다. 같은 Go 모듈을 흐름 C와 공유하므로
// go.mod 변경을 피하는 쪽이 낫다 (docs/plan/tasks/B1.md §담당 디렉터리).
package main

import (
	"encoding/json"
	"fmt"
	"os"
	"strings"
	"time"

	"github.com/life-coding/clips/tools/internal/gen"
	"github.com/life-coding/clips/tools/internal/opsapi"
	"github.com/life-coding/clips/tools/internal/recv"
	"github.com/life-coding/clips/tools/internal/safepath"
	"github.com/life-coding/clips/tools/internal/send"
)

// Scenario는 측정 한 번의 정의다.
type Scenario struct {
	Name        string `json:"name"`
	Description string `json:"description,omitempty"`

	// WarmupSeconds 동안의 측정값은 리포트에서 뺀다. JIT가 없는 Go에서도
	// 버퍼가 커지고 연결이 자리를 잡는 구간이 있다.
	WarmupSeconds  float64 `json:"warmup_seconds"`
	DurationSecond float64 `json:"duration_seconds"`

	Load    LoadSpec    `json:"load"`
	Target  TargetSpec  `json:"target"`
	Sink    SinkSpec    `json:"sink"`
	Queries QueriesSpec `json:"queries"`
}

// LoadSpec은 부하 조건이다.
type LoadSpec struct {
	// Modules는 loggen의 --mix와 같은 문법이다. 예: "traffic_allow=60,dpxIps=40".
	Modules      string           `json:"modules"`
	TargetEPS    int64            `json:"target_eps"`
	Unlimited    bool             `json:"unlimited"`
	BurstEvents  int64            `json:"burst_events"`
	Workers      int              `json:"workers"`
	BatchSize    int              `json:"batch_size"`
	Seed         uint64           `json:"seed"`
	ProbeTrailer bool             `json:"probe_trailer"`
	SyslogHeader string           `json:"syslog_header,omitempty"`
	Distribution DistributionSpec `json:"distribution"`
}

// DistributionSpec은 분포 설정이다. 0인 값은 gen의 기본값을 쓴다.
type DistributionSpec struct {
	IPCardinality      int     `json:"ip_cardinality"`
	ZipfS              float64 `json:"zipf_s"`
	UserCardinality    int     `json:"user_cardinality"`
	DomainCardinality  int     `json:"domain_cardinality"`
	DeviceCardinality  int     `json:"device_cardinality"`
	SessionCardinality int     `json:"session_cardinality"`
	PortRandomRatio    float64 `json:"port_random_ratio"`
	Ports              string  `json:"ports,omitempty"`
	Countries          string  `json:"countries,omitempty"`
	Actions            string  `json:"actions,omitempty"`
}

// TargetSpec은 부하를 보낼 대상이다.
type TargetSpec struct {
	Protocol   string `json:"protocol"` // udp, tcp, tls, http, file
	Host       string `json:"host"`
	Port       int    `json:"port"`
	FilePath   string `json:"file_path,omitempty"`
	TCPFraming string `json:"tcp_framing,omitempty"`
	TLSCAFile  string `json:"tls_ca_file,omitempty"`
	HTTPPath   string `json:"http_path,omitempty"`
	HTTPScheme string `json:"http_scheme,omitempty"`
	// HTTPTokenEnv는 HTTP 수집 장비 토큰을 담은 환경 변수 이름이다(IC-R17). 시나리오 파일에 토큰을 적지 않는다.
	HTTPTokenEnv string `json:"http_token_env,omitempty"`
}

// SinkSpec은 bench가 함께 띄울 수신기다.
//
// 띄우면 유실·지연을 잴 수 있다. 이미 다른 프로세스(ingest)가 받고 있으면
// Enabled를 false로 둔다.
type SinkSpec struct {
	Enabled    bool    `json:"enabled"`
	Protocol   string  `json:"protocol,omitempty"`
	Bind       string  `json:"bind,omitempty"`
	TCPFraming string  `json:"tcp_framing,omitempty"`
	DelayMs    float64 `json:"delay_ms,omitempty"`
	FailRate   float64 `json:"fail_rate,omitempty"`
	HTTPPath   string  `json:"http_path,omitempty"`
	TLSCertOut string  `json:"tls_cert_out,omitempty"`
}

// QueriesSpec은 쿼리 세트 실행 설정이다. v0에서는 Enabled를 켜도 실행이
// 구현되지 않았다고 리포트에 적힌다 (흐름 I가 채운다).
type QueriesSpec struct {
	Enabled    bool     `json:"enabled"`
	IDs        []string `json:"ids,omitempty"`
	Iterations int      `json:"iterations,omitempty"`
}

// LoadScenario는 시나리오 파일을 읽는다.
//
// 모르는 필드는 오류다 — 오타가 조용히 무시되면 측정 조건이 달라진 것을
// 모르고 비교하게 된다.
func LoadScenario(path string) (*Scenario, error) {
	// 경로는 명령줄로 받은 값이다. 보통 파일인지만 확인한다 — 디렉터리나
	// 장치 파일을 열면 읽기가 끝나지 않는다.
	abs, err := safepath.ValidateExistingFile(path)
	if err != nil {
		return nil, fmt.Errorf("시나리오 %s: %w", path, err)
	}
	f, err := os.Open(abs) //nolint:gosec // G304: safepath.ValidateExistingFile이 검증한 명령줄 경로다
	if err != nil {
		return nil, fmt.Errorf("시나리오 %s 열기: %w", abs, err)
	}
	// 읽기 전용이라 Close 실패에 할 수 있는 일이 없다.
	defer func() { _ = f.Close() }() //nolint:errcheck // 위 주석 참고

	dec := json.NewDecoder(f)
	dec.DisallowUnknownFields()
	var s Scenario
	if err := dec.Decode(&s); err != nil {
		return nil, fmt.Errorf("시나리오 %s 읽기: %w", abs, err)
	}
	if err := s.validate(); err != nil {
		return nil, fmt.Errorf("시나리오 %s: %w", abs, err)
	}
	return &s, nil
}

func (s *Scenario) validate() error {
	if s.Name == "" {
		return fmt.Errorf("name이 비어 있다")
	}
	if s.DurationSecond <= 0 {
		return fmt.Errorf("duration_seconds는 0보다 커야 한다")
	}
	if s.WarmupSeconds < 0 {
		return fmt.Errorf("warmup_seconds는 0 이상이어야 한다")
	}
	if s.WarmupSeconds >= s.DurationSecond {
		return fmt.Errorf("warmup_seconds(%.1f)가 duration_seconds(%.1f)보다 작아야 한다",
			s.WarmupSeconds, s.DurationSecond)
	}
	if s.Target.Protocol == "" {
		return fmt.Errorf("target.protocol이 비어 있다")
	}
	if s.Sink.Enabled && s.Sink.Bind == "" {
		return fmt.Errorf("sink.enabled가 true면 sink.bind가 필요하다")
	}
	return nil
}

func (s *Scenario) duration() time.Duration {
	return time.Duration(s.DurationSecond * float64(time.Second))
}

func (s *Scenario) warmup() time.Duration {
	return time.Duration(s.WarmupSeconds * float64(time.Second))
}

// sendConfig는 대상 설정을 전송 설정으로 바꾼다.
func (t TargetSpec) sendConfig() (send.Config, error) {
	cfg := send.Config{
		Kind:       send.Kind(t.Protocol),
		Host:       t.Host,
		Port:       t.Port,
		FilePath:   t.FilePath,
		Framing:    send.Framing(t.TCPFraming),
		TLSCAFile:  t.TLSCAFile,
		HTTPPath:   t.HTTPPath,
		HTTPScheme: t.HTTPScheme,
	}
	switch cfg.Kind {
	case send.KindFile:
		if cfg.FilePath == "" {
			return cfg, fmt.Errorf("target.protocol이 file이면 file_path가 필요하다")
		}
	case send.KindUDP, send.KindTCP, send.KindTLS, send.KindHTTP:
		if cfg.Host == "" || cfg.Port < 1 || cfg.Port > 65535 {
			return cfg, fmt.Errorf("target.host와 1~65535 범위의 target.port가 필요하다")
		}
	default:
		return cfg, fmt.Errorf("target.protocol %q를 모른다 (쓸 수 있는 값: %v)", t.Protocol, send.Kinds)
	}
	if t.HTTPTokenEnv != "" {
		tok := os.Getenv(t.HTTPTokenEnv)
		if tok == "" || strings.ContainsAny(tok, " \t\r\n") {
			return cfg, fmt.Errorf("target.http_token_env: 환경 변수 %s가 비었거나 빈칸·줄바꿈이 있다", t.HTTPTokenEnv)
		}
		cfg.HTTPToken = tok
	}
	return cfg, nil
}

// recvConfig는 수신기 설정을 만든다.
func (s SinkSpec) recvConfig() recv.Config {
	return recv.Config{
		Protocol:          opsapi.Protocol(s.Protocol),
		Bind:              s.Bind,
		Framing:           recv.Framing(s.TCPFraming),
		SelfSignedCertOut: s.TLSCertOut,
		Delay:             time.Duration(s.DelayMs * float64(time.Millisecond)),
		FailRate:          s.FailRate,
		HTTPPath:          s.HTTPPath,
	}
}

// genOptions는 분포 설정을 만든다. 0인 값은 기본값을 남긴다.
func (l LoadSpec) genOptions() (gen.Options, error) {
	opts := gen.DefaultOptions()
	opts.Seed = l.Seed
	opts.ProbeTrailer = l.ProbeTrailer
	if l.SyslogHeader != "" {
		opts.SyslogHeader = gen.HeaderMode(l.SyslogHeader)
	}
	d := l.Distribution
	if d.IPCardinality > 0 {
		opts.IPCardinality = d.IPCardinality
	}
	if d.ZipfS > 0 {
		opts.ZipfS = d.ZipfS
	}
	if d.UserCardinality > 0 {
		opts.UserCardinality = d.UserCardinality
	}
	if d.DomainCardinality > 0 {
		opts.DomainCardinality = d.DomainCardinality
	}
	if d.DeviceCardinality > 0 {
		opts.DeviceCardinality = d.DeviceCardinality
	}
	if d.SessionCardinality > 0 {
		opts.SessionCardinality = d.SessionCardinality
	}
	if d.PortRandomRatio > 0 {
		opts.PortRandomRatio = d.PortRandomRatio
	}
	return opts, nil
}
