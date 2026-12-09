package parse

import (
	"bytes"
	"os"
	"path/filepath"
	"testing"

	journalv1alpha1 "github.com/life-coding/clips/journal/go/gen/journalv1alpha1"
	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
	"google.golang.org/protobuf/proto"
)

// 펼치기 부분 실패·상한 시험 (spec/journal/expand.md §3.3, 작업 D5). 골든(expanded.json)은 성공 경로만 덮으므로
// 값 칸을 깨뜨린 변형으로 나머지 규칙을 본다. 같은 변형을 Java 기준 구현이 MappingTableTest에서 본다.

func goldenInput(t testing.TB, module string) []byte {
	t.Helper()
	b, err := os.ReadFile(filepath.Join(repoRoot(t), "schema", "golden", module, "input.txt"))
	if err != nil {
		t.Fatal(err)
	}
	return bytes.TrimRight(b, "\r\n")
}

// setColumn은 구분자로 가른 줄의 칸 col(0부터)을 v로 바꾼 사본이다. bridgePort는 칸 번호 = 모듈 칸 번호다(delimited).
func setColumn(line []byte, sep byte, col int, v string) []byte {
	parts := bytes.Split(line, []byte{sep})
	parts[col] = []byte(v)
	return bytes.Join(parts, []byte{sep})
}

func colOf(t testing.TB, mod *catalog.Module, name string) int {
	t.Helper()
	i, ok := mod.ColumnIndex(name)
	if !ok {
		t.Fatalf("모듈 %s에 칸 %s가 없다", mod.Key, name)
	}
	return i
}

// expandRecords는 줄 하나를 처리해 레코드들을 풀어 돌려준다.
func expandRecords(t testing.TB, p *Parser, line []byte, src *Source) ([]*journalv1alpha1.JournalRecord, Outcome) {
	t.Helper()
	buf, out := p.AppendRecord(nil, line, src)
	var recs []*journalv1alpha1.JournalRecord
	from := 0
	for _, end := range p.RecordEnds() {
		var r journalv1alpha1.JournalRecord
		if err := proto.Unmarshal(buf[from:end], &r); err != nil {
			t.Fatalf("레코드를 읽지 못한다: %v", err)
		}
		recs = append(recs, &r)
		from = end
	}
	if out.Records != len(recs) || from != len(buf) {
		t.Fatalf("Records %d, 경계 %d개, 끝 %d/%d", out.Records, len(recs), from, len(buf))
	}
	return recs, out
}

func fieldMap(r *journalv1alpha1.JournalRecord) map[uint32]*journalv1alpha1.Field {
	m := map[uint32]*journalv1alpha1.Field{}
	for _, f := range r.GetFields() {
		m[f.GetFieldId()] = f
	}
	return m
}

const (
	fidProto    = uint32(schemagen.FieldProto)
	fidBytes    = uint32(schemagen.FieldBytes)
	fidPkts     = uint32(schemagen.FieldPkts)
	partialFlag = uint32(journalv1alpha1.Flag_FLAG_PARSE_PARTIAL)
)

