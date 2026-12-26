// Package config는 ingest-go의 설정 파일을 읽고 검증한다.
//
// 형식은 JSON 하나다(외부 의존성 없이 읽기 위해). 키 이름은 ADR-0008의 네임스페이스
// 규칙(data.ingest.*, data.journal.*)을 따르는 평평한 settings 맵과, 구조가 있는
// listeners·devices 배열로 나눈다. data.journal.* 키는 journal.LoadConfig가 그대로 읽는다.
//
// 수신 설정의 단일 기준은 server의 PostgreSQL이다(docs/spec/ingest-config.md IC-R12·IC-D10). 이 파일은
//   - **부트스트랩 값**(settings): server 주소, 내부 포트, Journal·격리·설정 디렉터리, 상한
//   - **첫 기동 씨앗**(listeners·devices): server 스냅샷도 로컬 스냅샷도 없을 때만 쓴다. 스냅샷을 하나라도 적용한 뒤로는
//     무시하고 경고를 남긴다
//
// 만 가진다.
//
//	{
//	  "settings": {"data.journal.root": "/var/lib/ingest/journal", "data.ingest.config.server_url": "http://127.0.0.1:8081"},
//	  "listeners": [{"id": "syslog-udp", "protocol": "udp", "port": 5514}],
//	  "devices": [{"id": 12, "name": "fw-1", "device_type": "NGFW", "source_ips": ["10.0.0.1"], "site_id": 1}]
//	}
package config

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math"
	"net/netip"
	"os"
	"regexp"
	"strconv"
	"strings"
	"time"

	journal "github.com/life-coding/clips/journal/go"
	"github.com/life-coding/clips/services/ingest/go/internal/internaltoken"
)

// 설정 키 (ADR-0008). 기본값은 spec/openapi/ingest.yaml "상한" 표와 docs/architecture.md §4.1.
const (
	KeyPrefix = "data.ingest."

	KeyMetricsAddr = KeyPrefix + "metrics_addr"
	// KeyListenersMax는 프로세스당 리스너 수 상한이다(설정 파일 + 리스너 API 합산, ops-metrics.yaml
	// POST /internal/listeners). 장비 트래픽을 받는 소켓이므로 상한 없이 열지 않는다.
	KeyListenersMax = KeyPrefix + "listeners.max"

	KeyHTTPMaxRequestBytes = KeyPrefix + "http.max_request_bytes"
	KeyHTTPMaxLines        = KeyPrefix + "http.max_lines"
	KeyHTTPMaxLineBytes    = KeyPrefix + "http.max_line_bytes"

	KeySyslogMaxMessageBytes = KeyPrefix + "syslog.max_message_bytes"
	KeyTCPMaxConnections     = KeyPrefix + "tcp.max_connections"
	// KeyTCPMaxConnectionsPerSource는 리스너 하나에 출발지 IP 하나가 열 수 있는 연결 수 상한이다(TCP syslog·HTTP 수집).
	KeyTCPMaxConnectionsPerSource = KeyPrefix + "tcp.max_connections_per_source"
	KeyTCPIdleTimeout             = KeyPrefix + "tcp.idle_timeout"
	KeyUDPRecvBufferBytes         = KeyPrefix + "udp.recv_buffer_bytes"

	// 설정 스냅샷(ingest-config.yaml). server_url이 비면 server에 묻지 않는다(로컬 스냅샷·씨앗만).
	KeyConfigServerURL        = KeyPrefix + "config.server_url"
	KeyConfigDir              = KeyPrefix + "config.dir"
	KeyConfigWait             = KeyPrefix + "config.wait"
	KeyConfigMaxSnapshotBytes = KeyPrefix + "config.max_snapshot_bytes"
	// KeyContentDir는 콘텐츠 팩 디렉터리(schema/)다. 사용자 로그 유형을 컴파일할 때 쓴다(mapcompile.LoadReference).
	// 비면 사용자 로그 유형이 든 스냅샷을 적용하지 못한다(compile_failed).
	KeyContentDir    = KeyPrefix + "content_dir"
	KeyCandidatesMax = KeyPrefix + "candidates.max"
	// KeyEventTimeMaxPast·KeyEventTimeMaxFuture는 발생 시각이 수신 시각보다 이전·이후로 벗어날 수 있는 폭이다. 넘으면 장비
	// 시계가 틀린 것으로 보고 수신 시각으로 저장한다(spec/journal/README.md §2.2).
	KeyEventTimeMaxPast   = KeyPrefix + "event_time.max_past"
	KeyEventTimeMaxFuture = KeyPrefix + "event_time.max_future"
	KeyQuarantineDir      = KeyPrefix + "quarantine.dir"
	KeyQuarantineRetain   = KeyPrefix + "quarantine.retention"
	KeyQuarantineBytes    = KeyPrefix + "quarantine.max_bytes"
	KeyReprocessEPS       = KeyPrefix + "quarantine.reprocess_eps"

	KeyMaxRawBytes    = KeyPrefix + "max_raw_bytes"
	KeyParseWorkers   = KeyPrefix + "parse_workers"
	KeyQueueBatches   = KeyPrefix + "queue_batches"
	KeyBatchMaxLines  = KeyPrefix + "batch_max_lines"
	KeyShutdownTimout = KeyPrefix + "shutdown_timeout"
)

