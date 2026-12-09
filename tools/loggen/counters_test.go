// loggen counters(B5)의 명령줄 경로 테스트: 과거 구간 채우기가 구간 수만큼 줄을 쓰는지, 나쁜 값을 거절하는지.
package main

import (
	"bufio"
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestRunCountersBackfill(t *testing.T) {
	dir := t.TempDir()
	out := filepath.Join(dir, "counters.log")
	stdout, err := os.Create(filepath.Join(dir, "stdout.json"))
	if err != nil {
		t.Fatal(err)
	}
	defer stdout.Close()
	stderr, err := os.Create(filepath.Join(dir, "stderr.txt"))
	if err != nil {
		t.Fatal(err)
	}
	defer stderr.Close()

	// 10분 = 60구간. bridgePort는 장비 2 × (존 3 + 합계 1) = 8줄/구간.
	args := []string{
		"--module", "Attack_Start,Attack_End,bridgePort",
		"--devices", "2", "--zones", "3", "--interval", "10s",
		"--attack-every", "2m", "--attack-min", "30s", "--attack-max", "1m",
		"--start", "2026-12-09T00:00:00Z", "--end", "2026-12-09T00:10:00Z",
		"--out", out, "--json",
	}
	if err := runCounters(context.Background(), args, stdout, stderr); err != nil {
		t.Fatal(err)
	}
	raw, err := os.ReadFile(stdout.Name())
	if err != nil {
		t.Fatal(err)
	}
	var sum counterSummary
	if err := json.Unmarshal(raw, &sum); err != nil {
		t.Fatalf("요약 JSON: %v\n%s", err, raw)
	}
	if sum.Ticks != 60 {
		t.Fatalf("구간 %d, 기대 60", sum.Ticks)
	}

	f, err := os.Open(out)
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	var bridge, starts, ends int64
	sc := bufio.NewScanner(f)
	sc.Buffer(make([]byte, 64<<10), 1<<20)
	for sc.Scan() {
		cols := strings.Split(sc.Text(), "`")
		switch cols[5] {
		case "3014":
			bridge++
		case "3170":
			starts++
		case "3171":
			ends++
		default:
			t.Fatalf("모르는 모듈 코드 %q", cols[5])
		}
	}
	if err := sc.Err(); err != nil {
		t.Fatal(err)
	}
	if bridge != 60*8 {
		t.Errorf("bridgePort %d줄, 기대 480", bridge)
	}
	if starts == 0 || starts != sum.AttacksStarted || ends > starts {
		t.Errorf("공격 시작 %d, 끝 %d, 요약 %d", starts, ends, sum.AttacksStarted)
	}
	if sum.Lines != bridge+starts+ends {
		t.Errorf("요약 줄 수 %d ≠ 파일 %d", sum.Lines, bridge+starts+ends)
	}
}

func TestParseCounterFlagsRejects(t *testing.T) {
	for _, args := range [][]string{
		{"--source-ip", "not-an-ip"},
		{"extra"},
	} {
		if _, _, err := parseCounterFlags(args, &strings.Builder{}); err == nil {
			t.Errorf("%v를 받았다", args)
		}
	}
}
