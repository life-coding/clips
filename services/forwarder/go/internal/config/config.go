// Package config는 forwarder의 부트스트랩 설정 파일을 읽는다.
//
// 전송 규칙의 단일 기준은 server의 PostgreSQL이다(forwarding.md §4.9). 이 파일은 server 주소, 내부 포트, 로컬 스냅샷 디렉터리,
// Journal 위치(data.journal.*)만 가진다 — 규칙을 담지 않는다. 설정을 모르면 아무것도 보내지 않는다(§4.9 기동 복원).
//
//	{"settings": {"data.journal.root": "/var/lib/ingest/journal", "data.forwarding.server_url": "http://127.0.0.1:8081"}}
//
// 키 이름은 ADR-0008 규칙(data.forwarding.*, data.journal.*)을 따른다. data.journal.* 키는 journal.LoadConfig가 그대로 읽는다.
package config

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"

	journal "github.com/life-coding/clips/journal/go"
)

// 설정 키 (forwarding.yaml: data.forwarding.server_url, ops-metrics.yaml: data.forwarding.metrics_addr).
const (
	KeyPrefix = "data.forwarding."

	KeyServerURL        = KeyPrefix + "server_url"
	KeyMetricsAddr      = KeyPrefix + "metrics_addr"
	KeyInstance         = KeyPrefix + "instance"
	KeyConfigDir        = KeyPrefix + "config.dir"
	KeyConfigWait       = KeyPrefix + "config.wait"
	KeyMaxSnapshotBytes = KeyPrefix + "config.max_snapshot_bytes"
)

// 기본값.
const (
	// DefaultMetricsAddr는 내부 포트다(ops-metrics.yaml: forwarder 9401). /internal/*는 외부 노출 금지라 루프백만 받는다.
	DefaultMetricsAddr = "127.0.0.1:9401"
	// DefaultWait는 long-poll 대기다(forwarding.yaml snapshot wait 최대 60초, IC-D6의 30초와 같게).
	DefaultWait = 30 * time.Second
	// DefaultMaxSnapshotBytes는 스냅샷 본문 상한이다(forwarding.yaml "상한": 16 MiB).
	DefaultMaxSnapshotBytes = 16 << 20
	// maxFileBytes는 설정 파일 자체의 상한이다(적대적 입력 — 운영자 파일이지만 크기를 묶는다).
	maxFileBytes = 1 << 20
)

// Config는 forwarder 설정이다.
type Config struct {
	// Settings는 평평한 키 맵 전체다(data.journal.* 포함).
	Settings         map[string]string
	ServerURL        string
	MetricsAddr      string
	Instance         string
	ConfigDir        string
	Wait             time.Duration
	MaxSnapshotBytes int64
}

type fileShape struct {
	Settings map[string]string `json:"settings"`
}

// Load는 설정 파일을 읽고 검증한다. 공유 Journal 설정 파일 없이 읽는다 — LoadWithShared(path, "")와 같다.
func Load(path string) (*Config, error) {
	return LoadWithShared(path, "")
}

// LoadWithShared는 공유 Journal 설정 파일(sharedJournalPath, 비면 쓰지 않는다)을 먼저 읽고 자기 설정 파일을 합쳐 검증한다
// (docs/spec/operations.md §4.4). 같은 data.journal.* 키가 두 파일에 함께 있으면 오류다.
func LoadWithShared(path, sharedJournalPath string) (*Config, error) {
	var shared map[string]string
	if sharedJournalPath != "" {
		var err error
		if shared, err = journal.LoadSharedSettings(sharedJournalPath); err != nil {
			return nil, err
		}
	}
	f, err := os.Open(path) //nolint:gosec // 운영자가 준 설정 파일 경로다(명령행 인자)
	if err != nil {
		return nil, fmt.Errorf("설정 파일을 열 수 없다: %w", err)
	}
	body, rerr := io.ReadAll(io.LimitReader(f, maxFileBytes+1))
	if err := errors.Join(rerr, f.Close()); err != nil {
		return nil, fmt.Errorf("설정 파일을 읽을 수 없다: %w", err)
	}
	if len(body) > maxFileBytes {
		return nil, fmt.Errorf("설정 파일이 %d바이트를 넘는다", maxFileBytes)
	}
	return ParseWithShared(body, shared)
}

