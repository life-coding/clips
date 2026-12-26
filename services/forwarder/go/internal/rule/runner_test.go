package rule

import (
	"context"
	"encoding/json"
	"fmt"
	"log/slog"
	"strconv"
	"strings"
	"testing"
	"time"

	journal "github.com/life-coding/clips/journal/go"
	jv1 "github.com/life-coding/clips/journal/go/gen/journalv1alpha1"
	"github.com/life-coding/clips/services/forwarder/go/internal/metrics"
	"github.com/life-coding/clips/services/forwarder/go/internal/msgfmt"
	"github.com/life-coding/clips/services/forwarder/go/internal/record"
	"github.com/life-coding/clips/services/forwarder/go/internal/snapshot"
	"github.com/life-coding/clips/services/forwarder/go/internal/testsink"
)

func strp(s string) *string { return &s }

func baseRule(id int64, proto string, port int) snapshot.Rule {
	r := snapshot.Rule{
		RuleID: id, Name: "t", Enabled: true, Stream: "received",
		Dest:   snapshot.Dest{Host: "127.0.0.1", Port: port, Protocol: proto},
		Format: snapshot.Format{Kind: "json"}, MaxMessageBytes: 65536,
	}
	switch proto {
	case "tcp":
		r.Framing = strp("lf")
	case "tls":
		r.Framing = strp("octet")
	}
	return r
}

func rec(i int) *jv1.JournalRecord {
	return &jv1.JournalRecord{
		EventTimeUs: time.Now().UnixMicro(), RecvTimeUs: time.Now().UnixMicro(), DeviceId: 12, DeviceType: 1, ModuleId: 1001,
		Raw: []byte("line " + strconv.Itoa(i)),
	}
}

func start(t *testing.T, j *testsink.Journal, r snapshot.Rule) *Runner {
	t.Helper()
	c, err := Compile(r, msgfmt.NewTables(nil), nil)
	if err != nil {
		t.Fatal(err)
	}
	run := Start(context.Background(), c, Options{JournalConfig: j.Config, Logger: slog.New(slog.DiscardHandler)})
	t.Cleanup(run.Stop)
	return run
}

// uids는 JSON 메시지의 metadata.uid(중복 식별자 "<stream>:<offset>")를 모은다.
func uids(t *testing.T, msgs []string) map[string]int {
	t.Helper()
	out := map[string]int{}
	for _, m := range msgs {
		var v struct {
			Metadata struct {
				UID string `json:"uid"`
			} `json:"metadata"`
		}
		if err := json.Unmarshal([]byte(m), &v); err != nil {
			t.Fatalf("JSON이 아니다: %q", m)
		}
		out[v.Metadata.UID]++
	}
	return out
}

func waitState(t *testing.T, r *Runner, want string) metrics.RuleView {
	t.Helper()
	deadline := time.Now().Add(10 * time.Second)
	for {
		v, _ := r.View(time.Second)
		if v.State == want || time.Now().After(deadline) {
			return v
		}
		time.Sleep(20 * time.Millisecond)
	}
}

func TestTCPStartsAtLatestAndSends(t *testing.T) {
	j := testsink.NewJournal(t)
	j.Append(t, rec(-1), rec(-2)) // 규칙을 만들기 전 로그 — 보내지 않는다(FW-D6)
	sink, err := testsink.StartTCP(nil, false)
	if err != nil {
		t.Fatal(err)
	}
	defer sink.Close()
	run := start(t, j, baseRule(7, "tcp", sink.Port()))
	waitState(t, run, metrics.StateSending)
	first := j.Append(t, rec(0), rec(1), rec(2))
	got := uids(t, sink.WaitFor(3, 5*time.Second))
	for i := range 3 {
		if got[fmt.Sprintf("received:%d", first+uint64(i))] != 1 {
			t.Fatalf("offset %d가 정확히 한 번 오지 않았다: %v", first+uint64(i), got)
		}
	}
	if len(got) != 3 {
		t.Fatalf("규칙 전 로그까지 보냈다: %v", got)
	}
}

