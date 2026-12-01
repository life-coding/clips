//go:build integration

// loggen → ingest-go(UDP·TCP·HTTP) → Journal 왕복 통합 테스트.
//
//	go test -tags integration -run TestLoggenRoundTrip ./services/ingest/go/internal/app/
//
// loggen(tools/loggen, B 흐름)을 빌드해서 실제 장비 포맷 그대로 보내고, Journal에 들어간
// 레코드 수가 loggen이 보냈다고 보고한 수와 같은지(유실·중복 0) 본다. 루프백만 쓰고 외부
// 서비스는 쓰지 않는다.
//
// TODO(D1): F9의 DDL이 병합되면 Journal → store 소비자 → ClickHouse(clips_d)까지 이어서 본다.
package app

import (
	"bytes"
	"encoding/json"
	"fmt"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"

	"github.com/life-coding/clips/services/ingest/go/internal/parse"
)

// 장비 종류별 PoC 모듈(schemagen.Modules의 DeviceTypes·ParserID와 같다).
var families = []struct {
	deviceType string
	modules    string
	moduleIDs  []uint32
}{
	{"XTG", "traffic_allow,traffic_deny,security_ips", []uint32{2101, 2102, 2201}},
	{"DPX", "dpxIps,Attack_Start,Attack_End", []uint32{3020, 3170, 3171}},
	{"TG", "tgFirewallAllow,tgFirewallBlock,tgIps", []uint32{1020, 1021, 1100}},
	{"AIPS", "Aips_Event", []uint32{1000004}},
}

// 전송 방식: loggen --proto와 --tcp-framing.
var transports = []struct {
	name, listenerProto string
	args                []string
}{
	{"udp", "udp", []string{"--proto", "udp"}},
	{"tcp-octet", "tcp", []string{"--proto", "tcp", "--tcp-framing", "octet-counting"}},
	{"tcp-newline", "tcp", []string{"--proto", "tcp", "--tcp-framing", "newline"}},
	{"http", "http", []string{"--proto", "http", "--http-gzip"}},
}

const perRun = 2000

func buildLoggen(t *testing.T) string {
	t.Helper()
	bin := filepath.Join(t.TempDir(), "loggen")
	cmd := exec.Command("go", "build", "-o", bin, "./tools/loggen")
	cmd.Dir = repoRoot(t)
	if out, err := cmd.CombinedOutput(); err != nil {
		t.Fatalf("loggen 빌드 실패: %v\n%s", err, out)
	}
	return bin
}

func TestLoggenRoundTrip(t *testing.T) {
	loggen := buildLoggen(t)

	// 장비 종류 × 전송 방식마다 리스너 하나. 장비 식별 v0는 리스너 설정이 장비 종류를 정한다.
	var listeners []string
	for _, f := range families {
		for _, tr := range transports {
			listeners = append(listeners, fmt.Sprintf(`{"id": %q, "protocol": %q, "bind": "127.0.0.1", "port": 0, "device_type": %q}`,
				listenerID(f.deviceType, tr.name), tr.listenerProto, f.deviceType))
		}
	}
	a := startAppWith(t, strings.Join(listeners, ","), map[string]string{
		"data.journal.segment_bytes":        "64MiB",
		"data.ingest.udp.recv_buffer_bytes": "16MiB",
	})

	want := map[uint32]bool{}
	var sent uint64
	for _, f := range families {
		for _, id := range f.moduleIDs {
			want[id] = true
		}
		for _, tr := range transports {
			addr := a.Addr(listenerID(f.deviceType, tr.name)).String()
			args := append([]string{"--addr", addr, "--module", f.modules, "--count", fmt.Sprint(perRun),
				"--eps", "20000", "--json", "--seed", "7"}, tr.args...)
			cmd := exec.Command(loggen, args...)
			cmd.Dir = repoRoot(t)
			var stdout, stderr bytes.Buffer
			cmd.Stdout, cmd.Stderr = &stdout, &stderr
			if err := cmd.Run(); err != nil {
				t.Fatalf("loggen %s %s: %v\n%s", f.deviceType, tr.name, err, stderr.String())
			}
			var sum struct {
				Generated  uint64 `json:"generated_events_total"`
				SendErrors uint64 `json:"send_errors_total"`
			}
			if err := json.Unmarshal(stdout.Bytes(), &sum); err != nil {
				t.Fatalf("loggen 요약: %v\n%s", err, stdout.String())
			}
			if sum.Generated != perRun || sum.SendErrors != 0 {
				t.Fatalf("loggen %s %s: 생성 %d, 전송 오류 %d", f.deviceType, tr.name, sum.Generated, sum.SendErrors)
			}
			sent += sum.Generated
		}
	}

	reg := a.Registry()
	waitFor(t, "append", func() bool { return reg.Append.Events.Load() >= sent })
	recs := a.stopAndRead()

	byModule := map[uint32]int{}
	failed, partial := 0, 0
	for _, r := range recs {
		byModule[r.GetModuleId()]++
		if r.GetFlags()&parse.FlagParseFailed != 0 {
			failed++
		}
		if r.GetFlags()&parse.FlagParsePartial != 0 {
			partial++
		}
	}
	for _, l := range reg.Listeners {
		if l.Oversize.Load()+l.Truncated.Load() != 0 {
			t.Errorf("%s: 상한 초과 %d, 잘림 %d", l.ID, l.Oversize.Load(), l.Truncated.Load())
		}
		if l.Protocol != "udp" {
			continue
		}
		if d, ok := l.KernelDrops(); ok && d != 0 {
			t.Errorf("%s: 커널 UDP drop %d", l.ID, d)
		}
	}
	t.Logf("보냄 %d, Journal %d, 모듈별 %v, 파싱 실패 %d, 부분 %d", sent, len(recs), byModule, failed, partial)
	if uint64(len(recs)) != sent {
		t.Fatalf("Journal 레코드 %d ≠ loggen이 보낸 %d (유실 또는 중복)", len(recs), sent)
	}
	for id := range byModule {
		if !want[id] {
			t.Errorf("기대하지 않은 module_id %d (%d건)", id, byModule[id])
		}
	}
	if failed != 0 {
		t.Errorf("파싱 실패 %d건 — loggen은 스키마 포맷 그대로 만든다", failed)
	}
}

// startAppWith는 리스너 목록(JSON 배열 원소들)을 직접 준다.
func startAppWith(t *testing.T, listeners string, extra map[string]string) *testApp {
	t.Helper()
	return startAppFull(t, listeners, extra, "")
}

func listenerID(deviceType, transport string) string {
	return strings.ToLower(deviceType) + "-" + transport
}