func TestExpandPartialValues(t *testing.T) {
	cat := testCatalog(t)
	mod := moduleByKey(t, cat, "bridgePort")
	src := sourceFor(t, cat, mod)
	line := goldenInput(t, "bridgePort")
	bytesCol, pktsCol := colOf(t, mod, "in_rx_tcp_bytes"), colOf(t, mod, "in_rx_tcp_pkts")
	rawBytes := uint32(mod.Columns[bytesCol].RawFieldID)
	p := New(cat, 1<<20)

	for _, bad := range []string{"abc", "-5", "1.5", "99999999999999999999"} {
		t.Run("값 칸 "+bad, func(t *testing.T) {
			recs, out := expandRecords(t, p, setColumn(line, '`', bytesCol, bad), src)
			if len(recs) != 30 {
				t.Fatalf("레코드 %d개, 기대 30", len(recs))
			}
			f := fieldMap(recs[0])
			if _, has := f[fidBytes]; has {
				t.Error("실패한 값을 담았다")
			}
			if f[rawBytes].GetStr() != bad || f[fidPkts] == nil {
				t.Errorf("raw.in_rx_tcp_bytes %q, pkts %v — 원문 보존·다른 값 유지", f[rawBytes].GetStr(), f[fidPkts])
			}
			if recs[0].GetFlags()&partialFlag == 0 || recs[1].GetFlags()&partialFlag != 0 {
				t.Errorf("PARTIAL은 실패한 레코드에만: %x %x", recs[0].GetFlags(), recs[1].GetFlags())
			}
			if out.Flags&partialFlag == 0 {
				t.Error("Outcome.Flags는 레코드 플래그의 합이다")
			}
		})
	}

	t.Run("값 칸이 모두 빈 줄은 내지 않는다", func(t *testing.T) {
		v := setColumn(setColumn(line, '`', bytesCol, ""), '`', pktsCol, "")
		recs, _ := expandRecords(t, p, v, src)
		if len(recs) != 29 {
			t.Fatalf("레코드 %d개, 기대 29", len(recs))
		}
		for k, r := range recs {
			if r.GetExpandIndex() != uint32(k) || r.GetExpandCount() != 29 || r.GetFlags()&partialFlag != 0 {
				t.Fatalf("[%d] %d/%d flags %x", k, r.GetExpandIndex(), r.GetExpandCount(), r.GetFlags())
			}
		}
		// 첫 줄(inbound rx tcp)을 건너뛰었으므로 머리는 udp(17)다.
		if fieldMap(recs[0])[fidProto].GetI64() != 17 || len(recs[0].GetRaw()) == 0 {
			t.Errorf("머리 proto %d, 원문 %d바이트", fieldMap(recs[0])[fidProto].GetI64(), len(recs[0].GetRaw()))
		}
	})

	t.Run("낼 줄이 없으면 펼치지 않은 레코드 하나", func(t *testing.T) {
		v := line
		for _, r := range mod.Expand.Rows {
			for _, c := range r.From {
				v = setColumn(v, '`', c, "")
			}
		}
		recs, _ := expandRecords(t, p, v, src)
		if len(recs) != 1 {
			t.Fatalf("레코드 %d개, 기대 1", len(recs))
		}
		r := recs[0]
		f := fieldMap(r)
		if r.GetExpandIndex() != 0 || r.GetExpandCount() != 0 || r.GetFlags()&partialFlag == 0 || !bytes.Equal(r.GetRaw(), v) {
			t.Errorf("%d/%d flags %x 원문 %d바이트", r.GetExpandIndex(), r.GetExpandCount(), r.GetFlags(), len(r.GetRaw()))
		}
		if f[uint32(schemagen.FieldMetricsStatZone)] == nil || f[fidBytes] != nil {
			t.Error("바탕 필드는 담고 값은 없어야 한다")
		}
	})

	t.Run("바탕 필드 실패는 모든 레코드 PARTIAL, raw는 머리에만", func(t *testing.T) {
		dt := colOf(t, mod, "delta_time")
		rawDT := uint32(mod.Columns[dt].RawFieldID)
		recs, _ := expandRecords(t, p, setColumn(line, '`', dt, "x"), src)
		for k, r := range recs {
			_, hasRaw := fieldMap(r)[rawDT]
			if r.GetFlags()&partialFlag == 0 || hasRaw != (k == 0) {
				t.Fatalf("[%d] flags %x raw.delta_time %v", k, r.GetFlags(), hasRaw)
			}
		}
	})

	t.Run("원문 자르기 표시는 원문을 가진 머리에만", func(t *testing.T) {
		recs, _ := expandRecords(t, New(cat, 100), line, src)
		trunc := uint32(journalv1alpha1.Flag_FLAG_RAW_TRUNCATED)
		if recs[0].GetFlags()&trunc == 0 || len(recs[0].GetRaw()) != 100 || recs[1].GetFlags()&trunc != 0 || len(recs[1].GetRaw()) != 0 {
			t.Errorf("머리 %x/%d, 둘째 %x/%d", recs[0].GetFlags(), len(recs[0].GetRaw()), recs[1].GetFlags(), len(recs[1].GetRaw()))
		}
	})

	t.Run("머리만 장비 고유 필드를 가진다", func(t *testing.T) {
		recs, _ := expandRecords(t, p, line, src)
		for k, r := range recs {
			dev := false
			for id := range fieldMap(r) {
				dev = dev || id >= 100000
			}
			if dev != (k == 0) {
				t.Fatalf("[%d] 장비 고유 필드 %v", k, dev)
			}
		}
	})
}

