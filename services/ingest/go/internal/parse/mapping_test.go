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
	if rec.GetEventTimeUs() != 0 {
		t.Errorf("없는 날짜(2월 30일)는 event_time을 채우지 않는다: %d", rec.GetEventTimeUs())
	}
}

func TestSumOverflowKeepsRaw(t *testing.T) {
	cat, err := catalog.Build()
	if err != nil {
		t.Fatal(err)
	}
	mod := moduleByKey(t, cat, "tgFirewallAllow")
	sent, _ := mod.ColumnIndex("sent_data")
	rcvd, _ := mod.ColumnIndex("rcvd_data")
	line := goldenLine(t, "tgFirewallAllow")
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
