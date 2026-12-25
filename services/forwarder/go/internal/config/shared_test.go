package config

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// 공유 Journal 설정 파일(operations.md §4.4): Journal 위치는 공유 파일에서 오고, 같은 키가 자기 파일에도 있으면 거절한다.
func TestLoadWithSharedJournal(t *testing.T) {
	dir := t.TempDir()
	shared := filepath.Join(dir, "journal.json")
	own := filepath.Join(dir, "forwarder.json")
	write := func(path, body string) {
		t.Helper()
		if err := os.WriteFile(path, []byte(body), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	write(shared, `{"settings": {"data.journal.mode": "performance", "data.journal.root": "/run/clips/journal",
		"data.journal.spill_root": "/var/lib/clips/journal"}}`)
	write(own, `{"settings": {"data.forwarding.config.dir": "/var/lib/clips/forwarder"}}`)

	c, err := LoadWithShared(own, shared)
	if err != nil {
		t.Fatal(err)
	}
	jc, err := c.JournalConfig("received")
	if err != nil {
		t.Fatal(err)
	}
	if jc.Root != "/run/clips/journal" || jc.SpillRoot != "/var/lib/clips/journal" || c.ConfigDir != "/var/lib/clips/forwarder" {
		t.Fatalf("공유 파일의 Journal 위치를 쓰지 않았다: %+v %+v", jc, c)
	}

	write(own, `{"settings": {"data.journal.root": "/dev/shm/ingest/journal"}}`)
	if _, err := LoadWithShared(own, shared); err == nil || !strings.Contains(err.Error(), "data.journal.root") {
		t.Fatalf("같은 키는 거절해야 한다: %v", err)
	}
	if _, err := LoadWithShared(own, filepath.Join(dir, "none.json")); err == nil {
		t.Fatal("없는 공유 파일은 오류다")
	}
}