// Parse는 설정 본문을 읽고 검증한다.
func Parse(body []byte) (*Config, error) {
	return ParseWithShared(body, nil)
}

// ParseWithShared는 공유 Journal 설정(shared, nil이면 없음)을 앞에 합쳐 설정 본문을 읽고 검증한다.
func ParseWithShared(body []byte, shared map[string]string) (*Config, error) {
	var shape fileShape
	dec := json.NewDecoder(bytes.NewReader(body))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&shape); err != nil {
		return nil, fmt.Errorf("설정 파일 모양이 맞지 않다: %w", err)
	}
	s := shape.Settings
	if s == nil {
		s = map[string]string{}
	}
	s, mergeErr := journal.MergeSharedSettings(shared, s)
	if mergeErr != nil {
		return nil, mergeErr
	}
	known := map[string]bool{KeyServerURL: true, KeyMetricsAddr: true, KeyInstance: true, KeyConfigDir: true,
		KeyConfigWait: true, KeyMaxSnapshotBytes: true}
	for k := range s {
		if strings.HasPrefix(k, KeyPrefix) && !known[k] {
			// 오타난 키가 조용히 무시되면 운영자는 값을 바꿨다고 믿는다(journal.LoadConfig와 같은 규칙).
			return nil, fmt.Errorf("모르는 설정 키 %q", k)
		}
	}
	c := &Config{Settings: s, MetricsAddr: DefaultMetricsAddr, Wait: DefaultWait, MaxSnapshotBytes: DefaultMaxSnapshotBytes}
	get := func(k string) string { return strings.TrimSpace(s[k]) }
	if v := get(KeyServerURL); v != "" {
		u, err := url.Parse(v)
		if err != nil || (u.Scheme != "http" && u.Scheme != "https") || u.Host == "" {
			return nil, fmt.Errorf("%s가 http(s) 주소가 아니다", KeyServerURL)
		}
		c.ServerURL = strings.TrimRight(v, "/")
	}
	if v := get(KeyMetricsAddr); v != "" {
		c.MetricsAddr = v
	}
	if err := checkLoopback(c.MetricsAddr); err != nil {
		return nil, fmt.Errorf("%s: %w", KeyMetricsAddr, err)
	}
	c.Instance = get(KeyInstance)
	if len(c.Instance) > 64 {
		return nil, fmt.Errorf("%s가 64자를 넘는다", KeyInstance)
	}
	if v := get(KeyConfigWait); v != "" {
		d, err := time.ParseDuration(v)
		// 1초 미만이면 요청의 wait가 0초가 되어 server가 기다리지 않고 바로 답한다 — long-poll이 바쁜 고리가 된다.
		if err != nil || d < time.Second || d > 60*time.Second {
			return nil, fmt.Errorf("%s는 1~60s 기간이다", KeyConfigWait)
		}
		c.Wait = d
	}
	if v := get(KeyMaxSnapshotBytes); v != "" {
		n, err := strconv.ParseInt(v, 10, 64)
		if err != nil || n < 1<<10 || n > 256<<20 {
			return nil, fmt.Errorf("%s는 1KiB~256MiB 바이트 수다", KeyMaxSnapshotBytes)
		}
		c.MaxSnapshotBytes = n
	}
	jcfg, err := journal.LoadConfig("received", s)
	if err != nil {
		return nil, err
	}
	c.ConfigDir = get(KeyConfigDir)
	if c.ConfigDir == "" {
		c.ConfigDir = filepath.Join(filepath.Dir(filepath.Clean(jcfg.Root)), "forwarder-config")
	}
	return c, nil
}

// JournalConfig는 스트림의 Journal 설정이다.
func (c *Config) JournalConfig(stream string) (journal.Config, error) {
	return journal.LoadConfig(stream, c.Settings)
}

// checkLoopback은 내부 포트가 루프백에만 열리는지 본다(/internal/*는 외부 노출 금지 — ADR-0008, forwarding.md §4.11).
func checkLoopback(addr string) error {
	host, _, err := net.SplitHostPort(addr)
	if err != nil {
		return fmt.Errorf("host:port가 아니다: %w", err)
	}
	if host == "localhost" {
		return nil
	}
	ip := net.ParseIP(host)
	if ip == nil || !ip.IsLoopback() {
		return errors.New("내부 API는 루프백 주소에만 연다")
	}
	return nil
}
