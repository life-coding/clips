//go:build integration

// loggen → ingest-go(UDP·TCP·HTTP) → Journal → store 소비자 → ClickHouse(clips_d) 왕복 통합 테스트.
//
//	go test -tags integration -p 1 ./services/ingest/go/...
//
// -p 1: clickhouse 패키지의 통합 테스트와 같은 clips_d 테이블을 쓴다. 패키지를 동시에 돌리지 않는다.
//
// loggen(tools/loggen, B 흐름)을 빌드해서 실제 장비 포맷 그대로 보내고, Journal에 들어간
// 레코드 수와 ClickHouse 행 수가 loggen이 보냈다고 보고한 수와 같은지(유실·중복 0) 본다.
// ClickHouse는 deploy/compose의 공유 인스턴스, DB는 D 흐름의 clips_d만 쓴다(AGENTS.md §6).
// 접속은 CLIPS_CH_URL·CLIPS_CH_USER·CLIPS_CH_PASSWORD로 바꿀 수 있다(기본은 개발용 가짜 값).
package app

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"net"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
	"time"

	"github.com/life-coding/clips/services/ingest/go/internal/parse"
)

// 장비 종류별 PoC 모듈(schemagen.Modules의 DeviceTypes·ParserID와 같다). 장비는 리스너가 아니라 줄로 식별한다
// (ingest-config.md §4.2): 모두 127.0.0.1에서 오므로 NGFW·IPS는 syslog 호스트 이름(loggen이 RFC 5424 HOSTNAME에
// "<장비 종류>-NN"을 적는다)으로, 봉투가 없는 DDOS는 출발지 IP로 가른다.
var families = []struct {
	deviceType string
	modules    string
	moduleIDs  []uint32
	device     string   // 씨앗 장비 JSON(번호·장비 유형 제외)
	args       []string // 장비 종류별 loggen 인자
}{
	{"NGFW", "traffic_allow,traffic_deny,security_ips", []uint32{2101, 2102, 2201}, hostDevice("NGFW"), nil},
	{"DDOS", "dpxIps,Attack_Start,Attack_End", []uint32{3020, 3170, 3171}, `"source_ips": ["127.0.0.1"]`, nil},
	{"IPS", "Aips_Event", []uint32{1000004}, hostDevice("IPS"), []string{"--syslog-header", "always"}},
}

func hostDevice(prefix string) string {
	return fmt.Sprintf(`"ident_mode": "hostname_first", "allowed_sources": ["127.0.0.1"], "source_ips": [],
		"hostnames": ["%[1]s-01", "%[1]s-02", "%[1]s-03", "%[1]s-04"]`, prefix)
}

// 전송 방식: loggen --proto와 --tcp-framing.
var transports = []struct {
	name, listenerProto string
	args                []string
}{
	{"udp", "udp", []string{"--proto", "udp"}},
	{"tcp-octet", "tcp", []string{"--proto", "tcp", "--tcp-framing", "octet-counting"}},
	{"tcp-newline", "tcp", []string{"--proto", "tcp", "--tcp-framing", "newline"}},
	// HTTP는 장비 토큰이 필수가 됐다(IC-R17). loggen이 토큰을 보내게 되면(tools/ 후속) 다시 넣는다.
}

const perRun = 2000

func buildLoggen(t *testing.T) string {
	t.Helper()
	bin := filepath.Join(t.TempDir(), "loggen")
	if runtime.GOOS == "windows" {
		bin += ".exe" // exec는 확장자 없는 파일을 실행 파일로 찾지 않는다
	}
	cmd := exec.Command("go", "build", "-o", bin, "./tools/loggen")
	cmd.Dir = repoRoot(t)
	if out, err := cmd.CombinedOutput(); err != nil {
		t.Fatalf("loggen 빌드 실패: %v\n%s", err, out)
	}
	return bin
}

