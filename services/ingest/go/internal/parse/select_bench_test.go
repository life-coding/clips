package parse

import (
	"strings"
	"testing"

	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
)

// 줄 고르기 벤치(D9 완료 기준, ingest-config.md §4.13): 형식 칸 1개(기본 제공 정의 하나 — 대부분의 장비), 2개(ATP mds 묶음),
// 3·8개(최악 — 앞 칸들의 조건이 모두 실패하고 마지막 조건 없는 칸으로 간다). 같은 PC에서 D9 전 코드(Source.Parser + 형식 묶음)와
// 견준 값은 docs/plan/tasks/D9.md 결과 절에 있다.

// worstTables는 형식 칸 n개의 최악 표다: 조건 있는 n-1개는 4조건(앞 셋은 맞고 넷째가 줄 앞 1024바이트 전체를 훑고 실패)이고,
// 마지막 하나가 조건 없는 칸(KV)이다. 예전 형식 묶음 최악(D6)과 같은 모양이라 전후 비교가 된다.
func worstTables(n int) catalog.Tables {
	var ps []schemagen.Parser
	for i := 0; i < n; i++ {
		p := testParser("w"+string(rune('a'+i)), schemagen.BodyKV, schemagen.FramingNone, schemagen.ModuleSourceConst, "x")
		p.FormatVersion = "1"
		p.ShapeGroup, p.ShapeOrder = "g", i
		if i < n-1 {
			p.ShapeWhen = []schemagen.ShapeCheck{{Bytes: "k0=", Within: 1024}, {Bytes: "k1=", Within: 1024}, {Bytes: "k2=", Within: 1024},
				{Bytes: "ZQ" + string(rune('a'+i)), Within: 1024}}
		}
		ps = append(ps, p)
	}
	t := catalog.Tables{SchemaVersion: 1, DeviceTypes: map[string]uint32{"NGFW": 1}, Parsers: ps,
		Columns: map[schemagen.ModuleID][]schemagen.Column{}, Mappings: map[schemagen.ModuleID][]schemagen.Mapping{}}
	for m, p := range ps {
		id := schemagen.ModuleID(testFieldBase + m)
		t.Modules = append(t.Modules, schemagen.Module{ID: id, Key: p.ID + "-mod", Category: "test", ParserID: p.ID,
			DeviceTypes: p.DeviceTypes, ColumnCount: 1, SourceLogID: "x"})
		fid := schemagen.FieldID(testFieldBase + m*1000)
		t.Columns[id] = []schemagen.Column{{Name: "k0", FieldID: fid, RawFieldID: fid + 500, Type: schemagen.TypeString,
			QueryName: "k0", Collation: "ci"}}
	}
	return t
}

func worstLine() []byte {
	var b strings.Builder
	for i := 0; b.Len() < 1200; i++ {
		b.WriteString("k")
		b.WriteString(string(rune('0' + i%10)))
		b.WriteString("=value ")
	}
	return []byte(b.String())
}

// BenchmarkSelect는 형식 칸 수별 줄당 시간이다(할당 0).
func BenchmarkSelect(b *testing.B) {
	cat := testCatalog(b)
	run := func(b *testing.B, c *catalog.Catalog, line []byte, src *Source) {
		p := New(c, 1<<20)
		dst := make([]byte, 0, 64<<10)
		b.SetBytes(int64(len(line)))
		b.ReportAllocs()
		b.ResetTimer()
		for b.Loop() {
			dst, _ = p.AppendRecord(dst[:0], line, src)
		}
	}
	for _, module := range []string{"traffic_allow", "dpxIps", "Aips_Event"} {
		b.Run("one/"+module, func(b *testing.B) {
			mod := moduleByKey(b, cat, module)
			run(b, cat, goldenLine(b, module), sourceFor(b, cat, mod))
		})
	}
	for _, key := range []string{"1001", "vmCallback"} {
		b.Run("two/"+key, func(b *testing.B) { run(b, cat, goldenLine(b, key), mdsSource(b, cat)) })
	}
	for _, n := range []int{3, 8} {
		b.Run("worst/"+string(rune('0'+n)), func(b *testing.B) {
			c, err := catalog.BuildFrom(worstTables(n))
			if err != nil {
				b.Fatal(err)
			}
			src := &Source{Selector: selectorOf(b, c.ParserByID("wa")), RecvTimeUS: 1, DeviceType: 1}
			run(b, c, worstLine(), src)
		})
	}
}
