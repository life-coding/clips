package parse

// 새 형식(작업 A10)을 Parser 전체 경로로 본다: 모듈 고르기(header·key·const·column), 봉투 칸 매핑, 중복 키 정책,
// 사전에 없는 키의 PARTIAL. 형식 자체의 의미는 scan 패키지의 형식 골든이 맡고, 여기서는 칸 표와의 연결만 본다.
// ingest-java의 FormatParserTest가 같은 사례를 같은 기대값으로 돈다.

import (
	"testing"

	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
)

// 사용자 등록 번호 범위(ADR-0011 결정 7)의 시험용 field_id: 모듈 m의 칸 i = base + m*1000 + i, raw는 +500.
const testFieldBase = 1_000_000_000

type testModule struct {
	key, logID string
	columns    []string
}

func testParser(id string, body schemagen.BodyKind, framing schemagen.Framing, src schemagen.ModuleSource, name string) schemagen.Parser {
	p := schemagen.Parser{
		ID: id, DeviceTypes: []string{"NGFW"}, FormatVersion: id, Framing: framing, Body: body,
		ModuleSource: src, ModuleColumn: -1, ModuleName: name, MinFields: 1,
		Limits:          schemagen.Limits{MaxLineBytes: 65536, MaxFields: 512, MaxFieldBytes: 8192},
		DefaultTimezone: "UTC", PairSepHeader: -1, PairSep: ' ', KVSep: '=', QuoteChars: "\"'", BackslashEscape: true,
		MaxDepth: 8,
	}
	switch body {
	case schemagen.BodyCEF:
		p.Header = []string{"cef_version", "device_vendor", "device_product", "device_version", "signature_id", "name", "severity"}
		p.HeaderSep, p.MinFields = '|', 7
	case schemagen.BodyLEEF:
		p.Header = []string{"leefversion", "vendor", "product", "version", "eventid", "delimiter"}
		p.HeaderSep, p.PairSepHeader, p.PairSep, p.MinFields = '|', 5, '\t', 5
	case schemagen.BodyDelimited:
		p.Delimiter, p.Quote, p.ModuleColumn = ',', '"', 0
	}
	return p
}

func formatCatalog(t *testing.T, p schemagen.Parser, mods []testModule) *catalog.Catalog {
	t.Helper()
	tables := catalog.Tables{
		SchemaVersion: 1, DeviceTypes: map[string]uint32{"NGFW": 1}, Parsers: []schemagen.Parser{p},
		Columns: map[schemagen.ModuleID][]schemagen.Column{}, Mappings: map[schemagen.ModuleID][]schemagen.Mapping{},
	}
	for m, tm := range mods {
		id := schemagen.ModuleID(testFieldBase + m)
		tables.Modules = append(tables.Modules, schemagen.Module{ID: id, Key: tm.key, Category: "test", ParserID: p.ID,
			DeviceTypes: p.DeviceTypes, ColumnCount: len(tm.columns), SourceLogID: tm.logID})
		for i, name := range tm.columns {
			fid := schemagen.FieldID(testFieldBase + m*1000 + i)
			tables.Columns[id] = append(tables.Columns[id], schemagen.Column{Name: name, FieldID: fid, RawFieldID: fid + 500,
				Type: schemagen.TypeString, QueryName: name, Collation: "ci"})
		}
	}
	cat, err := catalog.BuildFrom(tables)
	if err != nil {
		t.Fatalf("catalog.BuildFrom: %v", err)
	}
	return cat
}