func TestLoggenRoundTrip(t *testing.T) {
	loggen := buildLoggen(t)

	// 장비 종류 × 전송 방식마다 리스너 하나. 리스너는 장비 종류를 모른다 — 씨앗 장비가 줄의 장비를 정한다.
	var listeners, devices []string
	for i, f := range families {
		for _, tr := range transports {
			listeners = append(listeners, fmt.Sprintf(`{"id": %q, "protocol": %q, "bind": "127.0.0.1", "port": 0}`,
				listenerID(f.deviceType, tr.name), tr.listenerProto))
		}
		devices = append(devices, fmt.Sprintf(`{"id": %d, "device_type": %q, %s}`, i+1, f.deviceType, f.device))
	}
	ch := newCHClient(t)
	ch.reset(t)
	t.Setenv("CLIPS_TEST_CH_PASSWORD", ch.password)
	a := startAppFull(t, strings.Join(listeners, ","), map[string]string{
		"data.journal.segment_bytes":         "64MiB",
		"data.ingest.udp.recv_buffer_bytes":  "16MiB",
		"data.store.clickhouse.url":          ch.url,
		"data.store.clickhouse.database":     chDatabase,
		"data.store.clickhouse.user":         ch.user,
		"data.store.clickhouse.password_env": "CLIPS_TEST_CH_PASSWORD",
		"data.store.clickhouse.create_ddl":   filepath.Join(repoRoot(t), "schema", "ddl", "clickhouse", "create.sql"),
	}, "["+strings.Join(devices, ",")+"]")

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
			args = append(args, f.args...)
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
	waitForLong(t, "ClickHouse 저장", 60*time.Second, func() bool {
		m, _ := a.StoreMetrics()
		return m.RecordsWritten+m.RecordsRejected >= sent
	})
	sm, _ := a.StoreMetrics()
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
	for _, l := range reg.Listeners() {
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

	// ClickHouse: 테이블별 행 수와 고유 offset 수가 같고(중복 0), 합이 보낸 수와 같다(유실 0).
	var rows, distinct uint64
	chByModule := map[uint32]int{}
	for _, tb := range []string{"log_traffic", "log_threat", "log_ddos"} {
		var n, d uint64
		if _, err := fmt.Sscan(ch.query(t, "SELECT count(), uniqExact(journal_offset) FROM "+tb+" FORMAT TSV"), &n, &d); err != nil {
			t.Fatal(err)
		}
		rows, distinct = rows+n, distinct+d
		for _, line := range strings.Split(ch.query(t, "SELECT module_id, count() FROM "+tb+" GROUP BY module_id FORMAT TSV"), "\n") {
			var id uint32
			var c int
			if _, err := fmt.Sscan(line, &id, &c); err == nil {
				chByModule[id] = c
			}
		}
	}
	t.Logf("ClickHouse 행 %d, 고유 offset %d, 런너 written %d rejected %d retries %d", rows, distinct, sm.RecordsWritten, sm.RecordsRejected, sm.Retries)
	if rows != sent || distinct != rows {
		t.Fatalf("ClickHouse 행 %d(고유 %d) ≠ 보낸 %d", rows, distinct, sent)
	}
	for id, n := range byModule {
		if chByModule[id] != n {
			t.Errorf("module_id %d: Journal %d, ClickHouse %d", id, n, chByModule[id])
		}
	}
	if got := ch.query(t, "SELECT sum(event_count) FROM rollup_stats_1m"); got != fmt.Sprint(sent) {
		t.Errorf("롤업 event_count %s ≠ %d", got, sent)
	}

	// 값 대조(F9 후속 2): 비교 키 컬럼, 장비 Map(dev.* 질의 이름), 비교 키 Map, 목록 값이 Journal 레코드와 같다.
	// 행 수만 보면 커서 모드 writer가 필드를 놓쳐도(값이 NULL·빈 Map) 통과한다.
	c := verifyStoredValues(t, ch, recs)
	if c.modelKeys == 0 || c.modelKeyNulls == 0 || c.deviceStrings == 0 || c.deviceStrKeys == 0 ||
		c.devDotNames == 0 || c.deviceLists == 0 {
		t.Errorf("대조한 칸 종류 중 0인 것이 있다(증명하지 못함): %+v", c)
	}
}

func waitForLong(t *testing.T, what string, d time.Duration, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(d)
	for !cond() {
		if time.Now().After(deadline) {
			t.Fatalf("%s: 시간 초과", what)
		}
		time.Sleep(50 * time.Millisecond)
	}
}

func listenerID(deviceType, transport string) string {
	return strings.ToLower(deviceType) + "-" + transport
}

// TestUnregisteredToClickHouse: 미등록 장비의 줄(봉투만 읽고 원문 저장, device_id 0 + FLAG_DEVICE_UNKNOWN, module_id 0)이
// 저장 소비자에서 거절되지 않고 원문 테이블 log_raw에 들어가는지 본다(F10, ingest-config.md IC-R5·D2·D3). 등록 장비 줄은
// 카테고리 테이블로 간다. 검색 API(ClickHouseEngine)가 log_raw를 읽는지는 F10 RawTableTest와 server 왕복이 본다.
func TestUnregisteredToClickHouse(t *testing.T) {
	ch := newCHClient(t)
	ch.reset(t)
	t.Setenv("CLIPS_TEST_CH_PASSWORD", ch.password)
	a := startAppFull(t, `{"id": "syslog-udp", "protocol": "udp", "bind": "127.0.0.1", "port": 0}`, map[string]string{
		"data.store.clickhouse.url":          ch.url,
		"data.store.clickhouse.database":     chDatabase,
		"data.store.clickhouse.user":         ch.user,
		"data.store.clickhouse.password_env": "CLIPS_TEST_CH_PASSWORD",
		"data.store.clickhouse.create_ddl":   filepath.Join(repoRoot(t), "schema", "ddl", "clickhouse", "create.sql"),
	}, `[{"id": 7, "device_type": "DDOS", "source_ips": ["192.0.2.77"]}]`) // 127.0.0.1은 등록하지 않았다
	const n = 25
	conn, err := net.Dial("udp", a.Addr("syslog-udp").String())
	if err != nil {
		t.Fatal(err)
	}
	for i := 0; i < n; i++ {
		if _, err := fmt.Fprintf(conn, "<13>Dec  6 10:00:00 strayhost app: unregistered line %d", i); err != nil {
			t.Fatal(err)
		}
	}
	_ = conn.Close()
	waitForLong(t, "ClickHouse 저장", 30*time.Second, func() bool {
		m, _ := a.StoreMetrics()
		return m.RecordsWritten+m.RecordsRejected >= n
	})
	m, _ := a.StoreMetrics()
	if m.RecordsRejected != 0 || m.RecordsWritten != n {
		t.Fatalf("저장 소비자: written %d rejected %d, 기대 %d·0", m.RecordsWritten, m.RecordsRejected, n)
	}
	got := strings.TrimSpace(ch.query(t, "SELECT count(), countIf(device_id = 0 AND module_id = 0 AND bitAnd(flags, 2048) != 0 "+
		"AND position(raw, 'strayhost') > 0), any(category) FROM log_raw FORMAT TSV"))
	if got != fmt.Sprintf("%d\t%d\traw", n, n) {
		t.Fatalf("log_raw: %q", got)
	}
	if day := strings.TrimSpace(ch.query(t, "SELECT sum(event_count) FROM rollup_device_types_1d WHERE device_id = 0")); day != fmt.Sprint(n) {
		t.Fatalf("장비 유형 일 요약의 미등록 건수 %s, 기대 %d", day, n)
	}
}

// TestNewJournalSameDatabase: Journal을 지우고(재설치·디스크 교체) 같은 ClickHouse DB로 다시 받아도 새 로그가 **모두**
// 저장되는지 본다(C7, store-writer.md §4.1·§4.7). 새 Journal의 offset은 0부터 다시 시작해 DB에 남은 옛 행과 겹친다 —
// 세대 ID가 없을 때는 이 겹친 새 레코드가 "이미 넣음"으로 조용히 버려졌다(B4에서 실제로 겪음).
func TestNewJournalSameDatabase(t *testing.T) {
	ch := newCHClient(t)
	ch.reset(t)
	t.Setenv("CLIPS_TEST_CH_PASSWORD", ch.password)
	settings := map[string]string{
		"data.store.clickhouse.url":          ch.url,
		"data.store.clickhouse.database":     chDatabase,
		"data.store.clickhouse.user":         ch.user,
		"data.store.clickhouse.password_env": "CLIPS_TEST_CH_PASSWORD",
		"data.store.clickhouse.create_ddl":   filepath.Join(repoRoot(t), "schema", "ddl", "clickhouse", "create.sql"),
	}
	const n = 40
	run := func(round string) string {
		t.Helper()
		// startAppFull은 부를 때마다 새 Journal 디렉터리(t.TempDir)를 쓴다 — 두 번째 부름이 "Journal을 지우고 새로 만든" 상황이다.
		a := startAppFull(t, `{"id": "syslog-udp", "protocol": "udp", "bind": "127.0.0.1", "port": 0}`, settings, "[]")
		conn, err := net.Dial("udp", a.Addr("syslog-udp").String())
		if err != nil {
			t.Fatal(err)
		}
		for i := 0; i < n; i++ {
			if _, err := fmt.Fprintf(conn, "<13>Dec  7 10:00:00 host app: %s line %d", round, i); err != nil {
				t.Fatal(err)
			}
			time.Sleep(time.Millisecond) // 한 배치에 몰리지 않게 — 여러 배치·offset 경계를 만든다
		}
		_ = conn.Close()
		waitForLong(t, "ClickHouse 저장("+round+")", 30*time.Second, func() bool {
			m, _ := a.StoreMetrics()
			return m.RecordsWritten+m.RecordsRejected >= n
		})
		m, _ := a.StoreMetrics()
		if m.RecordsRejected != 0 {
			t.Fatalf("%s: 거절 %d", round, m.RecordsRejected)
		}
		a.stopped = true
		if err := a.Stop(context.Background()); err != nil {
			t.Fatal(err)
		}
		return strings.TrimSpace(ch.query(t, "SELECT any(journal_generation) FROM log_raw WHERE position(raw, '"+round+" ') > 0"))
	}
	g1 := run("first")
	g2 := run("second")
	if len(g1) != 32 || len(g2) != 32 || g1 == g2 {
		t.Fatalf("세대 %q, %q — 32자이고 서로 달라야 한다", g1, g2)
	}
	got := strings.TrimSpace(ch.query(t, "SELECT countIf(position(raw, 'first ') > 0), countIf(position(raw, 'second ') > 0), "+
		"uniqExact(journal_generation, journal_offset) FROM log_raw FORMAT TSV"))
	if got != fmt.Sprintf("%d\t%d\t%d", n, n, 2*n) {
		t.Fatalf("첫 Journal·새 Journal·(세대, offset) 고유 = %q, 기대 %d·%d·%d — 새 Journal의 로그가 빠졌다", got, n, n, 2*n)
	}
}
