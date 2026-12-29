package parse

import (
	"bytes"
	"os"
	"path/filepath"
	"strings"
	"testing"

	journalv1alpha1 "github.com/life-coding/clips/journal/go/gen/journalv1alpha1"
	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
	"google.golang.org/protobuf/proto"
)

func goldenLine(t testing.TB, module string) []byte {
	t.Helper()
	b, err := os.ReadFile(filepath.Join(repoRoot(t), "schema", "golden", module, "input.txt"))
	if err != nil {
		t.Fatal(err)
	}
	return bytes.TrimRight(b, "\r\n")
}

func decode(t testing.TB, b []byte) *journalv1alpha1.JournalRecord {
	t.Helper()
	var rec journalv1alpha1.JournalRecord
	if err := proto.Unmarshal(b, &rec); err != nil {
		t.Fatalf("레코드를 읽지 못한다: %v", err)
	}
	return &rec
}

func fieldByID(rec *journalv1alpha1.JournalRecord, id uint32) *journalv1alpha1.Field {
	for _, f := range rec.GetFields() {
		if f.GetFieldId() == id {
			return f
		}
	}
	return nil
}

// TestAdversarial은 깨진 입력이 panic 없이 그 건만 거절(FLAG_PARSE_FAILED로 보존)되거나
// 부분 매핑으로 표시되는지 본다 (docs/coding-rules.md §3.1).
func TestAdversarial(t *testing.T) {
	cat := testCatalog(t)
	xtg := moduleByKey(t, cat, "traffic_allow")
	dpx := moduleByKey(t, cat, "dpxIps")
	aips := moduleByKey(t, cat, "Aips_Event")
	xtgLine := goldenLine(t, "traffic_allow")
	dpxLine := goldenLine(t, "dpxIps")
	aipsLine := goldenLine(t, "Aips_Event")

	cases := []struct {
		name    string
		mod     *catalog.Module
		line    []byte
		failed  bool
		reason  schemagen.RejectReason
		partial bool
	}{
		{"빈 줄", xtg, []byte("  \t "), false, schemagen.RejectEmptyLine, false},
		{"줄 상한 초과", dpx, bytes.Repeat([]byte("a"), 65537), true, schemagen.RejectLineTooLong, false},
		{"syslog 헤더 없음(필수)", xtg, []byte("1740734285`336ec3`XTG`0``2101"), true, schemagen.RejectFramingInvalid, false},
		{"syslog PRI 닫힘 없음", xtg, []byte("<134 1 x"), true, schemagen.RejectFramingInvalid, false},
		{"칸 모자람", dpx, []byte("3`0`2`1"), true, schemagen.RejectTooFewFields, false},
		{"칸 너무 많음", dpx, []byte(strings.Repeat("x`", 600)), true, schemagen.RejectTooManyFields, false},
		{"칸 하나가 너무 김", dpx, []byte("3`0`2`1`id`3020`" + strings.Repeat("y", 9000)), true, schemagen.RejectFieldTooLong, false},
		{"모르는 모듈", dpx, []byte("3`0`2`1`id`9999`20240607`09:34:12"), true, schemagen.RejectUnknownModule, false},
		{"모듈 칸이 비었다", dpx, []byte("3`0`2`1`id``20240607`09:34:12"), true, schemagen.RejectUnknownModule, false},
		{"LEEF 아님", aips, []byte("NOTLEEF|a|b|c|event||k=v"), true, schemagen.RejectFramingInvalid, false},
		{"LEEF 헤더 모자람", aips, []byte("LEEF:2.0|Clips|AIPS"), true, schemagen.RejectTooFewFields, false},
		{"LEEF 모르는 eventid", aips, []byte("LEEF:2.0|Clips|AIPS|1.0|nope||k=v"), true, schemagen.RejectUnknownModule, false},
		{"선언보다 적은 칸(잘린 줄)", dpx, dpxLine[:len(dpxLine)/2], false, 0, true},
		{"선언보다 많은 칸", dpx, append(append([]byte{}, dpxLine...), "`extra`more"...), false, 0, true},
		{"끝 구분자만 더 있음", dpx, append(append([]byte{}, dpxLine...), '`'), false, 0, false},
		{"제어문자(줄바꿈 주입 아님)", xtg, bytes.Replace(xtgLine, []byte("XTG`0"), []byte("X\x00T\x1bG`0"), 1), false, 0, true},
		{"LEEF 사전에 없는 키", aips, append(append([]byte{}, aipsLine...), "\tunknown_key=1"...), false, 0, true},
		{"LEEF key=value 모양 아님", aips, append(append([]byte{}, aipsLine...), "\tnoequals"...), false, 0, true},
		{"깨진 UTF-8", dpx, bytes.Replace(dpxLine, []byte("4806bc"), []byte("48\xff\xfe"), 1), false, 0, false},
	}
	p := New(cat, 1<<20)
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			src := sourceFor(t, cat, tc.mod)
			buf, out := p.AppendRecord(nil, tc.line, src)
			if len(bytes.TrimSpace(tc.line)) == 0 {
				if !out.Skipped || len(buf) != 0 {
					t.Fatalf("빈 줄은 레코드 없이 건너뛰어야 한다: %+v", out)
				}
				return
			}
			rec := decode(t, buf)
			if out.Failed != tc.failed {
				t.Fatalf("Failed=%v(이유 %d), 기대 %v", out.Failed, out.Reason, tc.failed)
			}
			if tc.failed {
				if out.Reason != tc.reason {
					t.Errorf("이유 %d, 기대 %d", out.Reason, tc.reason)
				}
				if rec.GetFlags()&FlagParseFailed == 0 || len(rec.GetFields()) != 0 || rec.GetModuleId() != 0 {
					t.Errorf("실패 레코드는 raw만 담고 FLAG_PARSE_FAILED: flags=%#x fields=%d", rec.GetFlags(), len(rec.GetFields()))
				}
				if !bytes.Equal(rec.GetRaw(), tc.line) {
					t.Error("실패한 줄의 raw가 보존되지 않았다")
				}
				return
			}
			if got := rec.GetFlags()&FlagParsePartial != 0; got != tc.partial {
				t.Errorf("PARTIAL=%v, 기대 %v", got, tc.partial)
			}
		})
	}
}

