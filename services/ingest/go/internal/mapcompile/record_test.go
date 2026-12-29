package mapcompile

import (
	"bytes"
	"encoding/json"
	"os"
	"path/filepath"
	"testing"

	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
	"github.com/life-coding/clips/services/ingest/go/internal/parse"
)

// contentCatalog은 실행 중 컴파일러로 콘텐츠 팩을 컴파일한 표다. 생성 코드 표(catalog.Build)와 같은 결과를 내야 한다.
func contentCatalog(t testing.TB) *catalog.Catalog {
	t.Helper()
	ref := testRef(t)
	c, err := ref.CompileContent()
	if err != nil {
		t.Fatalf("CompileContent: %v", err)
	}
	cat, err := catalog.BuildFrom(catalog.Tables{SchemaVersion: ref.SchemaVersion, DeviceTypes: ref.deviceTypes,
		Parsers: c.Parsers, Modules: c.Modules, Columns: c.Columns, Mappings: c.Mappings,
		IntDicts: c.IntDicts, StringDicts: c.StringDicts, Expands: c.Expands})
	if err != nil {
		t.Fatalf("BuildFrom: %v", err)
	}
	return cat
}

func generatedCatalog(t testing.TB) *catalog.Catalog {
	t.Helper()
	cat, err := catalog.Build()
	if err != nil {
		t.Fatal(err)
	}
	return cat
}

// goldenLines는 schema/golden/<모듈>/의 입력 줄과 모듈 키다(형식 골든 formats/는 모듈 골든이 아니다).
func goldenLines(t testing.TB) map[string][]byte {
	t.Helper()
	dir := filepath.Join(repoRoot(t), "schema", "golden")
	entries, err := os.ReadDir(dir)
	if err != nil {
		t.Fatal(err)
	}
	out := map[string][]byte{}
	for _, e := range entries {
		if !e.IsDir() || e.Name() == "formats" {
			continue
		}
		input, err := os.ReadFile(filepath.Join(dir, e.Name(), "input.txt"))
		if err != nil {
			t.Fatal(err)
		}
		var want struct {
			Module string `json:"module"`
		}
		// 펼치기 모듈의 기대값은 expanded.json뿐이다(D5). 둘 다 최상위에 module이 있다.
		raw, err := os.ReadFile(filepath.Join(dir, e.Name(), "expected.json"))
		if os.IsNotExist(err) {
			raw, err = os.ReadFile(filepath.Join(dir, e.Name(), "expanded.json"))
		}
		if err != nil {
			t.Fatal(err)
		}
		if err := json.Unmarshal(raw, &want); err != nil {
			t.Fatal(err)
		}
		out[want.Module] = bytes.TrimRight(input, "\r\n")
	}
	return out
}

func moduleIn(t testing.TB, cat *catalog.Catalog, key string) *catalog.Module {
	t.Helper()
	for _, m := range cat.Modules {
		if m.Key == key {
			return m
		}
	}
	t.Fatalf("모듈 %s가 표에 없다", key)
	return nil
}

// TestCompiledReproducesGolden은 실행 중 컴파일한 표로 골든 모듈 전부를 처리해 생성 코드 경로와 **바이트 단위로 같은
// 레코드**가 나오는지 본다(D3 완료 기준). 생성 코드 경로는 parse.TestGolden이 expected.json과 대조하므로 이 테스트가
// 통과하면 컴파일한 표도 골든을 재현한다.
//
// 골든 줄 하나만 보면 성공 경로만 덮는다. 그래서 줄을 모든 위치에서 자르고, 여러 위치의 바이트를 바꾼 변형도 함께
// 비교한다 — 실패·부분 매핑(raw.<칸>, FLAG_PARSE_PARTIAL) 경로까지 두 표가 같아야 한다.
func TestCompiledReproducesGolden(t *testing.T) {
	gen, comp := generatedCatalog(t), contentCatalog(t)
	lines := goldenLines(t)
	if len(lines) != len(gen.Modules) {
		t.Fatalf("골든 모듈 %d개, 표 모듈 %d개 — 모두 덮어야 한다", len(lines), len(gen.Modules))
	}
	pg, pc := parse.New(gen, 1<<20), parse.New(comp, 1<<20)
	var bufG, bufC []byte
	compared := 0
	for key, line := range lines {
		srcG := &parse.Source{Selector: selectorOf(t, moduleIn(t, gen, key).Parser), RecvTimeUS: 1, DeviceType: moduleIn(t, gen, key).Parser.DeviceTypeCodes[0]}
		srcC := &parse.Source{Selector: selectorOf(t, moduleIn(t, comp, key).Parser), RecvTimeUS: 1, DeviceType: moduleIn(t, comp, key).Parser.DeviceTypeCodes[0]}
		for _, v := range variants(line) {
			var og, oc parse.Outcome
			bufG, og = pg.AppendRecord(bufG[:0], v, srcG)
			bufC, oc = pc.AppendRecord(bufC[:0], v, srcC)
			if !bytes.Equal(bufG, bufC) || og.Failed != oc.Failed || og.Skipped != oc.Skipped || og.Reason != oc.Reason ||
				og.Flags != oc.Flags || og.EventTimeUS != oc.EventTimeUS || moduleID(og) != moduleID(oc) {
				t.Fatalf("%s: 변형 %q에서 두 표의 결과가 다르다\n생성 %+v\n컴파일 %+v", key, v, og, oc)
			}
			compared++
		}
		// 원래 줄은 성공해야 한다(변형만 같고 원래 줄이 거절되는 일을 막는다).
		_, oc := pc.AppendRecord(nil, line, srcC)
		if oc.Failed || oc.Module == nil || oc.Module.Key != key {
			t.Fatalf("%s: 컴파일한 표로 골든 줄이 처리되지 않았다: %+v", key, oc)
		}
	}
	t.Logf("변형 %d줄 비교", compared)
}

