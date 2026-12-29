// 골든 테스트: schema/golden/<모듈>/input.txt → 기대 Journal 레코드(expected.json, 펼치기 모듈은 레코드 N개의
// expanded.json — spec/journal/expand.md §3, 작업 D5).
//
// 레코드는 직접 쓴 protobuf 바이트를 생성 코드(proto.Unmarshal)로 다시 읽어 대조한다.
// 그래서 이 테스트가 "바이트가 record.proto와 같은 모양인가"도 함께 지킨다.
package parse

import (
	"bytes"
	"encoding/json"
	"fmt"
	"net"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"testing"

	journalv1alpha1 "github.com/life-coding/clips/journal/go/gen/journalv1alpha1"
	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
	"google.golang.org/protobuf/proto"
)

type goldenExpected struct {
	Module        string `json:"module"`
	JournalHeader struct {
		EventTimeUS   json.Number `json:"event_time_us"`
		DeviceType    uint32      `json:"device_type"`
		ModuleID      uint32      `json:"module_id"`
		SchemaVersion uint32      `json:"schema_version"`
		Flags         []string    `json:"flags"`
		ExpandIndex   uint32      `json:"expand_index"`
		ExpandCount   uint32      `json:"expand_count"`
	} `json:"journal_header"`
	ParsedColumns map[string]any `json:"parsed_columns"`
	Fields        []goldenField  `json:"fields"`
	// HasRaw는 expanded.json 레코드에만 있다(머리만 true).
	HasRaw bool `json:"has_raw"`
}

// goldenExpanded는 expanded.json 모양이다: 줄 하나를 펼친 레코드 N개.
type goldenExpanded struct {
	Module      string           `json:"module"`
	ExpandCount int              `json:"expand_count"`
	Records     []goldenExpected `json:"records"`
}

type goldenField struct {
	FieldID uint32          `json:"field_id"`
	Name    string          `json:"name"`
	Layer   string          `json:"layer"`
	Type    string          `json:"type"`
	Value   json.RawMessage `json:"value"`
	ValueUS json.Number     `json:"value_us"`
}

func repoRoot(t testing.TB) string {
	t.Helper()
	dir, err := os.Getwd()
	if err != nil {
		t.Fatal(err)
	}
	for {
		if _, err := os.Stat(filepath.Join(dir, "go.work")); err == nil {
			return dir
		}
		parent := filepath.Dir(dir)
		if parent == dir {
			t.Fatal("go.work가 있는 저장소 루트를 찾지 못했다")
		}
		dir = parent
	}
}

func testCatalog(t testing.TB) *catalog.Catalog {
	t.Helper()
	cat, err := catalog.Build()
	if err != nil {
		t.Fatalf("catalog.Build: %v", err)
	}
	return cat
}

// sourceFor는 골든과 같은 맥락이다: 파서 정의의 첫 장비 종류, 테넌트·사이트·장비 0.
func sourceFor(t testing.TB, cat *catalog.Catalog, mod *catalog.Module) *Source {
	t.Helper()
	return &Source{Selector: selectorOf(t, mod.Parser), RecvTimeUS: 1, DeviceType: mod.Parser.DeviceTypeCodes[0]}
}

func moduleByKey(t testing.TB, cat *catalog.Catalog, key string) *catalog.Module {
	t.Helper()
	for _, m := range cat.Modules {
		if m.Key == key {
			return m
		}
	}
	t.Fatalf("모듈 %s가 catalog에 없다", key)
	return nil
}

