// Journal 저장 모드를 바꿔 다시 띄우면 ingest가 리스너를 열기 전에 옛 자리를 옮기는지(C10, docs/poc/journal-mode-compare.md §6.2).
// 옮기는 일 자체의 경계 상황(실패, 잠금, 이어 하기)은 journal/go/modemigrate_test.go가 본다. 여기서는 시작 순서만 본다.
package app

import (
	"bytes"
	"context"
	"path/filepath"
	"strings"
	"testing"

	journal "github.com/life-coding/clips/journal/go"
)

func TestModeSwitchMigratesOnStart(t *testing.T) {
	base := t.TempDir()
	tmpfs, disk := filepath.Join(base, "tmpfs"), filepath.Join(base, "disk")
	const n = 40
	post := func(a *testApp) {
		t.Helper()
		var body bytes.Buffer
		for i := 0; i < n; i++ {
			body.Write(ndjsonLine(goldenLine(t, "Aips_Event")))
		}
		resp, rb := postNDJSON(t, "http://"+a.addr("ips-http")+"/api/v1/ingest/raw", body.Bytes(), nil)
		if resp.StatusCode != 200 || !strings.Contains(string(rb), `"accepted":40`) {
			t.Fatalf("HTTP %d %s", resp.StatusCode, rb)
		}
		waitFor(t, "Journal 쓰기", func() bool { return a.Registry().Append.Events.Load() >= n })
	}
	stop := func(a *testApp) {
		t.Helper()
		a.stopped = true
		if err := a.Stop(context.Background()); err != nil {
			t.Fatalf("Stop: %v", err)
		}
	}

	// 1. 기본(performance) 모드로 받는다.
	a := startApp(t, map[string]string{"data.journal.mode": "", "data.journal.root": tmpfs, "data.journal.spill_root": disk}, "")
	if a.JournalConfig().Mode != journal.ModePerformance {
		t.Fatalf("기본 모드 = %s, want performance", a.JournalConfig().Mode)
	}
	post(a)
	stop(a)

	// 2. durable로 바꿔 다시 띄운다. 옛 tmpfs의 꼬리(spill 전 레코드 전부)를 옮긴 뒤 받는다.
	a = startApp(t, map[string]string{"data.journal.mode": "durable", "data.journal.root": disk,
		"data.journal.previous_root": tmpfs}, "")
	if cfg := a.JournalConfig(); cfg.Mode != journal.ModeDurable || cfg.Root != disk {
		t.Fatalf("열린 설정 = %s %s, want durable %s(옮기지 못해 옛 자리로 열었다)", cfg.Mode, cfg.Root, disk)
	}
	post(a)
	stop(a)
	if got := len(a.readAll()); got != 2*n {
		t.Fatalf("durable로 옮긴 뒤 레코드 %d건, want %d(tmpfs의 꼬리를 잃었다)", got, 2*n)
	}

	// 3. 다시 performance로. 새 spill_root = 옛 root라 previous_root 없이 옮긴다.
	a = startApp(t, map[string]string{"data.journal.mode": "performance", "data.journal.root": tmpfs,
		"data.journal.spill_root": disk}, "")
	if cfg := a.JournalConfig(); cfg.Mode != journal.ModePerformance || cfg.Root != tmpfs {
		t.Fatalf("열린 설정 = %s %s, want performance %s", cfg.Mode, cfg.Root, tmpfs)
	}
	post(a)
	recs := a.stopAndRead()
	if len(recs) != 3*n {
		t.Fatalf("performance로 옮긴 뒤 레코드 %d건, want %d", len(recs), 3*n)
	}
}