func TestFormatParser(t *testing.T) {
	cefParser := testParser("cef", schemagen.BodyCEF, schemagen.FramingSyslog, schemagen.ModuleSourceHeader, "signature_id")
	cefMods := []testModule{
		{"port_scan", "100", []string{"device_vendor", "src", "msg", "syslog.hostname", "act"}},
		{"allowed", "200", []string{"src"}},
	}
	kvParser := func(dup schemagen.DuplicateKey) schemagen.Parser {
		p := testParser("kv", schemagen.BodyKV, schemagen.FramingSyslog, schemagen.ModuleSourceKey, "logid")
		p.DuplicateKey = dup
		return p
	}
	kvMods := []testModule{{"vpn", "13", []string{"logid", "user", "ip"}}}
	jsonParser := testParser("json", schemagen.BodyJSON, schemagen.FramingNone, schemagen.ModuleSourceConst, "audit")
	jsonMods := []testModule{{"audit", "audit", []string{"user.name", "src.ip", "tags.0", "tags.1"}}}
	sshParser := testParser("ssh", schemagen.BodyKV, schemagen.FramingSyslogRFC3164, schemagen.ModuleSourceHeader, "syslog.app_name")
	sshParser.FramingRequired = true
	sshMods := []testModule{{"sshd", "sshd", []string{"syslog.timestamp", "syslog.procid", "user"}}}
	leefParser := testParser("leef", schemagen.BodyLEEF, schemagen.FramingSyslog, schemagen.ModuleSourceHeader, "eventid")
	leefMods := []testModule{{"ev", "event", []string{"vendor", "src"}}}
	csvParser := testParser("csv", schemagen.BodyDelimited, schemagen.FramingNone, schemagen.ModuleSourceColumn, "")
	csvMods := []testModule{{"t", "T", []string{"type", "msg"}}}

	cases := []struct {
		name    string
		parser  schemagen.Parser
		mods    []testModule
		line    string
		reason  schemagen.RejectReason // 거절이면 이유, 아니면 0
		failed  bool
		module  string
		want    map[string]string
		partial bool
	}{
		{"CEF 헤더로 모듈 + 봉투 칸 + 모르는 키", cefParser, cefMods,
			"<134>Dec  6 10:00:00 fw01 CEF:0|Clips|Firewall|1.0|100|Port scan|7|src=192.0.2.10 msg=Port scan from host act=blocked extra=1",
			0, false, "port_scan",
			map[string]string{"device_vendor": "Clips", "src": "192.0.2.10", "msg": "Port scan from host", "syslog.hostname": "fw01", "act": "blocked"}, true},
		{"CEF 다른 모듈", cefParser, cefMods, "CEF:0|Clips|Firewall|1.0|200|Allowed|1|src=a", 0, false, "allowed",
			map[string]string{"src": "a"}, false},
		{"CEF 모르는 모듈", cefParser, cefMods, "CEF:0|Clips|Firewall|1.0|300|X|1|src=a", schemagen.RejectUnknownModule, true, "", nil, false},
		{"kv 키로 모듈, 중복은 뒤", kvParser(schemagen.DuplicateLast), kvMods, "logid=13 user=alice user=bob ip=198.51.100.9",
			0, false, "vpn", map[string]string{"logid": "13", "user": "bob", "ip": "198.51.100.9"}, false},
		{"kv 중복은 앞", kvParser(schemagen.DuplicateFirst), kvMods, "logid=13 user=alice user=bob",
			0, false, "vpn", map[string]string{"logid": "13", "user": "alice"}, false},
		{"kv 중복 거절", kvParser(schemagen.DuplicateReject), kvMods, "logid=13 user=alice user=bob",
			schemagen.RejectDuplicateKey, true, "", nil, false},
		{"kv 칸 없는 키의 중복은 상관없다", kvParser(schemagen.DuplicateReject), kvMods, "logid=13 x=1 x=2",
			0, false, "vpn", map[string]string{"logid": "13"}, true},
		{"kv 모듈 키 없음", kvParser(schemagen.DuplicateLast), kvMods, "user=alice", schemagen.RejectUnknownModule, true, "", nil, false},
		{"JSON const 모듈, 점 경로", jsonParser, jsonMods, `{"user":{"name":"alice"},"src":{"ip":"192.0.2.1"},"tags":["a","b"]}`,
			0, false, "audit", map[string]string{"user.name": "alice", "src.ip": "192.0.2.1", "tags.0": "a", "tags.1": "b"}, false},
		{"JSON null·빈 문자열은 값 없음", jsonParser, jsonMods, `{"user":{"name":null},"src":{"ip":""}}`,
			0, false, "audit", map[string]string{}, false},
		{"3164 TAG로 모듈", sshParser, sshMods, "<38>Dec  6 10:00:00 host01 sshd[42]: user=root",
			0, false, "sshd", map[string]string{"syslog.timestamp": "Dec  6 10:00:00", "syslog.procid": "42", "user": "root"}, false},
		{"3164 다른 TAG", sshParser, sshMods, "<38>Dec  6 10:00:00 host01 cron[1]: user=root", schemagen.RejectUnknownModule, true, "", nil, false},
		{"3164 TAG 없음", sshParser, sshMods, "<38>Dec  6 10:00:00 host01 user=root", schemagen.RejectTooFewFields, true, "", nil, false},
		{"LEEF 1.0", leefParser, leefMods, "LEEF:1.0|Clips|IPS|1.0|event|src=192.0.2.1", 0, false, "ev",
			map[string]string{"vendor": "Clips", "src": "192.0.2.1"}, false},
		{"CSV 따옴표", csvParser, csvMods, `T,"hello, ""world"""`, 0, false, "t",
			map[string]string{"type": "T", "msg": `hello, "world"`}, false},
		{"제어문자는 지우고 PARTIAL", kvParser(schemagen.DuplicateLast), kvMods, "logid=13 user=al\x01ice", 0, false, "vpn",
			map[string]string{"logid": "13", "user": "alice"}, true},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			cat := formatCatalog(t, tc.parser, tc.mods)
			p := New(cat, 1<<20)
			src := &Source{Selector: selectorOf(t, cat.Parsers[0]), RecvTimeUS: 1, DeviceType: 1}
			buf, out := p.AppendRecord(nil, []byte(tc.line), src)
			rec := decode(t, buf)
			if out.Failed != tc.failed || (tc.failed && out.Reason != tc.reason) {
				t.Fatalf("failed=%v 이유=%s, 기대 failed=%v 이유=%s", out.Failed, schemagen.RejectReasonNames[out.Reason],
					tc.failed, schemagen.RejectReasonNames[tc.reason])
			}
			if tc.failed {
				return
			}
			if out.Module.Key != tc.module {
				t.Fatalf("모듈 %s, 기대 %s", out.Module.Key, tc.module)
			}
			if got := rec.GetFlags()&FlagParsePartial != 0; got != tc.partial {
				t.Errorf("PARTIAL=%v, 기대 %v", got, tc.partial)
			}
			mod := out.Module
			for i, col := range mod.Columns {
				f := fieldByID(rec, uint32(col.FieldID))
				want, ok := tc.want[col.Name]
				switch {
				case ok && f == nil:
					t.Errorf("칸 %s가 없다. 기대 %q", col.Name, want)
				case ok && f.GetStr() != want:
					t.Errorf("칸 %s = %q, 기대 %q", col.Name, f.GetStr(), want)
				case !ok && f != nil:
					t.Errorf("칸 %d %s = %q, 기대 없음", i, col.Name, f.GetStr())
				}
			}
		})
	}
}

