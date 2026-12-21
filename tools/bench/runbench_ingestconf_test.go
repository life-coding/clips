package main

import (
	"bufio"
	"encoding/json"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
)

// shellBlock은 run-bench.sh에서 start로 시작하는 줄부터 end 줄까지를 떼어 낸다.
func shellBlock(t *testing.T, start, end string) string {
	t.Helper()
	f, err := os.Open(filepath.Join("package", "run-bench.sh"))
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = f.Close() }() //nolint:errcheck // 읽기 전용
	var b strings.Builder
	in := false
	sc := bufio.NewScanner(f)
	for sc.Scan() {
		l := sc.Text()
		if strings.HasPrefix(l, start) {
			in = true
		}
		if in {
			b.WriteString(l + "\n")
			if strings.HasPrefix(l, end) {
				return b.String()
			}
		}
	}
	t.Fatalf("run-bench.sh에서 %s…%s를 찾지 못했다", start, end)
	return ""
}

// TestIngestConfSeedDevices는 run-bench.sh가 ingest-go 설정에 씨앗 장비를 넣는지 본다(작업 B4). ingest-go(D4~)는
// 리스너의 device_type을 무시하고 장비로 파서를 고르므로, 씨앗 장비가 없으면 측정 로그가 전부 미등록 원문이 된다.
// NGFW·IPS는 loggen의 호스트 이름(<종류>-NN), DDOS는 출발지 IP로 식별한다. ingest-java 설정에는 장비 칸을 넣지 않는다.
func TestIngestConfSeedDevices(t *testing.T) {
	bash, err := exec.LookPath("bash")
	if err != nil {
		t.Skip("bash가 없다")
	}
	// write_ingest_conf는 heredoc 안에 "}" 줄이 있어 함수 끝과 헷갈린다. EOF 줄까지 떼고 함수를 닫는다.
	script := "set -eu\n" + shellBlock(t, "DEVICES=(", "LOGGEN_DEVICES=") +
		"declare -A METRICS_PORT=([go]=9101 [java]=9102)\n" +
		shellBlock(t, "write_ingest_conf()", "EOF") + "}\n" +
		"write_ingest_conf go.json go /j ''\nwrite_ingest_conf java.json java /j ''\n"
	dir := t.TempDir()
	cmd := exec.Command(bash, "-s") //nolint:gosec // G204: 테스트가 정한 고정 스크립트
	cmd.Dir = dir
	cmd.Stdin = strings.NewReader(script)
	if out, rerr := cmd.CombinedOutput(); rerr != nil {
		t.Fatalf("bash: %v\n%s", rerr, out)
	}
	type device struct {
		ID         uint64   `json:"id"`
		DeviceType string   `json:"device_type"`
		IdentMode  string   `json:"ident_mode"`
		SourceIPs  []string `json:"source_ips"`
		Hostnames  []string `json:"hostnames"`
		Allowed    []string `json:"allowed_sources"`
	}
	var conf struct {
		Listeners []map[string]any `json:"listeners"`
		Devices   []device         `json:"devices"`
	}
	raw, err := os.ReadFile(filepath.Join(dir, "go.json"))
	if err != nil {
		t.Fatal(err)
	}
	if jerr := json.Unmarshal(raw, &conf); jerr != nil {
		t.Fatalf("go 설정이 JSON이 아니다: %v\n%s", jerr, raw)
	}
	if len(conf.Listeners) != 3 || len(conf.Devices) != 3 {
		t.Fatalf("리스너 %d, 장비 %d\n%s", len(conf.Listeners), len(conf.Devices), raw)
	}
	byType := map[string]device{}
	for _, d := range conf.Devices {
		byType[d.DeviceType] = d
	}
	if d := byType["DDOS"]; len(d.SourceIPs) != 1 || d.SourceIPs[0] != "127.0.0.1" {
		t.Fatalf("DDOS 장비 %+v", d)
	}
	for _, typ := range []string{"NGFW", "IPS"} {
		d := byType[typ]
		if d.IdentMode != "hostname_first" || len(d.Hostnames) != 4 || d.Hostnames[0] != typ+"-01" || len(d.Allowed) != 1 {
			t.Fatalf("%s 장비 %+v", typ, d)
		}
	}
	raw, err = os.ReadFile(filepath.Join(dir, "java.json"))
	if err != nil {
		t.Fatal(err)
	}
	var java map[string]json.RawMessage
	if err := json.Unmarshal(raw, &java); err != nil {
		t.Fatalf("java 설정이 JSON이 아니다: %v\n%s", err, raw)
	}
	if _, ok := java["devices"]; ok {
		t.Fatal("ingest-java 설정에 씨앗 장비가 들어갔다(옛 형식이라 읽지 못한다)")
	}
}

// TestIngestConfJournalMode는 run-bench.sh가 Journal 저장 모드를 설정에 옮기는지 본다(작업 C8 jm 단계).
// 주지 않으면 이 작업 전처럼 durable이고(다른 단계의 측정 조건이 바뀌지 않게), performance면 spill_root가 함께 들어간다.
func TestIngestConfJournalMode(t *testing.T) {
	bash, err := exec.LookPath("bash")
	if err != nil {
		t.Skip("bash가 없다")
	}
	script := "set -eu\n" + shellBlock(t, "DEVICES=(", "LOGGEN_DEVICES=") +
		"declare -A METRICS_PORT=([go]=9101 [java]=9102)\n" +
		shellBlock(t, "write_ingest_conf()", "EOF") + "}\n" +
		"write_ingest_conf default.json go /j ''\n" +
		"JM_JOURNAL_MODE=performance JM_JOURNAL_SPILL=/disk/spill write_ingest_conf perf.json go /dev/shm/j ''\n" +
		"JM_JOURNAL_MODE=durable write_ingest_conf durable.json go /disk/j ''\n"
	dir := t.TempDir()
	cmd := exec.Command(bash, "-s") //nolint:gosec // G204: 테스트가 정한 고정 스크립트
	cmd.Dir = dir
	cmd.Stdin = strings.NewReader(script)
	if out, rerr := cmd.CombinedOutput(); rerr != nil {
		t.Fatalf("bash: %v\n%s", rerr, out)
	}
	for _, tc := range []struct{ file, mode, root, spill string }{
		{"default.json", "durable", "/j", ""},
		{"perf.json", "performance", "/dev/shm/j", "/disk/spill"},
		{"durable.json", "durable", "/disk/j", ""},
	} {
		raw, rerr := os.ReadFile(filepath.Join(dir, tc.file))
		if rerr != nil {
			t.Fatal(rerr)
		}
		var conf struct {
			Settings map[string]string `json:"settings"`
		}
		if jerr := json.Unmarshal(raw, &conf); jerr != nil {
			t.Fatalf("%s가 JSON이 아니다: %v\n%s", tc.file, jerr, raw)
		}
		s := conf.Settings
		if s["data.journal.mode"] != tc.mode || s["data.journal.root"] != tc.root || s["data.journal.spill_root"] != tc.spill {
			t.Errorf("%s: mode=%q root=%q spill_root=%q", tc.file, s["data.journal.mode"], s["data.journal.root"], s["data.journal.spill_root"])
		}
	}
}