func TestGolden(t *testing.T) {
	root := repoRoot(t)
	cat := testCatalog(t)
	all, err := os.ReadDir(filepath.Join(root, "schema", "golden"))
	if err != nil {
		t.Fatal(err)
	}
	// formats/는 모듈 골든이 아니라 형식 골든이다(작업 A10, scan 패키지가 읽는다).
	var dirs []os.DirEntry
	for _, d := range all {
		if d.IsDir() && d.Name() != "formats" {
			dirs = append(dirs, d)
		}
	}
	if len(dirs) != len(schemagen.Modules) {
		t.Fatalf("골든 모듈 %d개, 생성물 모듈 %d개 — 모두 덮어야 한다", len(dirs), len(schemagen.Modules))
	}
	for _, d := range dirs {
		t.Run(d.Name(), func(t *testing.T) {
			dir := filepath.Join(root, "schema", "golden", d.Name())
			input, err := os.ReadFile(filepath.Join(dir, "input.txt"))
			if err != nil {
				t.Fatal(err)
			}
			if _, serr := os.Stat(filepath.Join(dir, "expanded.json")); serr == nil {
				checkExpandedGolden(t, cat, dir, bytes.TrimRight(input, "\r\n"))
				return
			}
			raw, err := os.ReadFile(filepath.Join(dir, "expected.json"))
			if err != nil {
				t.Fatal(err)
			}
			var want goldenExpected
			dec := json.NewDecoder(bytes.NewReader(raw))
			dec.UseNumber()
			if err := dec.Decode(&want); err != nil {
				t.Fatal(err)
			}
			line := bytes.TrimRight(input, "\r\n")
			mod := moduleByKey(t, cat, want.Module)

			p := New(cat, 1<<20)
			buf, out := p.AppendRecord(nil, line, sourceFor(t, cat, mod))
			if out.Failed || out.Skipped {
				t.Fatalf("거절됨: %+v", out)
			}
			checkParsedColumns(t, p, mod, want.ParsedColumns)

			var rec journalv1alpha1.JournalRecord
			if err := proto.Unmarshal(buf, &rec); err != nil {
				t.Fatalf("생성 코드가 레코드를 읽지 못한다: %v", err)
			}
			checkHeader(t, &rec, &want)
			checkFields(t, &rec, want.Fields)
			if !bytes.Equal(rec.GetRaw(), line) {
				t.Error("raw가 원문과 다르다")
			}
		})
	}
}

// checkExpandedGolden은 펼치기 모듈의 줄 하나가 expanded.json의 레코드 N개와 같은지 본다: 순서, 헤더(expand_index·
// expand_count 포함), 원문은 머리만, 필드 값·순서. 레코드는 dst에 이어 붙고 RecordEnds가 경계를 준다.
func checkExpandedGolden(t *testing.T, cat *catalog.Catalog, dir string, line []byte) {
	t.Helper()
	raw, err := os.ReadFile(filepath.Join(dir, "expanded.json"))
	if err != nil {
		t.Fatal(err)
	}
	var want goldenExpanded
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.UseNumber()
	if err := dec.Decode(&want); err != nil {
		t.Fatal(err)
	}
	mod := moduleByKey(t, cat, want.Module)
	if mod.Expand == nil {
		t.Fatalf("%s: expanded.json이 있는데 catalog 모듈에 펼치기 표가 없다", want.Module)
	}
	p := New(cat, 1<<20)
	buf, out := p.AppendRecord(nil, line, sourceFor(t, cat, mod))
	if out.Failed || out.Skipped {
		t.Fatalf("거절됨: %+v", out)
	}
	if out.Records != len(want.Records) || len(p.RecordEnds()) != len(want.Records) {
		t.Fatalf("레코드 %d개(경계 %d개), 기대 %d개", out.Records, len(p.RecordEnds()), len(want.Records))
	}
	from := 0
	for k, end := range p.RecordEnds() {
		var rec journalv1alpha1.JournalRecord
		if err := proto.Unmarshal(buf[from:end], &rec); err != nil {
			t.Fatalf("[%d] 생성 코드가 레코드를 읽지 못한다: %v", k, err)
		}
		from = end
		w := &want.Records[k]
		checkHeader(t, &rec, w)
		if rec.GetExpandIndex() != w.JournalHeader.ExpandIndex || rec.GetExpandCount() != w.JournalHeader.ExpandCount {
			t.Errorf("[%d] expand %d/%d, 기대 %d/%d", k, rec.GetExpandIndex(), rec.GetExpandCount(),
				w.JournalHeader.ExpandIndex, w.JournalHeader.ExpandCount)
		}
		if hasRaw := len(rec.GetRaw()) > 0; hasRaw != w.HasRaw || (hasRaw && !bytes.Equal(rec.GetRaw(), line)) {
			t.Errorf("[%d] 원문 있음 %v, 기대 %v (원문은 머리에만, 원문 그대로)", k, hasRaw, w.HasRaw)
		}
		checkFields(t, &rec, w.Fields)
	}
	if from != len(buf) {
		t.Errorf("레코드 경계 끝 %d, 버퍼 %d", from, len(buf))
	}
}

