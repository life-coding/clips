package parse

// 형식 묶음(S16·D6, docs/spec/ingest-config.md §4.3.1): 장비의 로그 유형은 정의 하나(MDS는 mds-csv-v3)를 가리키고,
// 그 정의가 묶음에 들어 있으면 줄 머리로 묶음 안의 정의를 고른다. 고르기·파싱 모두 할당하지 않는다.

import (
	"strings"
	"testing"

	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
)

// mdsSource는 ATP 장비 하나가 등록된 맥락이다: 로그 유형은 CSV 정의(묶음 mds의 기본)를 가리킨다.
func mdsSource(t testing.TB, cat *catalog.Catalog) *Source {
	t.Helper()
	pd := cat.ParserByID("mds-csv-v3")
	if pd == nil || pd.Shape == nil {
		t.Fatal("mds-csv-v3가 없거나 형식 묶음에 들어 있지 않다")
	}
	return &Source{Selector: selectorOf(t, pd), RecvTimeUS: 1, DeviceType: pd.DeviceTypeCodes[0]}
}

func TestShapeSelectsParserPerLine(t *testing.T) {
	cat := testCatalog(t)
	src := mdsSource(t, cat)
	leef := goldenLine(t, "vmCallback")
	cases := []struct {
		name, module string
		line         []byte
	}{
		{"CSV 탐지 로그는 기본 정의", "1001", goldenLine(t, "1001")},
		{"LEEF 콜백 로그", "vmCallback", leef},
		// syslog 봉투가 붙어 와도 앞 512바이트 안의 'LEEF:'로 잡는다(봉투는 framing이 벗긴다).
		{"syslog 봉투 안의 LEEF", "vmCallback", append([]byte("<134>1 2026-12-10T01:02:03Z mds01 mds - - - "), leef...)},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			p := New(cat, 1<<20)
			_, out := p.AppendRecord(nil, tc.line, src)
			if out.Failed || out.Skipped {
				t.Fatalf("거절됨: %+v", out)
			}
			if out.Module.Key != tc.module {
				t.Fatalf("모듈 %s, 기대 %s", out.Module.Key, tc.module)
			}
		})
	}
}

func TestShapeSelectDoesNotAllocate(t *testing.T) {
	cat := testCatalog(t)
	src := mdsSource(t, cat)
	for _, key := range []string{"1001", "vmCallback"} {
		line := goldenLine(t, key)
		p := New(cat, 1<<20)
		dst, _ := p.AppendRecord(nil, line, src)
		if n := testing.AllocsPerRun(200, func() { dst, _ = p.AppendRecord(dst[:0], line, src) }); n != 0 {
			t.Errorf("%s: 이벤트당 할당 %.1f, 기대 0", key, n)
		}
	}
}

// shapeTables는 기본 정의 없는 묶음(CEF·LEEF 두 정의)이다 — 어느 조건에도 맞지 않는 줄은 shape_unmatched로 거절된다.
func shapeTables(mut func(ps []schemagen.Parser)) catalog.Tables {
	cef := testParser("cef", schemagen.BodyCEF, schemagen.FramingNone, schemagen.ModuleSourceHeader, "signature_id")
	cef.ShapeGroup, cef.ShapeOrder, cef.ShapeWhen = "g", 10, []schemagen.ShapeCheck{{Bytes: "CEF:"}}
	leef := testParser("leef", schemagen.BodyLEEF, schemagen.FramingNone, schemagen.ModuleSourceHeader, "eventid")
	leef.ShapeGroup, leef.ShapeOrder, leef.ShapeWhen = "g", 20, []schemagen.ShapeCheck{{Bytes: "LEEF:", Within: 64}}
	ps := []schemagen.Parser{cef, leef}
	if mut != nil {
		mut(ps)
	}
	t := catalog.Tables{SchemaVersion: 1, DeviceTypes: map[string]uint32{"NGFW": 1, "IPS": 2}, Parsers: ps,
		Columns: map[schemagen.ModuleID][]schemagen.Column{}, Mappings: map[schemagen.ModuleID][]schemagen.Mapping{}}
	for m, p := range ps {
		id := schemagen.ModuleID(testFieldBase + m)
		t.Modules = append(t.Modules, schemagen.Module{ID: id, Key: p.ID + "-mod", Category: "test", ParserID: p.ID,
			DeviceTypes: p.DeviceTypes, ColumnCount: 1, SourceLogID: "x"})
		fid := schemagen.FieldID(testFieldBase + m*1000)
		t.Columns[id] = []schemagen.Column{{Name: "a", FieldID: fid, RawFieldID: fid + 500, Type: schemagen.TypeString,
			QueryName: "a", Collation: "ci"}}
	}
	return t
}