// Settings는 data.ingest.* 키를 읽은 결과다.
type Settings struct {
	MetricsAddr  string
	ListenersMax int // 켜진 리스너 수 상한. 설정 파일과 API로 연 것을 합친다

	HTTPMaxRequestBytes int64 // 압축 푼 뒤 본문 상한. 넘으면 413
	HTTPMaxLines        int   // 요청당 줄 수 상한. 넘으면 413
	HTTPMaxLineBytes    int   // NDJSON 줄 하나의 상한. 넘으면 그 줄만 line_too_long

	// SyslogMaxMessageBytes는 Syslog 메시지 하나(UDP 데이터그램, TCP 프레임)의 상한이다.
	// 넘으면 세고 버린다. 파서 정의의 max_line_bytes(65536)와 같게 둔다.
	SyslogMaxMessageBytes int
	TCPMaxConnections     int // 리스너 하나의 동시 연결 상한(TCP syslog·HTTP 수집)
	// TCPMaxConnectionsPerSource는 리스너 하나에서 출발지 IP 하나의 동시 연결 상한이다. 한 출발지가 전체 상한을 다 채워
	// 정상 장비의 연결이 거절되지 않게 한다.
	TCPMaxConnectionsPerSource int
	// TCPIdleTimeout은 TCP syslog 연결에서 완성 프레임 없이 지날 수 있는 시간이다. 넘으면 연결을 닫는다(slowloris 방지 —
	// 바이트를 조금씩 보내기만 해서는 연결을 붙잡지 못한다).
	TCPIdleTimeout     time.Duration
	UDPRecvBufferBytes int // SO_RCVBUF 기본값

	ConfigServerURL string // server 내부 포트(ingest-config.yaml servers). 비면 묻지 않는다
	// InternalToken은 내부 API 공유 토큰이다(FX10). 설정 파일이 아니라 환경 변수에서 main이 채운다(internaltoken.FromEnv).
	// 비어 있으면 개발 기본값이다(OrDevelopment).
	InternalToken          internaltoken.Token
	ConfigDir              string        // 로컬 스냅샷을 둘 디렉터리. 비면 Journal 옆 ingest-config
	ConfigWait             time.Duration // long-poll 대기(wait). 0~60초
	ConfigMaxSnapshotBytes int64
	ContentDir             string
	CandidatesMax          int
	// EventTimeMaxPast·EventTimeMaxFuture는 KeyEventTimeMaxPast·KeyEventTimeMaxFuture다.
	EventTimeMaxPast, EventTimeMaxFuture time.Duration
	QuarantineDir                        string // 비면 Journal 옆 ingest-quarantine
	QuarantineRetention                  time.Duration
	QuarantineMaxBytes                   int64
	ReprocessEPS                         int

	MaxRawBytes     int // JournalRecord.raw 상한 (segment-format.md §7)
	ParseWorkers    int // 0이면 GOMAXPROCS
	QueueBatches    int // 파싱·append 큐 길이(배치 수). 꽉 차면 수신이 멈춘다(역압)
	BatchMaxLines   int // UDP·TCP 배치 하나의 줄 수 상한
	ShutdownTimeout time.Duration
}