// 대상이 끊겼다 돌아오면 마지막 확정 위치부터 다시 보낸다: 빠짐이 없고(최소 1회) 중복은 식별자로 가려낼 수 있다(FW-D3).
func TestTCPReconnectResendsFromCommitted(t *testing.T) {
	j := testsink.NewJournal(t)
	sink, err := testsink.StartTCP(nil, false)
	if err != nil {
		t.Fatal(err)
	}
	defer sink.Close()
	run := start(t, j, baseRule(8, "tcp", sink.Port()))
	waitState(t, run, metrics.StateSending)
	first := j.Append(t, rec(0), rec(1), rec(2), rec(3))
	sink.WaitFor(4, 5*time.Second)
	sink.DropConnections()
	// 끊김을 알아챌 때까지 계속 쓴다(끊긴 TCP에 대한 첫 쓰기는 커널 버퍼에 들어가 성공할 수 있다).
	var last uint64
	for i := range 20 {
		last = j.Append(t, rec(10+i))
		time.Sleep(50 * time.Millisecond)
	}
	total := int(last-first) + 1
	deadline := time.Now().Add(15 * time.Second)
	var got map[string]int
	for time.Now().Before(deadline) {
		got = uids(t, sink.Messages())
		if len(got) >= total {
			break
		}
		time.Sleep(50 * time.Millisecond)
	}
	for off := first; off <= last; off++ {
		if got[fmt.Sprintf("received:%d", off)] == 0 {
			t.Fatalf("offset %d를 잃었다(받은 %d종, 연결 %d번)", off, len(got), sink.Accepted)
		}
	}
	if sink.Accepted < 2 {
		t.Fatalf("다시 연결하지 않았다: %d", sink.Accepted)
	}
	v, _ := run.View(time.Second)
	if *v.SendErrorsTotal == 0 || v.LastError == nil {
		t.Fatalf("끊김을 세지 않았다: %+v", v)
	}
}

func TestTLSVerifiesAndSends(t *testing.T) {
	ca, err := testsink.NewCA()
	if err != nil {
		t.Fatal(err)
	}
	j := testsink.NewJournal(t)
	sink, err := testsink.StartTCP(ca.ServerTLS, true)
	if err != nil {
		t.Fatal(err)
	}
	defer sink.Close()
	r := baseRule(9, "tls", sink.Port())
	r.Format = snapshot.Format{Kind: "syslog"}
	r.Dest.TLS = &snapshot.TLS{CAPEM: &ca.CAPEM}
	run := start(t, j, r)
	waitState(t, run, metrics.StateSending)
	first := j.Append(t, rec(0))
	msgs := sink.WaitFor(1, 5*time.Second)
	if len(msgs) != 1 || !strings.Contains(msgs[0], fmt.Sprintf(`[fwd@0 off="%d"] line 0`, first)) {
		t.Fatalf("syslog 5424 + 중복 식별자가 오지 않았다: %q", msgs)
	}
}

func TestTLSRejectsUnknownCA(t *testing.T) {
	ca, err := testsink.NewCA()
	if err != nil {
		t.Fatal(err)
	}
	other, err := testsink.NewCA()
	if err != nil {
		t.Fatal(err)
	}
	j := testsink.NewJournal(t)
	sink, err := testsink.StartTCP(ca.ServerTLS, true)
	if err != nil {
		t.Fatal(err)
	}
	defer sink.Close()
	r := baseRule(10, "tls", sink.Port())
	r.Dest.TLS = &snapshot.TLS{CAPEM: &other.CAPEM}
	run := start(t, j, r)
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		v, _ := run.View(time.Second)
		if v.LastError != nil {
			if !strings.HasPrefix(*v.LastError, "tls:") || v.DisconnectedSince == nil {
				t.Fatalf("분류가 틀렸다: %q", *v.LastError)
			}
			return
		}
		time.Sleep(20 * time.Millisecond)
	}
	t.Fatal("믿을 수 없는 CA에 연결했다")
}

