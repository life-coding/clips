package parse

import (
	"strings"
	"testing"

	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
)

// worstTables: n개 형식(조건 있는 n-1개는 4조건·within 1024, 맞지 않음) + 조건 없는 기본 1개(KV).
func worstTables(n int) catalog.Tables {
	var ps []schemagen.Parser
	for i := 0; i < n; i++ {
		p := testParser("w"+string(rune('a'+i)), schemagen.BodyKV, schemagen.FramingNone, schemagen.ModuleSourceConst, "x")
		p.FormatVersion = "1"
		p.ShapeGroup, p.ShapeOrder = "g", i
		if i < n-1 {
			p.ShapeWhen = []schemagen.ShapeCheck{{Bytes: "ZQ1", Within: 1024}, {Bytes: "ZQ2", Within: 1024}, {Bytes: "ZQ3", Within: 1024}, {Bytes: "ZQ" + string(rune('a'+i)), Within: 1024}}
			// 첫 조건만 맞게 해 4조건 모두 비교하지는 않지만 최악에 가깝게: 첫 조건은 맞고 둘째가 틀린다
			p.ShapeWhen[0] = schemagen.ShapeCheck{Bytes: "k0=", Within: 1024}
			p.ShapeWhen[1] = schemagen.ShapeCheck{Bytes: "k1=", Within: 1024}
			p.ShapeWhen[2] = schemagen.ShapeCheck{Bytes: "k2=", Within: 1024}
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

func BenchmarkD9Before(b *testing.B) {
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
		b.Run("mds2/"+key, func(b *testing.B) { run(b, cat, goldenLine(b, key), mdsSource(b, cat)) })
	}
	for _, n := range []int{3, 8} {
		b.Run("worst"+string(rune('0'+n)), func(b *testing.B) {
			c, err := catalog.BuildFrom(worstTables(n))
			if err != nil {
				b.Fatal(err)
			}
			src := &Source{Selector: selectorOf(b, c.ParserByID("wa")), RecvTimeUS: 1, DeviceType: 1}
			run(b, c, worstLine(), src)
		})
	}
}