func checkParsedColumns(t *testing.T, p *Parser, mod *catalog.Module, want map[string]any) {
	t.Helper()
	got := map[string]string{}
	for i, c := range mod.Columns {
		if v := p.vals[i]; v.Start >= 0 {
			got[c.Name] = string(p.at(v))
		}
	}
	delete(want, "$comment")
	if len(got) != len(want) {
		t.Errorf("가른 칸 %d개, 기대 %d개", len(got), len(want))
	}
	for k, w := range want {
		if got[k] != w {
			t.Errorf("칸 %s = %q, 기대 %q", k, got[k], w)
		}
	}
}

// noTimeColumn은 원천 log-schema.json에 시각 칸이 없는 모듈이다(생성기 GoldenTest.NO_TIME_COLUMN과 같다, D6).
var noTimeColumn = map[string]bool{"vmCallback": true}

func checkHeader(t *testing.T, rec *journalv1alpha1.JournalRecord, want *goldenExpected) {
	t.Helper()
	h := want.JournalHeader
	if rec.GetModuleId() != h.ModuleID || rec.GetDeviceType() != h.DeviceType || rec.GetSchemaVersion() != h.SchemaVersion {
		t.Errorf("헤더 module=%d device_type=%d schema=%d, 기대 %d %d %d",
			rec.GetModuleId(), rec.GetDeviceType(), rec.GetSchemaVersion(), h.ModuleID, h.DeviceType, h.SchemaVersion)
	}
	if rec.GetTenantId() != 0 || rec.GetSiteId() != 0 || rec.GetDeviceId() != 0 || rec.GetRecvTimeUs() != 1 {
		t.Error("테넌트·사이트·장비·수신 시각이 Source 값과 다르다")
	}
	var wantFlags uint32
	for _, f := range h.Flags {
		wantFlags |= uint32(journalv1alpha1.Flag_value[f])
	}
	if rec.GetFlags() != wantFlags {
		t.Errorf("flags=%#x, 기대 %#x", rec.GetFlags(), wantFlags)
	}
	w, _ := h.EventTimeUS.Int64()
	if noTimeColumn[want.Module] {
		// 원천에 시각 칸이 없는 모듈: 참조 매퍼는 0을 적고 ingest는 수신 시각으로 채운다(parse 규칙, 생성기 GoldenTest.NO_TIME_COLUMN).
		if w != 0 {
			t.Errorf("시각 칸 없는 모듈의 골든 event_time_us=%d, 기대 0", w)
		}
		w = rec.GetRecvTimeUs()
	}
	if rec.GetEventTimeUs() != w {
		t.Errorf("event_time_us=%d, 기대 %d", rec.GetEventTimeUs(), w)
	}
}

// checkFields는 필드 목록(공통·카테고리·장비 고유·raw)을 값·타입·순서까지 대조한다.
func checkFields(t *testing.T, rec *journalv1alpha1.JournalRecord, expect []goldenField) {
	t.Helper()
	got := rec.GetFields()
	if !sort.SliceIsSorted(got, func(i, j int) bool { return got[i].GetFieldId() < got[j].GetFieldId() }) {
		t.Error("fields가 field_id 오름차순이 아니다")
	}
	if len(got) != len(expect) {
		t.Errorf("필드 %d개, 기대 %d개", len(got), len(expect))
	}
	for i := 0; i < len(got) && i < len(expect); i++ {
		g, w := got[i], expect[i]
		if g.GetFieldId() != w.FieldID {
			t.Errorf("[%d] field_id=%d, 기대 %d(%s)", i, g.GetFieldId(), w.FieldID, w.Name)
			continue
		}
		if gv, wv := fieldText(g), expectText(t, w); gv != wv {
			t.Errorf("%s(%d) = %s, 기대 %s", w.Name, w.FieldID, gv, wv)
		}
	}
}