func TestUDPSendsDatagrams(t *testing.T) {
	j := testsink.NewJournal(t)
	sink, err := testsink.StartUDP()
	if err != nil {
		t.Fatal(err)
	}
	defer sink.Close()
	r := baseRule(11, "udp", sink.Port())
	r.Format = snapshot.Format{Kind: "raw"}
	run := start(t, j, r)
	waitState(t, run, metrics.StateSending)
	j.Append(t, rec(0), rec(1))
	msgs := sink.WaitFor(2, 5*time.Second)
	if len(msgs) != 2 || msgs[0] != "line 0" || msgs[1] != "line 1" {
		t.Fatalf("got %q", msgs)
	}
	v, _ := run.View(time.Second)
	if v.DisconnectedSince != nil {
		t.Fatal("UDP는 끊김을 알 수 없다(disconnected_since는 늘 null)")
	}
}

func TestScopeTenantAndSkipFlag(t *testing.T) {
	j := testsink.NewJournal(t)
	sink, err := testsink.StartTCP(nil, false)
	if err != nil {
		t.Fatal(err)
	}
	defer sink.Close()
	r := baseRule(12, "tcp", sink.Port())
	r.Format = snapshot.Format{Kind: "raw"}
	r.Scope = json.RawMessage(`{"op":"in","field":"device_type","values":[{"type":"int64","value":1}]}`)
	run := start(t, j, r)
	waitState(t, run, metrics.StateSending)
	other := rec(1)
	other.DeviceType = 4
	tenant := rec(2)
	tenant.TenantId = 9
	skip := rec(3)
	skip.Flags = record.FlagSkipForward
	j.Append(t, rec(0), other, tenant, skip, rec(4))
	sink.WaitFor(2, 5*time.Second)
	time.Sleep(200 * time.Millisecond) // 걸러야 할 레코드가 뒤늦게 오지 않는지 본다
	msgs := sink.Messages()
	if len(msgs) != 2 || msgs[0] != "line 0" || msgs[1] != "line 4" {
		t.Fatalf("got %q", msgs)
	}
	v, _ := run.View(time.Second)
	if *v.FilteredRecordsTotal != 3 {
		t.Fatalf("filtered=%d", *v.FilteredRecordsTotal)
	}
}

// 확정 위치가 지워졌으면(보류 한도를 넘음) 잃은 구간을 기록하고 남은 가장 오래된 곳에서 이어 간다(FW-D2).
func TestGapIsRecordedAndSkipped(t *testing.T) {
	j := testsink.NewJournal(t)
	cfg, _ := j.Config("received")
	// 규칙 소비자가 offset 0에 멈춰 있는 상태를 만든다.
	reader, err := journal.OpenReader(cfg, journal.ReaderConfig{Consumer: "forward-13", Start: journal.StartEarliest})
	if err != nil {
		t.Fatal(err)
	}
	if err = reader.CommitOffset(0, 0); err != nil {
		t.Fatal(err)
	}
	if err = reader.Close(); err != nil {
		t.Fatal(err)
	}
	for i := range 3 {
		j.Append(t, rec(i))
		if err = j.Writer.Rotate(); err != nil {
			t.Fatal(err)
		}
	}
	j.DropOldestSegments(t, 2)
	earliest, err := journal.EarliestOffset(cfg)
	if err != nil || earliest == 0 {
		t.Fatalf("earliest=%d err=%v", earliest, err)
	}
	sink, err := testsink.StartTCP(nil, false)
	if err != nil {
		t.Fatal(err)
	}
	defer sink.Close()
	r := baseRule(13, "tcp", sink.Port())
	r.Format = snapshot.Format{Kind: "raw"}
	run := start(t, j, r)
	msgs := sink.WaitFor(1, 5*time.Second)
	if len(msgs) == 0 || msgs[0] != "line 2" {
		t.Fatalf("남은 가장 오래된 레코드부터 보내지 않았다: %q", msgs)
	}
	v, _ := run.View(time.Second)
	if *v.GapsTotal != 1 || len(v.Gaps) != 1 || v.Gaps[0].FromOffset != 0 || v.Gaps[0].ToOffset != earliest {
		t.Fatalf("잃은 구간: %+v", v.Gaps)
	}
}

