// 정규화 실패 경로 테스트. 성공 경로(10개 모듈의 공통·카테고리·장비 고유 필드 전부)는
// TestGolden이 골든 기대값으로 대조한다. 여기서는 schema/README.md §11의 보존 규칙(keep_raw)을 본다:
// 실패한 자리의 원래 문자열을 RawFieldIDs로 담고 FLAG_PARSE_PARTIAL을 세운다.
package parse

import (
	"bytes"
	"testing"

	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
)

func TestMappingFailureKeepsRaw(t *testing.T) {
	cat, err := catalog.Build()
	if err != nil {
		t.Fatal(err)
	}
	mod := moduleByKey(t, cat, "Aips_Event")
	line := goldenLine(t, "Aips_Event")
	line = bytes.Replace(line, []byte("priority=Very_HIGH"), []byte("priority=EXTREME"), 1)
	line = bytes.Replace(line, []byte("stime=20190528T111400.671"), []byte("stime=20190230T111400.671"), 1)
	buf, out := New(cat, 1<<20).AppendRecord(nil, line, sourceFor(t, cat, mod))
	rec := decode(t, buf)
	if out.Flags&FlagParsePartial == 0 {
		t.Fatal("변환 실패는 FLAG_PARSE_PARTIAL을 세운다")
	}
	if fieldByID(rec, uint32(schemagen.FieldSeverity)) != nil {
		t.Error("사전에 없는 코드는 대상 필드를 비운다")
	}
	for name, want := range map[string]string{"priority": "EXTREME", "stime": "20190230T111400.671"} {
		col, _ := mod.ColumnIndex(name)
		if g := fieldByID(rec, uint32(mod.Columns[col].RawFieldID)); g.GetStr() != want {
			t.Errorf("raw.%s=%q, 기대 %q", name, g.GetStr(), want)
		}
	}
	// 시각 변환에 실패하면 event_time은 수신 시각이다(lead 결정 2026-12-02, S3). 구분은 PARTIAL + raw.stime.
	if rec.GetEventTimeUs() != rec.GetRecvTimeUs() {
		t.Errorf("없는 날짜(2월 30일)면 event_time = recv_time: %d, %d", rec.GetEventTimeUs(), rec.GetRecvTimeUs())
	}
}

func TestSumOverflowKeepsRaw(t *testing.T) {
	cat, err := catalog.Build()
	if err != nil {
		t.Fatal(err)
	}
	// sum 변환을 쓰던 PoC 모듈(TG tgFirewallAllow)이 A8에서 빠졌다. 변환은 엔진 기능으로 남으므로
	// 이 테스트의 catalog에서만 traffic_allow의 bytes 규칙을 tx_bytes + rx_bytes 합계로 바꿔 경로를 지킨다.
	// catalog.Build()가 테스트마다 새 표를 만들므로 다른 테스트에 번지지 않는다.
	mod := moduleByKey(t, cat, "traffic_allow")
	sent, _ := mod.ColumnIndex("tx_bytes")
	rcvd, _ := mod.ColumnIndex("rx_bytes")
	rules := append([]catalog.Rule(nil), mod.Rules...)
	replaced := false
	for i := range rules {
		if rules[i].Target == schemagen.FieldBytes {
			rules[i].Transform = schemagen.TransformSum
			rules[i].From = []int{sent, rcvd}
			rules[i].RawFieldIDs = []schemagen.FieldID{mod.Columns[sent].RawFieldID, mod.Columns[rcvd].RawFieldID}
			replaced = true
		}
	}
	if !replaced {
		t.Fatal("traffic_allow에 bytes 규칙이 없다")
	}
	mod.Rules = rules
	line := goldenLine(t, "traffic_allow")
	cols := bytes.Split(line, []byte("`"))
	cols[sent] = []byte("9223372036854775807")
	cols[rcvd] = []byte("1")
	buf, out := New(cat, 1<<20).AppendRecord(nil, bytes.Join(cols, []byte("`")), sourceFor(t, cat, mod))
	rec := decode(t, buf)
	if out.Flags&FlagParsePartial == 0 || fieldByID(rec, uint32(schemagen.FieldBytes)) != nil {
		t.Fatal("넘친 합계는 필드를 비우고 PARTIAL")
	}
	if g := fieldByID(rec, uint32(mod.Columns[rcvd].RawFieldID)); g.GetStr() != "1" {
		t.Errorf("넘치게 만든 칸의 원값을 raw로 남긴다: %v", g)
	}
}

func TestOutOfRangeDateKeepsRaw(t *testing.T) {
	cat, err := catalog.Build()
	if err != nil {
		t.Fatal(err)
	}
	mod := moduleByKey(t, cat, "dpxIps")
	date, _ := mod.ColumnIndex("date")
	cols := bytes.Split(goldenLine(t, "dpxIps"), []byte("`"))
	cols[date] = []byte("20249907") // 월 99: 예외가 아니라 변환 실패다(A4가 기준 구현에서 고친 버그)
	buf, out := New(cat, 1<<20).AppendRecord(nil, bytes.Join(cols, []byte("`")), sourceFor(t, cat, mod))
	rec := decode(t, buf)
	if out.Failed || out.Flags&FlagParsePartial == 0 {
		t.Fatalf("PARTIAL이어야 한다: %+v", out)
	}
	if g := fieldByID(rec, uint32(mod.Columns[date].RawFieldID)); g.GetStr() != "20249907" {
		t.Errorf("raw.date = %v", g)
	}
	if rec.GetEventTimeUs() != rec.GetRecvTimeUs() {
		t.Error("event_time = recv_time이어야 한다")
	}
}

func TestParseFailedUsesRecvTime(t *testing.T) {
	cat, err := catalog.Build()
	if err != nil {
		t.Fatal(err)
	}
	mod := moduleByKey(t, cat, "dpxIps")
	src := &Source{Selector: selectorOf(t, mod.Parser), RecvTimeUS: 1_800_000_000_000_000, DeviceType: 4}
	buf, out := New(cat, 1<<20).AppendRecord(nil, []byte("not a dpx line"), src)
	rec := decode(t, buf)
	if !out.Failed || rec.GetEventTimeUs() != src.RecvTimeUS || out.EventTimeUS != src.RecvTimeUS {
		t.Fatalf("파싱 실패 레코드의 event_time = recv_time: %d", rec.GetEventTimeUs())
	}
}
