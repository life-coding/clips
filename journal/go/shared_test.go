package journal

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestParseSharedSettingsAcceptsJournalKeys(t *testing.T) {
	got, err := ParseSharedSettings([]byte(`{"settings": {"data.journal.mode": "performance",
		"data.journal.root": "/run/clips/journal", "data.journal.spill_root": "/var/lib/clips/journal",
		"data.journal.streams.received.min_retention": "1h"}}`))
	if err != nil {
		t.Fatal(err)
	}
	if got[KeyRoot] != "/run/clips/journal" || got[KeyMode] != "performance" || len(got) != 4 {
		t.Fatalf("읽은 값이 다르다: %v", got)
	}
}

func TestParseSharedSettingsRejects(t *testing.T) {
	cases := map[string]string{
		"다른 앞머리 키":   `{"settings": {"data.ingest.metrics_addr": "127.0.0.1:9101"}}`,
		"모르는 journal 키": `{"settings": {"data.journal.rooot": "/x"}}`,
		"모르는 최상위 칸":   `{"settings": {}, "listeners": []}`,
		"settings 없음":  `{}`,
		"뒤에 남은 값":     `{"settings": {}} {"settings": {}}`,
		"JSON 아님":     `mode=durable`,
	}
	for name, body := range cases {
		t.Run(name, func(t *testing.T) {
			if _, err := ParseSharedSettings([]byte(body)); err == nil {
				t.Fatalf("받아 주면 안 된다: %s", body)
			}
		})
	}
}

func TestMergeSharedSettingsRejectsSameKey(t *testing.T) {
	shared := map[string]string{KeyRoot: "/run/clips/journal", KeyMode: "performance"}
	own := map[string]string{KeyRoot: "/dev/shm/ingest/journal", "data.ingest.metrics_addr": "127.0.0.1:9101"}
	_, err := MergeSharedSettings(shared, own)
	if err == nil || !strings.Contains(err.Error(), KeyRoot) {
		t.Fatalf("같은 키는 기동을 거절해야 한다: %v", err)
	}
	if strings.Contains(err.Error(), "/dev/shm") {
		t.Fatalf("오류에 값을 넣지 않는다: %v", err)
	}
}

func TestMergeSharedSettingsCombines(t *testing.T) {
	shared := map[string]string{KeyRoot: "/run/clips/journal", KeyMode: "performance"}
	own := map[string]string{"data.ingest.metrics_addr": "127.0.0.1:9101"}
	got, err := MergeSharedSettings(shared, own)
	if err != nil {
		t.Fatal(err)
	}
	if len(got) != 3 || got[KeyRoot] != "/run/clips/journal" || got["data.ingest.metrics_addr"] != "127.0.0.1:9101" {
		t.Fatalf("합친 값이 다르다: %v", got)
	}
	if len(own) != 1 {
		t.Fatal("입력 맵을 바꾸면 안 된다")
	}
	if same, err := MergeSharedSettings(nil, own); err != nil || len(same) != 1 {
		t.Fatalf("공유 파일이 없으면 자기 설정 그대로다: %v %v", same, err)
	}
}

func TestLoadSharedSettingsFileLimits(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "journal.json")
	if err := os.WriteFile(path, []byte(`{"settings": {"data.journal.mode": "durable", "data.journal.root": "/var/lib/clips/journal"}}`), 0o600); err != nil {
		t.Fatal(err)
	}
	got, err := LoadSharedSettings(path)
	if err != nil || got[KeyMode] != "durable" {
		t.Fatalf("읽지 못했다: %v %v", got, err)
	}
	big := filepath.Join(dir, "big.json")
	if err := os.WriteFile(big, []byte(`{"settings": {"data.journal.root": "`+strings.Repeat("a", maxSharedFileBytes)+`"}}`), 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := LoadSharedSettings(big); err == nil {
		t.Fatal("상한을 넘는 파일은 거절한다")
	}
	if _, err := LoadSharedSettings(filepath.Join(dir, "none.json")); err == nil {
		t.Fatal("없는 파일은 오류다")
	}
}