// Defaults는 기본값이다.
func Defaults() Settings {
	return Settings{
		MetricsAddr:           "127.0.0.1:9101", // ops-metrics.yaml /internal/metrics 기본 포트, 루프백만
		ListenersMax:          32,
		HTTPMaxRequestBytes:   8 << 20,
		HTTPMaxLines:          10_000,
		HTTPMaxLineBytes:      256 << 10,
		SyslogMaxMessageBytes: 65536,
		TCPMaxConnections:     1024,
		// 한 장비가 연결을 여럿 여는 송신기(전달 장비, 다중 스레드 송신)를 막지 않을 만큼 넉넉하게 둔다.
		TCPMaxConnectionsPerSource: 64,
		TCPIdleTimeout:             5 * time.Minute,
		UDPRecvBufferBytes:         8 << 20,
		ConfigWait:                 30 * time.Second, // ingest-config.yaml wait 권고값
		ConfigMaxSnapshotBytes:     64 << 20,
		CandidatesMax:              1000,
		// 과거 90일 = 트래픽 로그 보관 기간(schema/ddl/clickhouse/create.sql log_traffic TTL). 그보다 오래된 시각이면 저장하자마자
		// 지워진다. 미래 1일은 시간대 설정 실수(최대 ±14시간)를 넘는 값이다.
		EventTimeMaxPast:    90 * 24 * time.Hour,
		EventTimeMaxFuture:  24 * time.Hour,
		QuarantineRetention: 7 * 24 * time.Hour,
		QuarantineMaxBytes:  1 << 30,
		ReprocessEPS:        5000,
		MaxRawBytes:         256 << 10, // HTTP 줄 상한과 같게: 받은 원문은 자르지 않는 것이 기본
		QueueBatches:        64,
		BatchMaxLines:       512,
		ShutdownTimeout:     10 * time.Second,
	}
}

// Listener는 수신 리스너 하나다. 모양은 ops-metrics.yaml의 ListenerSpec(S5)이다 — 포트·프로토콜만 가진다(IC-R1).
type Listener struct {
	ID string `json:"id"`
	// Name은 사람이 붙이는 이름이다. 비면 ID와 같게 보인다.
	Name     string `json:"name"`
	Protocol string `json:"protocol"` // udp | tcp | http (tls는 단계 2)
	Bind     string `json:"bind"`
	Port     int    `json:"port"`
	// DeviceType·FormatVersion은 S4까지의 칸이다. 옛 설정 파일이 기동에 실패하지 않게 받기만 하고 쓰지 않는다
	// (ops-metrics.yaml "S5 리스너 변경과 호환 방침"과 같다). 파서는 장비가 고른다(IC-R6).
	DeviceType    string `json:"device_type,omitempty"`
	FormatVersion string `json:"format_version,omitempty"`
	TLSProfile    string `json:"tls_profile,omitempty"`
	// RecvBufferBytes는 UDP SO_RCVBUF. 0이면 settings 값.
	RecvBufferBytes int   `json:"recv_buffer_bytes"`
	Enabled         *bool `json:"enabled"`
}

// IsEnabled는 enabled가 생략되면 true다(ListenerSpec 기본값).
func (l Listener) IsEnabled() bool { return l.Enabled == nil || *l.Enabled }

// Device는 씨앗 장비 하나다(첫 기동 씨앗, IC-D10). 모양은 device-registry.yaml DeviceSpec에서 ingest가 쓰는 칸이다.
// 스냅샷이 하나도 없을 때(개발·벤치를 server 없이 띄울 때) 식별 표로도 쓴다.
type Device struct {
	ID       uint64 `json:"id"`
	Name     string `json:"name"`
	SiteID   uint32 `json:"site_id"`
	TenantID uint32 `json:"tenant_id"` // 온프레미스 기본 0 (ADR-0002)
	// DeviceType은 장비 유형 이름(device-type 사전의 name, 예: NGFW)이다. 장비 유형의 기본 로그 유형으로 파싱한다.
	DeviceType     string   `json:"device_type"`
	IdentMode      string   `json:"ident_mode,omitempty"`
	SourceIPs      []string `json:"source_ips"`
	Hostnames      []string `json:"hostnames,omitempty"`
	AllowedSources []string `json:"allowed_sources,omitempty"`
	LogTypeID      string   `json:"log_type_id,omitempty"`
	Timezone       string   `json:"timezone,omitempty"`
	// TokenSHA256은 HTTP 수집 토큰의 SHA-256 16진수다(원문이 아니다 — 설정 파일에 비밀을 두지 않는다, AGENTS.md §8).
	TokenSHA256 []string `json:"token_sha256,omitempty"`
	// Addr·DeviceID는 S4까지의 칸이다(source_ips·id와 같은 뜻). 옛 설정 파일을 그대로 읽으려고 받는다.
	Addr     string `json:"addr,omitempty"`
	DeviceID uint64 `json:"device_id,omitempty"`
}

