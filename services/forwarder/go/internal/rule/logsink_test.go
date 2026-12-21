package rule

import (
	"bufio"
	"bytes"
	"encoding/json"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	jv1 "github.com/life-coding/clips/journal/go/gen/journalv1alpha1"
	"github.com/life-coding/clips/services/forwarder/go/internal/metrics"
	"github.com/life-coding/clips/services/forwarder/go/internal/snapshot"
	"github.com/life-coding/clips/services/forwarder/go/internal/testsink"
)

// tools/logsink(B1)를 대상으로 한 왕복 시험이다(작업 K1 완료 기준). 다른 프로세스를 빌드·실행하므로 단위 시험과 나눠
// FORWARDER_LOGSINK_TEST=1일 때만 돈다(AGENTS.md §6 "단위 테스트는 외부에 의존하지 않는다"). 부하 시험이 아니다 — 건수가 작다.
//
//	FORWARDER_LOGSINK_TEST=1 go test ./services/forwarder/go/internal/rule/ -run Logsink -v
func TestLogsinkRoundTrip(t *testing.T) {
	if os.Getenv("FORWARDER_LOGSINK_TEST") != "1" {
		t.Skip("FORWARDER_LOGSINK_TEST=1일 때만 돈다")
	}
	bin := buildLogsink(t)
	cases := []struct {
		name, proto string
		failFirst   int
	}{
		{"udp", "udp", 0},
		{"tcp", "tcp", 0},
		{"tcp-reconnect", "tcp", 1}, // 첫 연결을 logsink가 끊는다 → 다시 연결해 확정 위치부터 보낸다
		{"tls", "tls", 0},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			port := freePort(t, c.proto)
			certOut := filepath.Join(t.TempDir(), "logsink-ca.pem")
			args := []string{"--proto", c.proto, "--addr", "127.0.0.1:" + strconv.Itoa(port), "--json", "--duration", "10s",
				"--stats-interval", "0"}
			if c.failFirst > 0 {
				args = append(args, "--fail-first", strconv.Itoa(c.failFirst))
			}
			if c.proto == "tls" {
				args = append(args, "--tls-cert-out", certOut)
			}
			cmd := exec.Command(bin, args...) //nolint:gosec // 시험이 빌드한 바이너리
			var stdout bytes.Buffer
			cmd.Stdout = &stdout
			stderr, err := cmd.StderrPipe()
			if err != nil {
				t.Fatal(err)
			}
			if err = cmd.Start(); err != nil {
				t.Fatal(err)
			}
			ready := make(chan struct{})
			var mu sync.Mutex
			var errLines []string
			go func() {
				sc := bufio.NewScanner(stderr)
				for sc.Scan() {
					line := sc.Text()
					mu.Lock()
					errLines = append(errLines, line)
					mu.Unlock()
					if strings.HasPrefix(line, "수신 중") {
						close(ready)
					}
				}
			}()
			select {
			case <-ready:
			case <-time.After(15 * time.Second):
				mu.Lock()
				defer mu.Unlock()
				t.Fatalf("logsink가 수신을 시작하지 않았다: %q", errLines)
			}

			j := testsink.NewJournal(t)
			r := baseRule(20, c.proto, port)
			r.Format = snapshot.Format{Kind: "syslog"}
			if c.proto == "tls" {
				pemBytes, err := os.ReadFile(certOut) //nolint:gosec // 시험 임시 파일
				if err != nil {
					t.Fatal(err)
				}
				ca := string(pemBytes)
				r.Dest.TLS = &snapshot.TLS{CAPEM: &ca}
			}
			run := start(t, j, r)
			if c.proto != "udp" && c.failFirst == 0 {
				waitState(t, run, metrics.StateSending)
			} else {
				time.Sleep(300 * time.Millisecond)
			}
			// 50건씩 묶어 쓴다(시험 Journal은 커밋마다 fsync한다 — 건마다 쓰면 logsink 실행 시간을 넘긴다).
			const n = 200
			for i := 0; i < n; i += 50 {
				batch := make([]*jv1.JournalRecord, 0, 50)
				for k := range 50 {
					batch = append(batch, rec(i+k))
				}
				j.Append(t, batch...)
				if c.failFirst > 0 && i == 0 {
					time.Sleep(1500 * time.Millisecond) // 끊긴 첫 연결을 알아채고 다시 연결할 시간
				}
			}
			if err := cmd.Wait(); err != nil {
				t.Fatalf("logsink: %v", err)
			}
			var sum struct {
				Frames    int64 `json:"frames_total"`
				Malformed int64 `json:"malformed_total"`
			}
			if err := json.Unmarshal(stdout.Bytes(), &sum); err != nil {
				t.Fatalf("요약을 읽을 수 없다: %q", stdout.String())
			}
			v, _ := run.View(time.Second)
			t.Logf("%s: logsink frames=%d malformed=%d, forwarder sent=%d errors=%d", c.name, sum.Frames, sum.Malformed,
				*v.SentRecordsTotal, *v.SendErrorsTotal)
			if sum.Frames < n || sum.Malformed != 0 {
				t.Fatalf("logsink가 %d건을 다 받지 못했다(최소 1회): frames=%d malformed=%d", n, sum.Frames, sum.Malformed)
			}
			if c.failFirst > 0 && *v.SendErrorsTotal == 0 {
				t.Fatal("끊긴 첫 연결을 알아채지 못했다")
			}
		})
	}
}

func buildLogsink(t *testing.T) string {
	t.Helper()
	root, err := filepath.Abs(filepath.Join("..", "..", "..", "..", ".."))
	if err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(filepath.Join(root, "tools", "logsink")); err != nil {
		t.Skip("tools/logsink가 없다")
	}
	out := filepath.Join(t.TempDir(), "logsink")
	if runtime.GOOS == "windows" {
		out += ".exe"
	}
	cmd := exec.Command("go", "build", "-o", out, "./tools/logsink") //nolint:gosec // 고정 인자
	cmd.Dir = root
	if b, err := cmd.CombinedOutput(); err != nil {
		t.Fatalf("logsink 빌드: %v\n%s", err, b)
	}
	return out
}

func freePort(t *testing.T, proto string) int {
	t.Helper()
	if proto == "udp" {
		pc, err := net.ListenPacket("udp", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		defer pc.Close()
		return pc.LocalAddr().(*net.UDPAddr).Port
	}
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	return ln.Addr().(*net.TCPAddr).Port
}
