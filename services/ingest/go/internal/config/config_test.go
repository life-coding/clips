package config

import (
	"strings"
	"testing"
	"time"
)

func TestParseDefaultsAndOverrides(t *testing.T) {
	cfg, err := Parse([]byte(`{
		"settings": {"data.journal.root": "/x", "data.ingest.http.max_lines": "100",
			"data.ingest.http.max_request_bytes": "1MiB", "data.ingest.tcp.idle_timeout": "30s"},
		"listeners": [{"id": "fw-udp", "protocol": "udp", "port": 5514, "device_type": "NGFW"}],
		"devices": [{"addr": "10.0.0.1", "device_id": 3, "device_type": "NGFW"}]}`))
	if err != nil {
		t.Fatal(err)
	}
	s := cfg.Ingest
	if s.HTTPMaxLines != 100 || s.HTTPMaxRequestBytes != 1<<20 || s.TCPIdleTimeout != 30*time.Second {
		t.Errorf("덮어쓴 값: %+v", s)
	}
	if s.HTTPMaxLineBytes != 256<<10 || s.SyslogMaxMessageBytes != 65536 {
		t.Errorf("기본값(ingest.yaml 상한 표): %+v", s)
	}
	if cfg.Raw["data.journal.root"] != "/x" || !cfg.Listeners[0].IsEnabled() {
		t.Error("journal 키는 그대로 넘기고, enabled 생략은 true")
	}
	// S4 칸(addr·device_id, 리스너 device_type)은 받아서 새 칸으로 옮긴다 — 옛 설정 파일이 기동에 실패하지 않게.
	if d := cfg.Devices[0]; d.ID != 3 || len(d.SourceIPs) != 1 || d.SourceIPs[0] != "10.0.0.1" {
		t.Errorf("옛 장비 칸: %+v", d)
	}
	if s.ConfigWait != 30*time.Second || s.QuarantineRetention != 7*24*time.Hour || s.QuarantineMaxBytes != 1<<30 ||
		s.CandidatesMax != 1000 || s.ConfigMaxSnapshotBytes != 64<<20 || s.ReprocessEPS != 5000 {
		t.Errorf("설정 스냅샷·격리 기본값(ingest-config.yaml 상한): %+v", s)
	}
}

func TestParseRejects(t *testing.T) {
	cases := map[string]string{
		"모르는 ingest 키":          `{"settings": {"data.ingest.max_lines": "1"}}`,
		"모르는 최상위 칸":             `{"setting": {}}`,
		"범위 밖":                  `{"settings": {"data.ingest.syslog.max_message_bytes": "10"}}`,
		"tls(단계 2)":             `{"listeners": [{"id": "a", "protocol": "tls", "port": 1, "device_type": "NGFW"}]}`,
		"씨앗 장비 유형 없음":           `{"devices": [{"id": 1, "source_ips": ["10.0.0.1"]}]}`,
		"server 주소 모양":          `{"settings": {"data.ingest.config.server_url": "file:///etc/passwd"}}`,
		"long-poll 60초 초과":      `{"settings": {"data.ingest.config.wait": "61s"}}`,
		"long-poll 1초 미만":       `{"settings": {"data.ingest.config.wait": "500ms"}}`,
		"격리 용량 범위":              `{"settings": {"data.ingest.quarantine.max_bytes": "1KiB"}}`,
		"잘못된 id":                `{"listeners": [{"id": "A/../b", "protocol": "udp", "port": 1, "device_type": "NGFW"}]}`,
		"같은 포트":                 `{"listeners": [{"id": "a", "protocol": "udp", "port": 1, "device_type": "NGFW"}, {"id": "b", "protocol": "udp", "port": 1, "device_type": "DDOS"}]}`,
		"device_id 0":           `{"devices": [{"addr": "10.0.0.1", "device_id": 0, "device_type": "NGFW"}]}`,
		"같은 장비 주소(IPv4-mapped)": `{"devices": [{"id": 1, "device_type": "NGFW", "source_ips": ["10.0.0.1"]}, {"id": 2, "device_type": "NGFW", "source_ips": ["::ffff:10.0.0.1"]}]}`,
		"같은 장비 번호":              `{"devices": [{"id": 1, "device_type": "NGFW"}, {"id": 1, "device_type": "IPS"}]}`,
		"리스너 수 상한":              `{"settings": {"data.ingest.listeners.max": "1"}, "listeners": [{"id": "a", "protocol": "udp", "port": 1, "device_type": "NGFW"}, {"id": "b", "protocol": "tcp", "port": 1, "device_type": "NGFW"}]}`,
		"리스너 수 상한 범위":           `{"settings": {"data.ingest.listeners.max": "0"}}`,
		"긴 name":                `{"listeners": [{"id": "a", "name": "` + strings.Repeat("n", 65) + `", "protocol": "udp", "port": 1, "device_type": "NGFW"}]}`,
	}
	for name, js := range cases {
		if _, err := Parse([]byte(js)); err == nil {
			t.Errorf("%s: 오류여야 한다", name)
		}
	}
	// 꺼진 리스너는 상한에 세지 않는다(소켓을 열지 않는다).
	if _, err := Parse([]byte(`{"settings": {"data.ingest.listeners.max": "1"}, "listeners": [{"id": "a", "protocol": "udp", "port": 1, "device_type": "NGFW"}, {"id": "b", "protocol": "tcp", "port": 1, "device_type": "NGFW", "enabled": false}]}`)); err != nil {
		t.Errorf("꺼진 리스너는 상한에 세지 않는다: %v", err)
	}
	if _, err := Parse([]byte(strings.Repeat(" ", 10) + `{}`)); err != nil {
		t.Errorf("빈 설정은 기본값으로 통과: %v", err)
	}
}

func TestExampleConfigLoads(t *testing.T) {
	if _, err := Load("../../ingest.example.json"); err != nil {
		t.Fatalf("ingest.example.json: %v", err)
	}
}

// TestEventTimeBounds: 발생 시각 폭의 기본값은 과거 90일·미래 1일이고 설정 키로 바꾼다(spec/journal/README.md §2.2).
func TestEventTimeBounds(t *testing.T) {
	c, err := Parse([]byte(`{}`))
	if err != nil {
		t.Fatal(err)
	}
	if c.Ingest.EventTimeMaxPast != 90*24*time.Hour || c.Ingest.EventTimeMaxFuture != 24*time.Hour {
		t.Fatalf("기본값 %v %v", c.Ingest.EventTimeMaxPast, c.Ingest.EventTimeMaxFuture)
	}
	c, err = Parse([]byte(`{"settings": {"data.ingest.event_time.max_past": "4320h", "data.ingest.event_time.max_future": "2h"}}`))
	if err != nil {
		t.Fatal(err)
	}
	if c.Ingest.EventTimeMaxPast != 180*24*time.Hour || c.Ingest.EventTimeMaxFuture != 2*time.Hour {
		t.Fatalf("설정 값 %v %v", c.Ingest.EventTimeMaxPast, c.Ingest.EventTimeMaxFuture)
	}
	if _, err := Parse([]byte(`{"settings": {"data.ingest.event_time.max_future": "0s"}}`)); err == nil {
		t.Fatal("0은 받지 않는다")
	}
}
