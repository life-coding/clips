package config

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// 공유 Journal 설정 파일(operations.md §4.4): data.journal.*는 공유 파일에서 Raw로 들어오고, 같은 키가 자기 파일에도 있으면 거절한다.
func TestLoadWithSharedJournal(t *testing.T) {
	dir := t.TempDir()
	shared := filepath.Join(dir, "journal.json")
	own := filepath.Join(dir, "ingest.json")
	write := func(path, body string) {
		t.Helper()
		if err := os.WriteFile(path, []byte(body), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	write(shared, `{"settings": {"data.journal.mode": "durable", "data.journal.root": "/var/lib/clips/journal"}}`)
	write(own, `{"settings": {"data.ingest.metrics_addr": "127.0.0.1:9101"}}`)

	c, err := LoadWithShared(own, shared)
	if err != nil {
		t.Fatal(err)
	}
	if c.Raw["data.journal.mode"] != "durable" || c.Raw["data.journal.root"] != "/var/lib/clips/journal" || c.Ingest.MetricsAddr != "127.0.0.1:9101" {
		t.Fatalf("합친 설정이 다르다: %+v", c.Raw)
	}
	if plain, err := LoadWithShared(own, ""); err != nil || plain.Raw["data.journal.root"] != "" {
		t.Fatalf("공유 파일이 없으면 자기 파일만 읽는다: %v %v", plain, err)
	}

	write(own, `{"settings": {"data.journal.mode": "performance"}}`)
	if _, err := LoadWithShared(own, shared); err == nil || !strings.Contains(err.Error(), "data.journal.mode") {
		t.Fatalf("같은 키는 거절해야 한다: %v", err)
	}
}