// File은 설정 파일 전체다.
type File struct {
	Settings  map[string]string `json:"settings"`
	Listeners []Listener        `json:"listeners"`
	Devices   []Device          `json:"devices"`
}

// Config는 검증을 마친 설정이다.
type Config struct {
	Raw       map[string]string // data.journal.* 키를 journal.LoadConfig에 넘긴다
	Ingest    Settings
	Listeners []Listener
	Devices   []Device
}

// maxConfigBytes는 설정 파일 상한이다. 장비 수천 대를 적어도 넉넉하다.
const maxConfigBytes = 16 << 20

// listenerID는 ops-metrics.yaml Listener.id의 패턴이다.
var listenerID = regexp.MustCompile(`^[a-z0-9][a-z0-9_-]{0,63}$`)

// MaxListenerNameBytes는 ListenerSpec.name의 상한(maxLength 64)이다.
const MaxListenerNameBytes = 64

// ValidListenerID는 id가 ops-metrics.yaml Listener.id 패턴을 따르는지 본다.
func ValidListenerID(id string) bool { return listenerID.MatchString(id) }

// Load는 설정 파일을 읽고 검증한다.
func Load(path string) (*Config, error) {
	f, err := os.Open(path) // #nosec G304 -- 운영자가 플래그로 준 설정 파일이다
	if err != nil {
		return nil, fmt.Errorf("설정 파일 열기 실패: %w", err)
	}
	data, readErr := io.ReadAll(io.LimitReader(f, maxConfigBytes+1))
	if err := errors.Join(readErr, f.Close()); err != nil {
		return nil, fmt.Errorf("설정 파일 읽기 실패: %w", err)
	}
	if len(data) > maxConfigBytes {
		return nil, fmt.Errorf("설정 파일이 상한 %d바이트를 넘는다", maxConfigBytes)
	}
	return Parse(data)
}

// LoadWithShared는 공유 Journal 설정 파일(sharedJournalPath, 비면 쓰지 않는다)을 먼저 읽고 설정 파일을 합쳐 검증한다
// (docs/spec/operations.md §4.4: ingest·realtime·forwarder가 같은 Journal 설정을 읽는다). 같은 data.journal.* 키가 두 파일에
// 함께 있으면 오류다 — 두 값이 갈라지지 않게.
func LoadWithShared(path, sharedJournalPath string) (*Config, error) {
	cfg, err := Load(path)
	if err != nil || sharedJournalPath == "" {
		return cfg, err
	}
	shared, err := journal.LoadSharedSettings(sharedJournalPath)
	if err != nil {
		return nil, err
	}
	if cfg.Raw, err = journal.MergeSharedSettings(shared, cfg.Raw); err != nil {
		return nil, err
	}
	return cfg, nil
}

