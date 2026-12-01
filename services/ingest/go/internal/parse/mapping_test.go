// 정규화 규칙(catalog.Rule) 실행 테스트.
//
// A4 전에는 생성물에 매핑 표가 없어 골든 테스트가 공통·카테고리 필드를 대조하지 못한다.
// 그 사이 변환 다섯 가지(copy, const, dict, time, sum)와 실패 시 raw 보존을 여기서 지킨다.
// 규칙은 schema/model/mappings의 해당 줄을 Go 값으로 옮긴 것이고(일부), 기대값은 골든
// expected.json에서 같은 field_id를 꺼내 쓴다.
//
// TODO(A4): 매핑 표가 생성물에 들어오면 TestGolden이 전부 대조하므로 이 파일의 규칙 사본은
// 지우고 실패 경로 테스트만 남긴다.
package parse

import (
	"bytes"
	"encoding/json"
	"os"
	"path/filepath"
	"testing"

	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
)

func mappingContent() *catalog.Content {
	c := testContent()
	c.Mappings["tgFirewallAllow"] = catalog.Mapping{
		Category: "traffic",
		Common: []catalog.MappingRule{
			{Target: "event_time", Transform: "time", From: []string{"date", "time"}, Format: "yyyymmdd_hhmmss"},
			{Target: "action", Transform: "const", Value: "allow"},
			{Target: "src_ip", Transform: "copy", From: []string{"sip"}},
			{Target: "src_port", Transform: "copy", From: []string{"sport"}},
			{Target: "src_country", Transform: "copy", From: []string{"sip_cc"}},
			{Target: "bytes", Transform: "sum", From: []string{"sent_data", "rcvd_data"}},
			{Target: "pkts", Transform: "sum", From: []string{"sent_pk", "rcvd_pkt"}},
		},
		CategoryFields: []catalog.MappingRule{
			{Target: "src_zone", Transform: "copy", From: []string{"in_zone"}},
		},
	}
	c.Mappings["Aips_Event"] = catalog.Mapping{
		Category: "threat",
		Common: []catalog.MappingRule{
			{Target: "event_time", Transform: "time", From: []string{"stime"}, Format: "basic_iso_ms", Timezone: "UTC"},
			{Target: "severity", Transform: "dict", From: []string{"priority"}, Table: "aips_priority", OnUnknown: "keep_raw"},
			{Target: "proto", Transform: "dict", From: []string{"proto"}, Table: "proto_labels", OnUnknown: "keep_raw"},
			{Target: "action", Transform: "dict", From: []string{"block"}, Table: "aips_block", OnUnknown: "keep_raw"},
		},
	}
	return c
}

func expectedByID(t *testing.T, module string) (map[uint32]goldenField, int64) {
	t.Helper()
	raw, err := os.ReadFile(filepath.Join(repoRoot(t), "schema", "golden", module, "expected.json"))
	if err != nil {
		t.Fatal(err)
	}
	var want goldenExpected
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.UseNumber()
	if err := dec.Decode(&want); err != nil {
		t.Fatal(err)
	}
	out := map[uint32]goldenField{}
	for _, f := range want.Fields {
		out[f.FieldID] = f
	}
	et, _ := want.JournalHeader.EventTimeUS.Int64()
	return out, et
}

func TestMappingRulesAgainstGolden(t *testing.T) {
	cat, err := catalog.Build(mappingContent())
	if err != nil {
		t.Fatal(err)
	}
	for _, module := range []string{"tgFirewallAllow", "Aips_Event"} {
		t.Run(module, func(t *testing.T) {
			mod := moduleByKey(t, cat, module)
			want, wantET := expectedByID(t, module)
			buf, out := New(cat, 1<<20).AppendRecord(nil, goldenLine(t, module), sourceFor(t, cat, mod))
			rec := decode(t, buf)
			if out.Flags&FlagParsePartial != 0 {
				t.Errorf("골든 줄에 PARTIAL이 섰다")
			}
			if rec.GetEventTimeUs() != wantET {
				t.Errorf("event_time_us=%d, 기대 %d", rec.GetEventTimeUs(), wantET)
			}
			if fieldByID(rec, uint32(schemagen.FieldEventTime)) != nil {
				t.Error("event_time은 헤더 칸이라 Field로 담지 않는다")
			}
			for _, r := range mod.Rules {
				if r.EventTime {
					continue
				}
				w, ok := want[uint32(r.Target)]
				g := fieldByID(rec, uint32(r.Target))
				if !ok {
					if g != nil {
						t.Errorf("골든에 없는 field_id %d를 담았다", r.Target)
					}
					continue // 원천 칸이 비어 값이 없다
				}
				if g == nil {
					t.Errorf("%s 없음", w.Name)
					continue
				}
				if gv, wv := fieldText(g), expectText(t, w); gv != wv {
					t.Errorf("%s = %s, 기대 %s", w.Name, gv, wv)
				}
			}
		})
	}
}

func TestMappingFailureKeepsRaw(t *testing.T) {
	cat, err := catalog.Build(mappingContent())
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
	cat, err := catalog.Build(mappingContent())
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