func moduleID(o parse.Outcome) uint32 {
	if o.Module == nil {
		return 0
	}
	return o.Module.ID
}

// variants는 줄과 그 변형(모든 위치에서 자른 앞부분, 여러 위치의 바이트 바꾸기)이다.
func variants(line []byte) [][]byte {
	out := [][]byte{line}
	for i := 0; i < len(line); i++ {
		out = append(out, line[:i])
	}
	for i := 0; i < len(line); i += 3 {
		for _, b := range []byte{'`', '\t', '=', '|', 'x', '9', 0x01} {
			v := append([]byte{}, line...)
			v[i] = b
			out = append(out, v)
		}
	}
	return out
}

// TestCompiledParseDoesNotAllocate는 컴파일한 표로 처리할 때도 이벤트당 할당이 0임을 본다(D3 완료 기준: 이벤트 처리
// 경로 AllocsPerRun = 0). 이벤트 처리 코드는 생성 코드 경로와 같은 parse.Parser다.
func TestCompiledParseDoesNotAllocate(t *testing.T) {
	comp := contentCatalog(t)
	for key, line := range goldenLines(t) {
		mod := moduleIn(t, comp, key)
		src := &parse.Source{Selector: selectorOf(t, mod.Parser), RecvTimeUS: 1, DeviceType: mod.Parser.DeviceTypeCodes[0]}
		p := parse.New(comp, 1<<20)
		dst, _ := p.AppendRecord(nil, line, src)
		allocs := testing.AllocsPerRun(200, func() {
			dst, _ = p.AppendRecord(dst[:0], line, src)
		})
		if allocs != 0 {
			t.Errorf("%s: 이벤트당 할당 %.1f, 기대 0", key, allocs)
		}
	}
}

// BenchmarkGeneratedVsCompiled는 같은 줄을 생성 코드 표와 실행 중 컴파일한 표로 처리하는 비용을 나란히 잰다
// (D3: 이벤트 처리 비용이 생성 코드와 같아야 한다). go test -bench GeneratedVsCompiled -benchmem -count 5.
func BenchmarkGeneratedVsCompiled(b *testing.B) {
	gen, comp := generatedCatalog(b), contentCatalog(b)
	lines := goldenLines(b)
	for _, key := range []string{"traffic_allow", "dpxIps", "Aips_Event"} {
		for _, side := range []struct {
			name string
			cat  *catalog.Catalog
		}{{"generated", gen}, {"compiled", comp}} {
			b.Run(key+"/"+side.name, func(b *testing.B) {
				mod := moduleIn(b, side.cat, key)
				src := &parse.Source{Selector: selectorOf(b, mod.Parser), RecvTimeUS: 1, DeviceType: mod.Parser.DeviceTypeCodes[0]}
				p := parse.New(side.cat, 1<<20)
				dst := make([]byte, 0, 64<<10)
				line := lines[key]
				b.SetBytes(int64(len(line)))
				b.ReportAllocs()
				for b.Loop() {
					dst, _ = p.AppendRecord(dst[:0], line, src)
				}
			})
		}
	}
}