// Parse는 설정 JSON을 해석하고 검증한다. 모르는 최상위 칸은 오류다(오타를 조용히 넘기지 않는다).
func Parse(data []byte) (*Config, error) {
	var file File
	dec := json.NewDecoder(bytes.NewReader(data))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&file); err != nil {
		return nil, fmt.Errorf("설정 해석 실패: %w", err)
	}
	cfg := &Config{Raw: file.Settings, Listeners: file.Listeners, Devices: file.Devices}
	if cfg.Raw == nil {
		cfg.Raw = map[string]string{}
	}
	var err error
	if cfg.Ingest, err = parseSettings(cfg.Raw); err != nil {
		return nil, err
	}
	seen := map[string]bool{}
	ports := map[string]bool{}
	enabled := 0
	for i, l := range cfg.Listeners {
		if l.IsEnabled() {
			enabled++
		}
		if len(l.Name) > MaxListenerNameBytes {
			return nil, fmt.Errorf("listeners[%d]: name이 %d바이트를 넘는다", i, MaxListenerNameBytes)
		}
		if !listenerID.MatchString(l.ID) {
			return nil, fmt.Errorf("listeners[%d]: id %q는 [a-z0-9][a-z0-9_-]{0,63}이어야 한다", i, l.ID)
		}
		if seen[l.ID] {
			return nil, fmt.Errorf("listeners[%d]: id %q가 겹친다", i, l.ID)
		}
		seen[l.ID] = true
		switch l.Protocol {
		case "udp", "tcp", "http":
		case "tls":
			return nil, fmt.Errorf("listeners[%d]: tls는 단계 2 범위다", i)
		default:
			return nil, fmt.Errorf("listeners[%d]: 모르는 protocol %q", i, l.Protocol)
		}
		if l.Port < 0 || l.Port > 65535 { // 0은 테스트용 임의 포트
			return nil, fmt.Errorf("listeners[%d]: port %d", i, l.Port)
		}
		key := l.Protocol + "/" + strconv.Itoa(l.Port)
		if l.Port != 0 && ports[key] {
			return nil, fmt.Errorf("listeners[%d]: %s가 겹친다", i, key)
		}
		ports[key] = true
	}
	if enabled > cfg.Ingest.ListenersMax {
		return nil, fmt.Errorf("켜진 리스너 %d개가 상한 %s=%d를 넘는다", enabled, KeyListenersMax, cfg.Ingest.ListenersMax)
	}
	ids := map[uint64]bool{}
	addrs := map[netip.Addr]bool{}
	for i := range cfg.Devices {
		d := &cfg.Devices[i]
		if d.ID == 0 {
			d.ID = d.DeviceID
		}
		if d.Addr != "" {
			d.SourceIPs = append(d.SourceIPs, d.Addr)
		}
		if d.ID == 0 {
			return nil, fmt.Errorf("devices[%d]: id 0은 미등록 장비의 값이라 쓸 수 없다", i)
		}
		if ids[d.ID] {
			return nil, fmt.Errorf("devices[%d]: id %d가 겹친다", i, d.ID)
		}
		ids[d.ID] = true
		if d.DeviceType == "" {
			return nil, fmt.Errorf("devices[%d]: device_type(장비 유형 이름)이 필요하다", i)
		}
		for _, ip := range d.SourceIPs {
			a, err := netip.ParseAddr(ip)
			if err != nil {
				return nil, fmt.Errorf("devices[%d]: source_ips %q: %w", i, ip, err)
			}
			if addrs[a.Unmap()] {
				return nil, fmt.Errorf("devices[%d]: source_ips %s가 겹친다", i, ip)
			}
			addrs[a.Unmap()] = true
		}
	}
	return cfg, nil
}