func TestSanitizeStripsControlBytes(t *testing.T) {
	cat := testCatalog(t)
	xtg := moduleByKey(t, cat, "traffic_allow")
	line := bytes.Replace(goldenLine(t, "traffic_allow"), []byte("`XTG`"), []byte("`X\x00T\nG`"), 1)
	p := New(cat, 1<<20)
	buf, out := p.AppendRecord(nil, line, sourceFor(t, cat, xtg))
	if out.Sanitized != 1 {
		t.Fatalf("지운 제어문자 %d개, 기대 1(LF는 지우지 않는다)", out.Sanitized)
	}
	rec := decode(t, buf)
	if f := fieldByID(rec, 100002); f.GetStr() != "XT\nG" {
		t.Errorf("host_name=%q", f.GetStr())
	}
	if !bytes.Equal(rec.GetRaw(), line) {
		t.Error("raw는 손대지 않은 원문이어야 한다")
	}
}

func TestBrokenUTF8BecomesReplacementChar(t *testing.T) {
	cat := testCatalog(t)
	dpx := moduleByKey(t, cat, "dpxIps")
	line := bytes.Replace(goldenLine(t, "dpxIps"), []byte("4806bc"), []byte("48\xffbc"), 1)
	buf, _ := New(cat, 1<<20).AppendRecord(nil, line, sourceFor(t, cat, dpx))
	if f := fieldByID(decode(t, buf), 103004); f.GetStr() != "48�bc" {
		t.Errorf("id=%q", f.GetStr())
	}
}

func TestRawTruncated(t *testing.T) {
	cat := testCatalog(t)
	dpx := moduleByKey(t, cat, "dpxIps")
	line := goldenLine(t, "dpxIps")
	buf, out := New(cat, 10).AppendRecord(nil, line, sourceFor(t, cat, dpx))
	rec := decode(t, buf)
	if out.Flags&FlagRawTruncated == 0 || len(rec.GetRaw()) != 10 {
		t.Fatalf("raw 상한을 넘으면 잘라서 담고 FLAG_RAW_TRUNCATED: flags=%#x raw=%d", out.Flags, len(rec.GetRaw()))
	}
	if len(rec.GetFields()) == 0 {
		t.Error("raw가 잘려도 파싱은 원문 전체로 한다")
	}
}

func TestDeviceFlagsCarried(t *testing.T) {
	cat := testCatalog(t)
	dpx := moduleByKey(t, cat, "dpxIps")
	src := &Source{Selector: selectorOf(t, dpx.Parser), RecvTimeUS: 42, TenantID: 7, SiteID: 3, DeviceID: 99, DeviceType: 4, Flags: FlagDeviceUnknown}
	buf, _ := New(cat, 1<<20).AppendRecord(nil, goldenLine(t, "dpxIps"), src)
	rec := decode(t, buf)
	if rec.GetTenantId() != 7 || rec.GetSiteId() != 3 || rec.GetDeviceId() != 99 || rec.GetRecvTimeUs() != 42 ||
		rec.GetFlags()&FlagDeviceUnknown == 0 {
		t.Errorf("Source 값이 헤더에 그대로 실려야 한다: %v", rec)
	}
}

// FuzzAppendRecord는 어떤 바이트도 panic 없이 생성 코드가 읽을 수 있는 레코드가 되는지 본다.
func FuzzAppendRecord(f *testing.F) {
	for _, m := range []string{"traffic_allow", "dpxIps", "Attack_Start", "Aips_Event"} {
		f.Add(goldenLine(f, m), uint8(0))
	}
	cat := testCatalog(f)
	p := New(cat, 1<<20)
	f.Fuzz(func(t *testing.T, line []byte, parser uint8) {
		pd := cat.Parsers[int(parser)%len(cat.Parsers)]
		src := &Source{Selector: selectorOf(t, pd), DeviceType: pd.DeviceTypeCodes[0]}
		buf, out := p.AppendRecord(nil, line, src)
		if out.Skipped {
			return
		}
		decode(t, buf)
	})
}
