package msgfmt

import (
	"encoding/json"
	"strings"
	"testing"

	"google.golang.org/protobuf/proto"

	jv1 "github.com/life-coding/clips/journal/go/gen/journalv1alpha1"
	"github.com/life-coding/clips/services/forwarder/go/internal/record"
	"github.com/life-coding/clips/services/forwarder/go/internal/snapshot"
)

// 원본은 schema/log-schema.json의 example 값으로 만든 가짜 줄이다(실제 고객 로그가 아니다).
const sampleRaw = "1`0`2`2025-12-17 09:00:00`fw-01`10.1.2.3`443`deny"

func strp(s string) *string { return &s }

func testTables() *Tables {
	return NewTables(&snapshot.Snapshot{
		Devices: []snapshot.Device{
			{ID: 12, TenantID: 0, Name: "edge fw\n01", SourceIP: strp("192.0.2.10")}, // 공백·제어 문자는 HOSTNAME에서 빠진다
			{ID: 13, TenantID: 0, Name: "", SourceIP: strp("192.0.2.11")},
		},
		DeviceTypes:   []snapshot.DeviceType{{Code: 1, Name: "NGFW"}},
		LogTypeFields: []snapshot.LogTypeField{{FieldID: 900001, Name: "my_field", OCSFPath: strp("unmapped.my.field")}},
	})
}

func testView(t *testing.T, mut func(*jv1.JournalRecord)) *record.View {
	t.Helper()
	rec := &jv1.JournalRecord{
		EventTimeUs: 1_765_962_000_123_456, RecvTimeUs: 1_765_962_001_000_000, DeviceId: 12, DeviceType: 1, ModuleId: 1001,
		Raw: []byte(sampleRaw),
		Fields: []*jv1.Field{
			{FieldId: 9, Value: &jv1.Field_Str{Str: "deny"}},
			{FieldId: 10, Value: &jv1.Field_I64{I64: 4}},
			{FieldId: 11, Value: &jv1.Field_Ip{Ip: []byte{10, 1, 2, 3}}},
			{FieldId: 12, Value: &jv1.Field_I64{I64: 51000}},
			{FieldId: 15, Value: &jv1.Field_I64{I64: 443}},
			{FieldId: 900001, Value: &jv1.Field_Str{Str: "q\"uote\x01"}},
		},
	}
	if mut != nil {
		mut(rec)
	}
	b, err := proto.Marshal(rec)
	if err != nil {
		t.Fatal(err)
	}
	var v record.View
	if err := v.Parse(b); err != nil {
		t.Fatal(err)
	}
	return &v
}

func TestRawIsUnchanged(t *testing.T) {
	e := NewEncoder(Options{Kind: KindRaw, Stream: "received"}, testTables())
	if got := string(e.Append(nil, testView(t, nil), 77)); got != sampleRaw {
		t.Fatalf("got %q", got)
	}
}

func TestSyslog5424Golden(t *testing.T) {
	e := NewEncoder(Options{Kind: KindSyslog, Stream: "received", Facility: 16}, testTables())
	got := string(e.Append(nil, testView(t, nil), 77))
	// PRI = 16*8 + 3(High → Error) = 131. HOSTNAME은 PRINTUSASCII만 남긴다.
	want := `<131>1 2025-12-17T09:00:00.123456Z edgefw01 NGFW - - [fwd@0 off="77"] ` + sampleRaw
	if got != want {
		t.Fatalf("\ngot  %q\nwant %q", got, want)
	}
	// 이름이 없으면 출발지 IP, 장비를 모르면 NILVALUE.
	got = string(e.Append(nil, testView(t, func(r *jv1.JournalRecord) { r.DeviceId = 13; r.Fields = nil }), 1))
	if !strings.HasPrefix(got, `<134>1 2025-12-17T09:00:00.123456Z 192.0.2.11 NGFW - - [fwd@0 off="1"] `) {
		t.Fatalf("got %q", got)
	}
	got = string(e.Append(nil, testView(t, func(r *jv1.JournalRecord) { r.DeviceId = 0; r.DeviceType = 0; r.EventTimeUs = 0 }), 2))
	if !strings.HasPrefix(got, `<131>1 - - - - - [fwd@0 off="2"] `) {
		t.Fatalf("got %q", got)
	}
}

func TestSyslog3164Golden(t *testing.T) {
	e := NewEncoder(Options{Kind: KindSyslog, Stream: "received", Facility: 16, RFC3164: true}, testTables())
	got := string(e.Append(nil, testView(t, nil), 77))
	want := "<131>Dec 17 09:00:00 edgefw01 NGFW: " + sampleRaw
	if got != want {
		t.Fatalf("\ngot  %q\nwant %q", got, want)
	}
}

func TestJSONGolden(t *testing.T) {
	e := NewEncoder(Options{Kind: KindJSON, Stream: "received", IncludeRaw: true}, testTables())
	got := e.Append(nil, testView(t, nil), 77)
	want := `{"device":{"name":"edge fw\n01","type":"NGFW","type_id":1,"uid":12},` +
		`"dst_endpoint":{"port":443},` +
		`"metadata":{"event_code":1001,"processed_time":"2025-12-17T09:00:01.000000Z","tenant_uid":0,"uid":"received:77"},` +
		`"raw_data":"` + sampleRaw + `",` +
		`"severity_id":4,"site_uid":0,` +
		`"src_endpoint":{"ip":"10.1.2.3","port":51000},` +
		`"time":"2025-12-17T09:00:00.123456Z",` +
		`"unmapped":{"action":"deny","my":{"field":"q\"uote\u0001"}}}`
	if string(got) != want {
		t.Fatalf("\ngot  %s\nwant %s", got, want)
	}
	var anyv map[string]any
	if err := json.Unmarshal(got, &anyv); err != nil {
		t.Fatalf("올바른 JSON이 아니다: %v", err)
	}
}