func parseSettings(raw map[string]string) (Settings, error) {
	s := Defaults()
	for k := range raw {
		if strings.HasPrefix(k, KeyPrefix) && !knownKey(k) {
			return s, fmt.Errorf("모르는 설정 키 %s", k)
		}
	}
	var errs []error
	str := func(key string, into *string) {
		if v, ok := raw[key]; ok {
			*into = v
		}
	}
	num := func(key string, into *int, minV, maxV int64) {
		v, ok := raw[key]
		if !ok {
			return
		}
		n, err := parseBytes(v)
		if err != nil || n < minV || n > maxV {
			errs = append(errs, fmt.Errorf("%s=%q: %d~%d 범위의 정수(바이트 단위 접미어 허용)여야 한다", key, v, minV, maxV))
			return
		}
		*into = int(n)
	}
	dur := func(key string, into *time.Duration) {
		v, ok := raw[key]
		if !ok {
			return
		}
		d, err := time.ParseDuration(v)
		if err != nil || d <= 0 {
			errs = append(errs, fmt.Errorf("%s=%q: 양의 기간이어야 한다", key, v))
			return
		}
		*into = d
	}
	str(KeyMetricsAddr, &s.MetricsAddr)
	num(KeyListenersMax, &s.ListenersMax, 1, 1024)
	var maxReq int
	num(KeyHTTPMaxRequestBytes, &maxReq, 1, 1<<30)
	if maxReq > 0 {
		s.HTTPMaxRequestBytes = int64(maxReq)
	}
	num(KeyHTTPMaxLines, &s.HTTPMaxLines, 1, 1_000_000)
	num(KeyHTTPMaxLineBytes, &s.HTTPMaxLineBytes, 1, 16<<20)
	num(KeySyslogMaxMessageBytes, &s.SyslogMaxMessageBytes, 480, 1<<20) // RFC 5426 §3.2: 480 이상
	num(KeyTCPMaxConnections, &s.TCPMaxConnections, 1, 1_000_000)
	num(KeyTCPMaxConnectionsPerSource, &s.TCPMaxConnectionsPerSource, 1, 1_000_000)
	dur(KeyTCPIdleTimeout, &s.TCPIdleTimeout)
	num(KeyUDPRecvBufferBytes, &s.UDPRecvBufferBytes, 0, 1<<30)
	str(KeyConfigServerURL, &s.ConfigServerURL)
	str(KeyConfigDir, &s.ConfigDir)
	str(KeyContentDir, &s.ContentDir)
	str(KeyQuarantineDir, &s.QuarantineDir)
	dur(KeyConfigWait, &s.ConfigWait)
	if s.ConfigWait > 60*time.Second || s.ConfigWait < time.Second {
		// 1초 미만이면 요청의 wait가 0초가 되어 server가 기다리지 않고 바로 답한다 — long-poll이 바쁜 고리가 된다.
		errs = append(errs, fmt.Errorf("%s: 1초 이상 60초 이하여야 한다(ingest-config.yaml wait maximum)", KeyConfigWait))
	}
	var snapMax, qMax int
	num(KeyConfigMaxSnapshotBytes, &snapMax, 1<<20, 1<<30)
	if snapMax > 0 {
		s.ConfigMaxSnapshotBytes = int64(snapMax)
	}
	num(KeyCandidatesMax, &s.CandidatesMax, 1, 100_000)
	dur(KeyEventTimeMaxPast, &s.EventTimeMaxPast)
	dur(KeyEventTimeMaxFuture, &s.EventTimeMaxFuture)
	dur(KeyQuarantineRetain, &s.QuarantineRetention)
	num(KeyQuarantineBytes, &qMax, 1<<20, 1<<40)
	if qMax > 0 {
		s.QuarantineMaxBytes = int64(qMax)
	}
	num(KeyReprocessEPS, &s.ReprocessEPS, 1, 1_000_000)
	if u := s.ConfigServerURL; u != "" && !strings.HasPrefix(u, "http://") && !strings.HasPrefix(u, "https://") {
		errs = append(errs, fmt.Errorf("%s=%q: http:// 또는 https:// 주소여야 한다", KeyConfigServerURL, u))
	}
	num(KeyMaxRawBytes, &s.MaxRawBytes, 1024, 512<<10) // record 상한 1MiB 안에서 (segment-format.md §7)
	num(KeyParseWorkers, &s.ParseWorkers, 0, 1024)
	num(KeyQueueBatches, &s.QueueBatches, 1, 1_000_000)
	num(KeyBatchMaxLines, &s.BatchMaxLines, 1, 1_000_000)
	dur(KeyShutdownTimout, &s.ShutdownTimeout)
	return s, errors.Join(errs...)
}

func knownKey(k string) bool {
	switch k {
	case KeyMetricsAddr, KeyListenersMax, KeyHTTPMaxRequestBytes, KeyHTTPMaxLines, KeyHTTPMaxLineBytes,
		KeySyslogMaxMessageBytes, KeyTCPMaxConnections, KeyTCPMaxConnectionsPerSource, KeyTCPIdleTimeout, KeyUDPRecvBufferBytes,
		KeyMaxRawBytes, KeyParseWorkers, KeyQueueBatches, KeyBatchMaxLines, KeyShutdownTimout,
		KeyConfigServerURL, KeyConfigDir, KeyConfigWait, KeyConfigMaxSnapshotBytes, KeyContentDir, KeyCandidatesMax, KeyEventTimeMaxPast, KeyEventTimeMaxFuture,
		KeyQuarantineDir, KeyQuarantineRetain, KeyQuarantineBytes, KeyReprocessEPS:
		return true
	}
	return false
}

// parseBytes는 정수 또는 KiB·MiB·GiB 접미어를 읽는다.
func parseBytes(v string) (int64, error) {
	mul := int64(1)
	for suffix, m := range map[string]int64{"KiB": 1 << 10, "MiB": 1 << 20, "GiB": 1 << 30} {
		if strings.HasSuffix(v, suffix) {
			v, mul = strings.TrimSuffix(v, suffix), m
			break
		}
	}
	n, err := strconv.ParseInt(strings.TrimSpace(v), 10, 64)
	if err != nil {
		return 0, err
	}
	if n < 0 || n > math.MaxInt64/mul {
		return 0, fmt.Errorf("범위를 넘는다")
	}
	return n * mul, nil
}
