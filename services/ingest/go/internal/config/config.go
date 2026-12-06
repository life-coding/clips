// Package config는 ingest-go의 설정 파일을 읽고 검증한다.
//
// 형식은 JSON 하나다(외부 의존성 없이 읽기 위해). 키 이름은 ADR-0008의 네임스페이스
// 규칙(data.ingest.*, data.journal.*)을 따르는 평평한 settings 맵과, 구조가 있는
// listeners·devices 배열로 나눈다. data.journal.* 키는 journal.LoadConfig가 그대로 읽는다.
//
//	{
//	  "settings": {"data.journal.root": "/var/lib/ingest/journal", "data.ingest.metrics_addr": "127.0.0.1:9101"},
//	  "listeners": [{"id": "ngfw-udp", "protocol": "udp", "port": 5514, "device_type": "NGFW"}],
//	  "devices": [{"addr": "10.0.0.1", "device_id": 12, "site_id": 1}]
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
	KeyTCPIdleTimeout        = KeyPrefix + "tcp.idle_timeout"
	KeyUDPRecvBufferBytes    = KeyPrefix + "udp.recv_buffer_bytes"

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
	TCPMaxConnections     int           // 리스너 하나의 동시 연결 상한
	TCPIdleTimeout        time.Duration // 이 시간 동안 아무것도 안 오면 연결을 닫는다(slowloris 방지)
	UDPRecvBufferBytes    int           // SO_RCVBUF 기본값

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
		TCPIdleTimeout:        5 * time.Minute,
		UDPRecvBufferBytes:    8 << 20,
		MaxRawBytes:           256 << 10, // HTTP 줄 상한과 같게: 받은 원문은 자르지 않는 것이 기본
		QueueBatches:          64,
		BatchMaxLines:         512,
		ShutdownTimeout:       10 * time.Second,
	}
}

// Listener는 수신 리스너 하나다. 모양은 ops-metrics.yaml의 ListenerSpec + 장비 식별 칸.
type Listener struct {
	ID string `json:"id"`
	// Name은 사람이 붙이는 이름이다. 비면 ID와 같게 보인다.
	Name     string `json:"name"`
	Protocol string `json:"protocol"` // udp | tcp | http (tls는 단계 2)
	Bind     string `json:"bind"`
	Port     int    `json:"port"`
	// DeviceType은 이 리스너로 들어오는 장비의 종류 이름(device-type 사전의 name)이다.
	// 장비 식별 v0: 리스너 설정 + 송신 주소 (docs/architecture.md §4.1).
	DeviceType    string `json:"device_type"`
	FormatVersion string `json:"format_version"`
	// RecvBufferBytes는 UDP SO_RCVBUF. 0이면 settings 값.
	RecvBufferBytes int   `json:"recv_buffer_bytes"`
	Enabled         *bool `json:"enabled"`
}

// IsEnabled는 enabled가 생략되면 true다(ListenerSpec 기본값).
func (l Listener) IsEnabled() bool { return l.Enabled == nil || *l.Enabled }

// Device는 등록 장비 하나다. 송신 주소로 찾는다.
type Device struct {
	Addr     string `json:"addr"`
	DeviceID uint64 `json:"device_id"`
	SiteID   uint32 `json:"site_id"`
	TenantID uint32 `json:"tenant_id"` // 온프레미스 기본 0 (ADR-0002)
	// DeviceType이 비면 받은 리스너의 장비 종류를 쓴다.
	DeviceType string `json:"device_type"`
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
		if l.DeviceType == "" {
			return nil, fmt.Errorf("listeners[%d]: device_type이 필요하다(파서 선택 키)", i)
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
	addrs := map[netip.Addr]bool{}
	for i, d := range cfg.Devices {
		a, err := netip.ParseAddr(d.Addr)
		if err != nil {
			return nil, fmt.Errorf("devices[%d]: addr %q: %w", i, d.Addr, err)
		}
		if addrs[a.Unmap()] {
			return nil, fmt.Errorf("devices[%d]: addr %s가 겹친다", i, d.Addr)
		}
		addrs[a.Unmap()] = true
		if d.DeviceID == 0 {
			return nil, fmt.Errorf("devices[%d]: device_id 0은 미등록 장비의 값이라 쓸 수 없다", i)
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
	dur(KeyTCPIdleTimeout, &s.TCPIdleTimeout)
	num(KeyUDPRecvBufferBytes, &s.UDPRecvBufferBytes, 0, 1<<30)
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
		KeySyslogMaxMessageBytes, KeyTCPMaxConnections, KeyTCPIdleTimeout, KeyUDPRecvBufferBytes,
		KeyMaxRawBytes, KeyParseWorkers, KeyQueueBatches, KeyBatchMaxLines, KeyShutdownTimout:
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