func TestJSONParseFailedIsMinimal(t *testing.T) {
	e := NewEncoder(Options{Kind: KindJSON, Stream: "received"}, testTables())
	got := e.Append(nil, testView(t, func(r *jv1.JournalRecord) {
		r.Flags = record.FlagParseFailed
		r.Raw = []byte("bad \xff line\n")
	}), 5)
	var m map[string]any
	if err := json.Unmarshal(got, &m); err != nil {
		t.Fatalf("%s: %v", got, err)
	}
	if m["raw_data"] != "bad � line\n" || m["unmapped"] != nil || m["src_endpoint"] != nil {
		t.Fatalf("최소 JSON이 아니다: %s", got)
	}
	if md := m["metadata"].(map[string]any); md["flags"] != float64(record.FlagParseFailed) {
		t.Fatalf("flags가 없다: %s", got)
	}
}

func TestSkipExpanded(t *testing.T) {
	v := testView(t, func(r *jv1.JournalRecord) { r.ExpandIndex = 1; r.ExpandCount = 2 })
	if !NewEncoder(Options{Kind: KindRaw}, testTables()).Skip(v) || !NewEncoder(Options{Kind: KindSyslog}, testTables()).Skip(v) {
		t.Fatal("원본·syslog는 펼친 꼬리를 보내지 않는다")
	}
	if NewEncoder(Options{Kind: KindJSON}, testTables()).Skip(v) {
		t.Fatal("JSON은 펼친 행마다 보낸다")
	}
}

func TestFramer(t *testing.T) {
	lf := Framer{Framing: FramingLF, Max: 10}
	out, res := lf.Append(nil, []byte("a\nb\r\ncdefghijkl"))
	if string(out) != "a b  cdefg\n" || !res.Truncated || !res.Sanitized || res.Size != 10 {
		t.Fatalf("lf: %q %+v", out, res)
	}
	oc := Framer{Framing: FramingOctet, Max: 1000}
	out, res = oc.Append([]byte("x"), []byte("a\nb"))
	if string(out) != "x3 a\nb" || res.Truncated || res.Sanitized {
		t.Fatalf("octet: %q %+v", out, res)
	}
	dg := Framer{Framing: FramingDatagram, Max: 2}
	out, _ = dg.Append(nil, []byte("abc"))
	if string(out) != "ab" {
		t.Fatalf("datagram: %q", out)
	}
}

func TestEncodeDoesNotAllocate(t *testing.T) {
	v := testView(t, nil)
	buf := make([]byte, 0, 4096)
	for _, opt := range []Options{
		{Kind: KindRaw, Stream: "received"},
		{Kind: KindSyslog, Stream: "received", Facility: 16},
		{Kind: KindSyslog, Stream: "received", Facility: 16, RFC3164: true},
		{Kind: KindJSON, Stream: "received", IncludeRaw: true},
	} {
		e := NewEncoder(opt, testTables())
		fr := Framer{Framing: FramingLF, Max: 65536}
		frame := make([]byte, 0, 4096)
		_ = e.Append(buf[:0], v, 1)
		allocs := testing.AllocsPerRun(100, func() {
			msg := e.Append(buf[:0], v, 123456)
			frame, _ = fr.Append(frame[:0], msg)
		})
		if allocs != 0 {
			t.Errorf("%+v: 레코드마다 할당한다 %v", opt, allocs)
		}
	}
}

// syslog 심각도 대응표는 forwarding.md §4.7 FW-D14 그대로다: OCSF severity_id Low(2)→5, Medium(3)→4, High(4)→3, Critical(5)→2,
// Fatal(6)→1, 그 밖(0 Unknown·1 Informational·99 Other·음수·큰 값)·값 없음·정수가 아닌 값→6.
func TestSyslogSeverityTable(t *testing.T) {
	cases := []struct {
		severity *int64
		want     int
	}{
		{nil, 6}, {i64(0), 6}, {i64(1), 6}, {i64(2), 5}, {i64(3), 4}, {i64(4), 3}, {i64(5), 2}, {i64(6), 1},
		{i64(7), 6}, {i64(99), 6}, {i64(-1), 6},
	}
	for _, c := range cases {
		v := testView(t, func(r *jv1.JournalRecord) {
			fields := r.Fields[:0]
			for _, f := range r.Fields {
				if f.FieldId != 10 {
					fields = append(fields, f)
				}
			}
			if c.severity != nil {
				fields = append(fields, &jv1.Field{FieldId: 10, Value: &jv1.Field_I64{I64: *c.severity}})
			}
			r.Fields = fields
		})
		if got := syslogSeverity(v); got != c.want {
			t.Errorf("severity_id %v: got %d want %d", c.severity, got, c.want)
		}
	}
	// 정수가 아닌 값(생산자 버그)도 6이다.
	v := testView(t, func(r *jv1.JournalRecord) { r.Fields[1] = &jv1.Field{FieldId: 10, Value: &jv1.Field_Str{Str: "high"}} })
	if got := syslogSeverity(v); got != 6 {
		t.Errorf("문자열 severity: got %d want 6", got)
	}
}

func i64(x int64) *int64 { return &x }