func TestShapeUnmatchedWithoutDefault(t *testing.T) {
	cat, err := catalog.BuildFrom(shapeTables(nil))
	if err != nil {
		t.Fatalf("BuildFrom: %v", err)
	}
	pd := cat.ParserByID("cef")
	src := &Source{Selector: selectorOf(t, pd), RecvTimeUS: 1, DeviceType: 1}
	p := New(cat, 1<<20)
	for _, line := range []string{"plain text", "xCEF:0|a", "<134>" + string(make([]byte, 80)) + "LEEF:"} {
		_, out := p.AppendRecord(nil, []byte(line), src)
		if !out.Failed || out.Reason != schemagen.RejectShapeUnmatched {
			t.Errorf("%q: %+v, 기대 shape_unmatched", line, out)
		}
	}
	// 빈 줄은 묶음과 상관없이 empty_line이다.
	if _, out := p.AppendRecord(nil, nil, src); !out.Skipped || out.Reason != schemagen.RejectEmptyLine {
		t.Errorf("빈 줄: %+v", out)
	}
	// 조건에 맞는 줄은 그 정의로 간다(모듈 고르기 단계까지 간다 — 모듈 이름이 없어 거절 이유가 shape_unmatched가 아니다).
	_, out := p.AppendRecord(nil, []byte("..LEEF:2.0|v|p|1|x|"), src)
	if out.Reason == schemagen.RejectShapeUnmatched {
		t.Errorf("LEEF 줄이 묶음에서 골라지지 않았다: %+v", out)
	}
}

func TestBuildFromRejectsBadShapes(t *testing.T) {
	bad := map[string]func(ps []schemagen.Parser){
		"묶음에 하나뿐":     func(ps []schemagen.Parser) { ps[1].ShapeGroup = "h" },
		"order 겹침":    func(ps []schemagen.Parser) { ps[1].ShapeOrder = 10 },
		"기본이 둘":       func(ps []schemagen.Parser) { ps[0].ShapeWhen, ps[1].ShapeWhen = nil, nil },
		"장비 종류가 다르다":  func(ps []schemagen.Parser) { ps[1].DeviceTypes = []string{"IPS"} },
		"묶음 이름 꼴":     func(ps []schemagen.Parser) { ps[0].ShapeGroup, ps[1].ShapeGroup = "G!", "G!" },
		"비교 바이트 제어문자": func(ps []schemagen.Parser) { ps[0].ShapeWhen = []schemagen.ShapeCheck{{Bytes: "CEF\t"}} },
		"비교 바이트 33": func(ps []schemagen.Parser) {
			ps[0].ShapeWhen = []schemagen.ShapeCheck{{Bytes: strings.Repeat("A", 33)}}
		},
		"within 상한":    func(ps []schemagen.Parser) { ps[1].ShapeWhen[0].Within = 1025 },
		"within < 바이트": func(ps []schemagen.Parser) { ps[1].ShapeWhen[0].Within = 3 },
		"when 5개": func(ps []schemagen.Parser) {
			ps[0].ShapeWhen = []schemagen.ShapeCheck{{Bytes: "A"}, {Bytes: "A"}, {Bytes: "A"}, {Bytes: "A"}, {Bytes: "A"}}
		},
		"묶음 없이 order": func(ps []schemagen.Parser) { ps[0].ShapeGroup = "" },
	}
	for name, mut := range bad {
		t.Run(name, func(t *testing.T) {
			if _, err := catalog.BuildFrom(shapeTables(mut)); err == nil {
				t.Fatal("거절해야 한다")
			}
		})
	}
}