// TestExpandDoesNotAllocate는 펼치기 경로(레코드 30개)도 줄당 할당이 0임을 본다(AGENTS.md §5.6).
func TestExpandDoesNotAllocate(t *testing.T) {
	cat := testCatalog(t)
	for _, key := range []string{"bridgePort", "stat_interface", "Aips_Interface"} {
		mod := moduleByKey(t, cat, key)
		src := sourceFor(t, cat, mod)
		line := goldenInput(t, key)
		p := New(cat, 1<<20)
		dst, _ := p.AppendRecord(nil, line, src)
		if allocs := testing.AllocsPerRun(200, func() { dst, _ = p.AppendRecord(dst[:0], line, src) }); allocs != 0 {
			t.Errorf("%s: 줄당 할당 %.1f, 기대 0", key, allocs)
		}
	}
}

// TestBoolConst는 bool const(D5)가 레코드에 bool 값으로 담기는지 본다 — 합계 칸이 없는 metrics 모듈의 summary = false.
func TestBoolConst(t *testing.T) {
	cat := testCatalog(t)
	mod := moduleByKey(t, cat, "dpxStatus")
	recs, out := expandRecords(t, New(cat, 1<<20), goldenInput(t, "dpxStatus"), sourceFor(t, cat, mod))
	f := fieldMap(recs[0])[uint32(schemagen.FieldMetricsSummary)]
	if f == nil || f.GetValue() == nil || f.GetB() || out.Flags&partialFlag != 0 {
		t.Fatalf("summary = %v, flags %x — bool false여야 한다", f, out.Flags)
	}
	if _, isBool := f.GetValue().(*journalv1alpha1.Field_B); !isBool {
		t.Fatalf("summary 타입 %T", f.GetValue())
	}
}

// TestAipsPktDirInbound는 낱말 방향(Inbound·outbound)이 대소문자와 무관하게 매핑되는지 본다. A12의 사전 키가 섞인
// 대소문자(Inbound)라 대문자로 올린 입력과 맞지 않던 버그를 D5에서 고쳤다(dictionaries/direction.json aips_pkt_dir).
func TestAipsPktDirInbound(t *testing.T) {
	cat := testCatalog(t)
	mod := moduleByKey(t, cat, "Aips_Event")
	line := goldenInput(t, "Aips_Event")
	for word, want := range map[string]string{"Inbound": "inbound", "OUTBOUND": "outbound", "outbound": "outbound", "EI": "inbound"} {
		v := bytes.Replace(line, []byte("\tpkt_dir=EI\t"), []byte("\tpkt_dir="+word+"\t"), 1)
		recs, out := expandRecords(t, New(cat, 1<<20), v, sourceFor(t, cat, mod))
		got := fieldMap(recs[0])[uint32(schemagen.FieldThreatDirection)].GetStr()
		if got != want || out.Flags&partialFlag != 0 {
			t.Errorf("pkt_dir=%s → direction %q flags %x, 기대 %q", word, got, out.Flags, want)
		}
	}
}

// BenchmarkExpand는 펼치기 비용을 줄·레코드 단위로 잰다(D5 결과의 EPS 영향). 비교용으로 펼치지 않는 dpxIps를 함께 잰다.
// go test -run x -bench Expand -benchmem ./internal/parse
func BenchmarkExpand(b *testing.B) {
	cat := testCatalog(b)
	for _, key := range []string{"bridgePort", "physicalPort", "dpxIps"} {
		b.Run(key, func(b *testing.B) {
			mod := moduleByKey(b, cat, key)
			src := sourceFor(b, cat, mod)
			line := goldenInput(b, key)
			p := New(cat, 1<<20)
			dst := make([]byte, 0, 64<<10)
			var records int
			b.ReportAllocs()
			for b.Loop() {
				var out Outcome
				dst, out = p.AppendRecord(dst[:0], line, src)
				records += out.Records
			}
			sec := b.Elapsed().Seconds()
			b.ReportMetric(float64(b.N)/sec, "lines/s")
			b.ReportMetric(float64(records)/sec, "records/s")
		})
	}
}