// fieldText·expectText는 두 쪽 값을 "타입:값" 문자열로 맞춰 비교한다.
func fieldText(f *journalv1alpha1.Field) string {
	switch v := f.GetValue().(type) {
	case *journalv1alpha1.Field_Str:
		return "str:" + v.Str
	case *journalv1alpha1.Field_I64:
		return "i64:" + strconv.FormatInt(v.I64, 10)
	case *journalv1alpha1.Field_F64:
		return "f64:" + strconv.FormatFloat(v.F64, 'g', -1, 64)
	case *journalv1alpha1.Field_B:
		return "b:" + strconv.FormatBool(v.B)
	case *journalv1alpha1.Field_Ip:
		return fmt.Sprintf("ip:%s/%d", net.IP(v.Ip).String(), len(v.Ip))
	case *journalv1alpha1.Field_TsUs:
		return "ts:" + strconv.FormatInt(v.TsUs, 10)
	case *journalv1alpha1.Field_StrList:
		return fmt.Sprintf("strs:%q", v.StrList.GetValues())
	case *journalv1alpha1.Field_I64List:
		return fmt.Sprintf("i64s:%v", v.I64List.GetValues())
	}
	return "없음"
}

func expectText(t *testing.T, w goldenField) string {
	t.Helper()
	switch w.Type {
	case "string", "country":
		var s string
		mustJSON(t, w.Value, &s)
		return "str:" + s
	case "int32", "int64":
		var n json.Number
		mustJSON(t, w.Value, &n)
		return "i64:" + n.String()
	case "double":
		var f float64
		mustJSON(t, w.Value, &f)
		return "f64:" + strconv.FormatFloat(f, 'g', -1, 64)
	case "bool":
		var b bool
		mustJSON(t, w.Value, &b)
		return "b:" + strconv.FormatBool(b)
	case "ip":
		var s string
		mustJSON(t, w.Value, &s)
		ip := net.ParseIP(s)
		n := 16
		if ip.To4() != nil {
			n = 4
		}
		return fmt.Sprintf("ip:%s/%d", ip.String(), n)
	case "timestamp":
		return "ts:" + w.ValueUS.String()
	case "string[]":
		var s []string
		mustJSON(t, w.Value, &s)
		return fmt.Sprintf("strs:%q", s)
	case "int64[]":
		var s []string
		mustJSON(t, w.Value, &s)
		vals := make([]int64, len(s))
		for i, x := range s {
			vals[i], _ = strconv.ParseInt(x, 10, 64)
		}
		return fmt.Sprintf("i64s:%v", vals)
	}
	t.Fatalf("모르는 타입 %s", w.Type)
	return ""
}

func mustJSON(t *testing.T, raw json.RawMessage, into any) {
	t.Helper()
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.UseNumber()
	if err := dec.Decode(into); err != nil {
		t.Fatalf("기대값 %s 해석 실패: %v", raw, err)
	}
}

// selectorOf는 정의 하나만 든 유효 목록의 고르기 표다(형식 묶음이면 묶음 멤버 모두가 형식 칸 — 장비 유형 기본과 같다).
func selectorOf(t testing.TB, p *catalog.Parser) *catalog.Selector {
	t.Helper()
	s, err := catalog.NewSelector([]catalog.ListEntry{{LogTypeID: p.ID, Parser: p}})
	if err != nil {
		t.Fatalf("고르기 표 %s: %v", p.ID, err)
	}
	return s
}