func TestUpdateSwapsFormatAndDest(t *testing.T) {
	j := testsink.NewJournal(t)
	a, err := testsink.StartTCP(nil, false)
	if err != nil {
		t.Fatal(err)
	}
	defer a.Close()
	b, err := testsink.StartTCP(nil, false)
	if err != nil {
		t.Fatal(err)
	}
	defer b.Close()
	r := baseRule(14, "tcp", a.Port())
	r.Format = snapshot.Format{Kind: "raw"}
	run := start(t, j, r)
	waitState(t, run, metrics.StateSending)
	j.Append(t, rec(0))
	a.WaitFor(1, 5*time.Second)

	r.Dest.Port = b.Port()
	r.Format = snapshot.Format{Kind: "syslog"}
	c, err := Compile(r, msgfmt.NewTables(nil), nil)
	if err != nil {
		t.Fatal(err)
	}
	run.Update(c)
	time.Sleep(300 * time.Millisecond)
	j.Append(t, rec(1))
	// 바꾼 순간 확정하지 않은 line 0도 새 대상으로 다시 갈 수 있다(마지막 확정 위치부터 이어 보낸다 — 최소 1회).
	var msgs []string
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		msgs = b.Messages()
		if len(msgs) > 0 && strings.HasSuffix(msgs[len(msgs)-1], "line 1") {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	found := false
	for _, m := range msgs {
		if strings.HasSuffix(m, "line 1") && strings.HasPrefix(m, "<") {
			found = true
		}
	}
	if !found {
		t.Fatalf("새 대상·형식으로 보내지 않았다: %q", msgs)
	}
}

func TestCompileRejectsBadRules(t *testing.T) {
	bad := []func(*snapshot.Rule){
		func(r *snapshot.Rule) { r.Stream = "x" },
		func(r *snapshot.Rule) { r.Dest.Protocol = "http" },
		func(r *snapshot.Rule) { r.Dest.Port = 0 },
		func(r *snapshot.Rule) { r.Framing = nil },
		func(r *snapshot.Rule) { r.MaxMessageBytes = 10 },
		func(r *snapshot.Rule) { r.Format.Kind = "cef" },
		func(r *snapshot.Rule) { r.Dest.TLS = &snapshot.TLS{} },
		func(r *snapshot.Rule) { r.Scope = json.RawMessage(`{"op":"regex","field":"user","pattern":"x"}`) },
	}
	for i, mut := range bad {
		r := baseRule(1, "tcp", 514)
		mut(&r)
		if _, err := Compile(r, msgfmt.NewTables(nil), nil); err == nil {
			t.Errorf("%d: 거절하지 않았다", i)
		}
	}
	r := baseRule(1, "tls", 6514)
	r.Dest.TLS = &snapshot.TLS{CAPEM: strp("not a pem"), ClientKeyPEM: strp("dev-not-a-real-key")}
	_, err := Compile(r, msgfmt.NewTables(nil), nil)
	if err == nil || strings.Contains(err.Error(), "dev-not-a-real-key") {
		t.Fatalf("TLS 자료 오류에 비밀 값이 나오거나 거절하지 않았다: %v", err)
	}
}

// 범위 조건의 IP 대역(cidr, FW-D8 · spec/ir README §3.8): 대역 안의 출발지만 보낸다.
func TestScopeCIDR(t *testing.T) {
	j := testsink.NewJournal(t)
	sink, err := testsink.StartTCP(nil, false)
	if err != nil {
		t.Fatal(err)
	}
	defer sink.Close()
	r := baseRule(15, "tcp", sink.Port())
	r.Format = snapshot.Format{Kind: "raw"}
	r.Scope = json.RawMessage(`{"op":"in","field":"src_ip","values":[{"type":"cidr","value":"10.0.0.0/8"},{"type":"cidr","value":"2001:db8::/32"}]}`)
	run := start(t, j, r)
	waitState(t, run, metrics.StateSending)
	withIP := func(i int, ip []byte) *jv1.JournalRecord {
		x := rec(i)
		x.Fields = []*jv1.Field{{FieldId: 11, Value: &jv1.Field_Ip{Ip: ip}}} // src_ip
		return x
	}
	mapped := []byte{0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xff, 0xff, 10, 0, 0, 1} // ::ffff:10.0.0.1 — IPv4 대역에 맞지 않는다(3.51)
	v6 := []byte{0x20, 0x01, 0x0d, 0xb8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 9}
	j.Append(t, withIP(0, []byte{10, 9, 8, 7}), withIP(1, []byte{192, 168, 0, 1}), withIP(2, mapped), rec(3), withIP(4, v6))
	sink.WaitFor(2, 5*time.Second)
	waitFor(t, "범위 밖 3건을 셈", func() bool {
		v, _ := run.View(time.Second)
		return *v.FilteredRecordsTotal == 3
	})
	if msgs := sink.Messages(); len(msgs) != 2 || msgs[0] != "line 0" || msgs[1] != "line 4" {
		t.Fatalf("got %q", msgs)
	}
}

// TestExpandedRawSentWhenAnyRowMatches: 원본 그대로 형식에서 펼침 묶음은 행 하나라도 범위에 맞으면 머리 원문을 한 번 보낸다.
// 머리가 범위에 맞지 않아도 그렇다. 예전에는 범위를 머리에만 견주고 맞는 행은 건너뛰어 원문이 한 번도 나가지 않았다.
func TestExpandedRawSentWhenAnyRowMatches(t *testing.T) {
	j := testsink.NewJournal(t)
	sink, err := testsink.StartTCP(nil, false)
	if err != nil {
		t.Fatal(err)
	}
	defer sink.Close()
	r := baseRule(16, "tcp", sink.Port())
	r.Format = snapshot.Format{Kind: "raw"}
	r.Scope = json.RawMessage(`{"op":"in","field":"src_ip","values":[{"type":"cidr","value":"10.0.0.0/8"}]}`)
	run := start(t, j, r)
	waitState(t, run, metrics.StateSending)
	// group은 펼침 묶음 하나다. ips[i]는 i번째 행의 src_ip이고, 원문은 머리(0번)에만 있다.
	group := func(name string, ips ...byte) []*jv1.JournalRecord {
		out := make([]*jv1.JournalRecord, len(ips))
		for i, last := range ips {
			x := rec(0)
			x.Raw = nil
			if i == 0 {
				x.Raw = []byte(name)
			}
			x.ExpandIndex, x.ExpandCount = uint32(i), uint32(len(ips))
			x.Fields = []*jv1.Field{{FieldId: 11, Value: &jv1.Field_Ip{Ip: []byte{last, 0, 0, 1}}}}
			out[i] = x
		}
		return out
	}
	var recs []*jv1.JournalRecord
	recs = append(recs, group("row matches", 192, 10, 192)...) // 머리는 밖, 가운데 행이 맞는다 → 1번
	recs = append(recs, group("none", 192, 172)...)            // 아무것도 맞지 않는다 → 0번
	recs = append(recs, group("head matches", 10, 10)...)      // 머리와 행이 다 맞는다 → 1번(두 번 아님)
	recs = append(recs, rec(9))                                // 펼치지 않은 레코드는 그대로 거른다(src_ip 없음 → 밖)
	j.Append(t, recs...)
	waitFor(t, "범위 밖 셈", func() bool {
		v, _ := run.View(time.Second)
		return *v.FilteredRecordsTotal == 5 // 머리 192, 행 192, 192, 172, 펼치지 않은 레코드
	})
	time.Sleep(200 * time.Millisecond)
	if msgs := sink.Messages(); len(msgs) != 2 || msgs[0] != "row matches" || msgs[1] != "head matches" {
		t.Fatalf("got %q", msgs)
	}
}