// TestBuildFromRejectsBadTables는 실행 중 표(D3)가 생성기 검사를 건너뛰어도 catalog가 막는지 본다.
func TestBuildFromRejectsBadTables(t *testing.T) {
	bad := []struct {
		name   string
		parser schemagen.Parser
		mods   []testModule
	}{
		{"헤더에 없는 모듈 칸", testParser("a", schemagen.BodyCEF, schemagen.FramingNone, schemagen.ModuleSourceHeader, "nope"), nil},
		{"JSON 깊이 0", func() schemagen.Parser {
			p := testParser("b", schemagen.BodyJSON, schemagen.FramingNone, schemagen.ModuleSourceKey, "k")
			p.MaxDepth = 0
			return p
		}(), nil},
		{"const 모듈이 둘", testParser("c", schemagen.BodyKV, schemagen.FramingNone, schemagen.ModuleSourceConst, "x"),
			[]testModule{{"x", "x", []string{"a"}}, {"y", "y", []string{"a"}}}},
		{"const 모듈이 없다", testParser("d", schemagen.BodyKV, schemagen.FramingNone, schemagen.ModuleSourceConst, "x"), nil},
		{"kv에 칸 번호", testParser("e", schemagen.BodyKV, schemagen.FramingNone, schemagen.ModuleSourceColumn, ""), nil},
	}
	for _, tc := range bad {
		t.Run(tc.name, func(t *testing.T) {
			tables := catalog.Tables{DeviceTypes: map[string]uint32{"NGFW": 1}, Parsers: []schemagen.Parser{tc.parser},
				Columns: map[schemagen.ModuleID][]schemagen.Column{}}
			for m, tm := range tc.mods {
				id := schemagen.ModuleID(testFieldBase + m)
				tables.Modules = append(tables.Modules, schemagen.Module{ID: id, Key: tm.key, ParserID: tc.parser.ID, SourceLogID: tm.logID})
				tables.Columns[id] = []schemagen.Column{{Name: "a", FieldID: schemagen.FieldID(id), Type: schemagen.TypeString}}
			}
			if _, err := catalog.BuildFrom(tables); err == nil {
				t.Fatal("거절해야 한다")
			}
		})
	}
}
