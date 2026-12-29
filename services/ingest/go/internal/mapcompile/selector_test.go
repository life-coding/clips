package mapcompile

// 장비의 로그 유형 목록으로 줄마다 고르기(S33·D9, docs/spec/ingest-config.md §4.12): 사용자 묶음의 format_of 컴파일 →
// catalog.NewSelector(형식 칸·종류 표) → parse(줄 모양 → 한 번 나누기 → 종류 표)를 끝까지 지난다.

import (
	"bytes"
	"encoding/json"
	"errors"
	"net/netip"
	"runtime"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
	"github.com/life-coding/clips/services/ingest/go/internal/devtable"
	"github.com/life-coding/clips/services/ingest/go/internal/parse"
)

// userMod는 시험용 사용자 모듈 하나다. mapping이 nil이면 공통 필드 없이 category만 정한 매핑이다.
type userMod struct {
	key, logID string
	fields     []any
	mapping    map[string]any
}

// userBundle은 사용자 묶음을 만든다. 번호는 server 대장이 하듯 모듈마다 블록 하나(slot), 칸 순서대로 발급한다.
func userBundle(t testing.TB, lt string, parser map[string]any, slot int, mods ...userMod) *Bundle {
	t.Helper()
	f := newFixture(t)
	schema := map[string]any{}
	blocks := map[string]any{}
	var entries, moduleIDs []map[string]any
	var mappings []json.RawMessage
	for k, m := range mods {
		block := int64(UserIDFrom) + int64(slot+k)*UserFieldBlockSize
		schema[m.key] = map[string]any{"logId": m.logID, "logName": m.key, "device": "NGFW", "fields": m.fields}
		blocks[m.key] = block
		moduleIDs = append(moduleIDs, map[string]any{"module_id": int64(UserIDFrom) + int64(slot+k), "module": m.key, "source_log_id": m.logID})
		for i, raw := range m.fields {
			fld := raw.(map[string]any)
			name := fld["fieldName"].(string)
			entries = append(entries,
				map[string]any{"field_id": block + int64(i), "key": m.key + "." + name, "layer": "device:" + m.key, "type": f.typeFor[fld["type"].(string)]},
				map[string]any{"field_id": block + 500 + int64(i), "key": m.key + ".raw." + name, "layer": "device:" + m.key, "type": "string"})
		}
		mp := m.mapping
		if mp == nil {
			mp = map[string]any{"category": "traffic", "ocsf": map[string]any{"class_uid": 4001, "activity_id": 6}, "common": []any{}, "category_fields": []any{}}
		}
		mp["module"], mp["parser"] = m.key, parser["id"]
		mappings = append(mappings, mustJSON(t, mp))
	}
	return &Bundle{Name: lt, LogTypeID: lt, Parser: mustJSON(t, parser), LogSchema: mustJSON(t, schema), Mappings: mappings,
		Dictionaries: []json.RawMessage{mustJSON(t, f.dict)},
		FieldIDs:     mustJSON(t, map[string]any{"module_device_blocks": blocks, "entries": entries}),
		ModuleIDs:    mustJSON(t, map[string]any{"modules": moduleIDs})}
}

func strField(name, searchIndex string) map[string]any {
	f := map[string]any{"section": "body", "fieldName": name, "type": "string"}
	if searchIndex != "" {
		f["searchIndex"] = searchIndex
	}
	return f
}

// xtgKind는 기본 제공 xtg 형식(백틱 CSV, 6번째 칸 module_flag)에 종류 하나를 더하는 사용자 유형이다(§4.12 R3).
func xtgKind(t testing.TB, lt, kind string, slot int) *Bundle {
	fields := []any{strField("c0", ""), strField("c1", ""), strField("c2", ""), strField("c3", ""), strField("c4", ""),
		strField("module_flag", "module")}
	return userBundle(t, lt, map[string]any{"id": lt + "-p", "format_of": "xtg-syslog-csv-v1"}, slot,
		userMod{key: strings.ReplaceAll(lt, "-", "_"), logID: kind, fields: fields})
}

// leefOwner는 LEEF 형식을 가진 사용자 유형이다. 조건 contains "LEEF:" within 512, 종류 칸 없음(받는 쪽, 지금 server가 만드는 모양).
func leefOwner(t testing.TB, lt string, slot int, when bool) *Bundle {
	sel := map[string]any{"device_types": []any{}, "format_version": lt}
	if when {
		sel["shape"] = map[string]any{"when": []any{map[string]any{"contains": "LEEF:", "within": 512}}}
	}
	parser := map[string]any{"id": lt + "-p", "select": sel,
		"framing": map[string]any{"kind": "syslog", "required": false},
		"body": map[string]any{"kind": "leef", "header_delimiter": "|",
			"header_columns": []any{"leefversion", "vendor", "product", "version", "eventid", "delimiter"},
			"pair_delimiter": "\t", "pair_delimiter_source": "header:delimiter", "kv_separator": "=",
			"module_id_source": "const:" + lt, "min_fields": 2},
		"limits": map[string]any{"max_line_bytes": 65536, "max_fields": 256, "max_field_bytes": 8192}}
	return userBundle(t, lt, parser, slot, userMod{key: strings.ReplaceAll(lt, "-", "_"), logID: lt,
		fields: []any{strField("src_ip", ""), strField("vpn_user", "")}})
}

// buildWith는 콘텐츠 팩 + 묶음들로 표를 만든다.
func buildWith(t testing.TB, bundles ...*Bundle) *catalog.Catalog {
	t.Helper()
	cat, err := Build(testRef(t), catalog.Generated(), testRef(t).SchemaVersion+1, bundles, nil)
	if err != nil {
		t.Fatalf("Build: %v", err)
	}
	return cat
}

// listOf는 로그 유형 ID 목록의 고르기 표다. 사용자 유형 ID → 파서는 묶음 이름 규칙(<lt>-p)으로 푼다(confsync resolver가 하는 일).
func listOf(t testing.TB, cat *catalog.Catalog, ids ...string) (*catalog.Selector, error) {
	t.Helper()
	var list []catalog.ListEntry
	for _, id := range ids {
		p := cat.ParserByID(id)
		if p == nil {
			p = cat.ParserByID(id + "-p")
		}
		if p == nil {
			t.Fatalf("로그 유형 %s의 파서가 없다", id)
		}
		list = append(list, catalog.ListEntry{LogTypeID: id, Parser: p})
	}
	return catalog.NewSelector(list)
}

func mustList(t testing.TB, cat *catalog.Catalog, ids ...string) *catalog.Selector {
	t.Helper()
	s, err := listOf(t, cat, ids...)
	if err != nil {
		t.Fatalf("목록 %v: %v", ids, err)
	}
	return s
}

func parseWith(cat *catalog.Catalog, sel *catalog.Selector, line []byte) parse.Outcome {
	p := parse.New(cat, 1<<20)
	_, out := p.AppendRecord(nil, line, &parse.Source{Selector: sel, RecvTimeUS: 7, DeviceType: 1})
	return out
}

// xtgLine은 traffic_allow 골든 줄의 종류 칸(6번째, module_flag)을 kind로 바꾼 줄이다.
func xtgLine(t testing.TB, kind string) []byte {
	line := goldenLines(t)["traffic_allow"]
	out := bytes.Replace(line, []byte("`2101`"), []byte("`"+kind+"`"), 1)
	if bytes.Equal(out, line) && kind != "2101" {
		t.Fatal("traffic_allow 줄에 종류 칸 2101이 없다")
	}
	return out
}

// TestSelectorMixedList: NGFW 장비 목록 = 기본 제공 xtg + 사용자 A(format_of xtg, 종류 9999) + 사용자 B(LEEF, contains "LEEF:" within 512).
// 기본 제공 종류 줄·9999 줄·LEEF 줄이 각각 맞는 모듈로 간다(§4.12 R1~R3). 표에 없는 종류는 unknown_module이고 후보 키의 로그 유형은
// 형식 주인(xtg)이다.
func TestSelectorMixedList(t *testing.T) {
	cat := buildWith(t, xtgKind(t, "ngfw-fw5-session", "9999", 1), leefOwner(t, "ngfw-vpn-leef", 2, true))
	sel := mustList(t, cat, "xtg-syslog-csv-v1", "ngfw-fw5-session", "ngfw-vpn-leef")
	if sel.Formats() != 2 {
		t.Fatalf("형식 칸 %d개, 기대 2(xtg + LEEF)", sel.Formats())
	}
	if got := strings.Join(sel.OwnerIDs(), ","); got != "ngfw-vpn-leef,xtg-syslog-csv-v1" {
		t.Fatalf("형식 칸 주인(고르는 순서) %s", got)
	}
	leef := append([]byte("<134>Dec  6 10:00:00 vpn1 vpn: "), goldenLines(t)["Aips_Event"]...)
	for name, tc := range map[string]struct {
		line   []byte
		module string
	}{
		"기본 제공 종류":    {goldenLines(t)["traffic_allow"], "traffic_allow"},
		"더한 종류 9999":  {xtgLine(t, "9999"), "ngfw_fw5_session"},
		"LEEF 줄":      {leef, "ngfw_vpn_leef"},
		"다른 기본 제공 종류": {goldenLines(t)["traffic_deny"], "traffic_deny"},
	} {
		out := parseWith(cat, sel, tc.line)
		if out.Failed || out.Module == nil || out.Module.Key != tc.module {
			t.Errorf("%s: %+v, 기대 모듈 %s", name, out, tc.module)
		}
	}
	out := parseWith(cat, sel, xtgLine(t, "7777"))
	if !out.Failed || out.Reason != schemagen.RejectUnknownModule || out.Format == nil || out.Format.OwnerLogTypeID != "xtg-syslog-csv-v1" {
		t.Fatalf("표에 없는 종류: %+v", out)
	}
}

// TestSelectorNewDevice: 새 장비 목록 = 사용자 유형 셋 — 첫 유형(acme kv)이 형식·종류 칸(key:type)을 정하고, 둘은 format_of로
// 종류만 더한다(§4.12 R4). 표에 없는 값은 unknown_module이고 후보 키 = (첫 유형 ID, 값).
func TestSelectorNewDevice(t *testing.T) {
	f := newFixture(t)
	sel := f.parser["select"].(map[string]any)
	sel["device_types"] = []any{}
	f.parser["id"], f.mapping["parser"] = "acme-p", "acme-p"
	owner := f.bundle(t)
	owner.Name, owner.LogTypeID = "acme", "acme"
	kindOf := func(lt, kind string, slot int) *Bundle {
		fields := f.fields()
		mp := map[string]any{}
		_ = json.Unmarshal(mustJSON(t, f.mapping), &mp)
		return userBundle(t, lt, map[string]any{"id": lt + "-p", "format_of": "acme"}, slot,
			userMod{key: "acme_" + kind, logID: kind, fields: fields, mapping: mp})
	}
	cat := buildWith(t, owner, kindOf("acme-auth", "auth", 5), kindOf("acme-dns", "dns", 6))
	s := mustList(t, cat, "acme", "acme-auth", "acme-dns")
	if s.Formats() != 1 {
		t.Fatalf("형식 칸 %d개, 기대 1", s.Formats())
	}
	for kind, module := range map[string]string{"traffic": acmeModuleKey, "auth": "acme_auth", "dns": "acme_dns"} {
		line := strings.Replace(acmeLine, "type=traffic", "type="+kind, 1)
		out := parseWith(cat, s, []byte(line))
		if out.Failed || out.Module == nil || out.Module.Key != module {
			t.Errorf("type=%s: %+v, 기대 %s", kind, out, module)
		}
	}
	p := parse.New(cat, 1<<20)
	_, out := p.AppendRecord(nil, []byte(strings.Replace(acmeLine, "type=traffic", "type=zzz", 1)), &parse.Source{Selector: s, RecvTimeUS: 7})
	if !out.Failed || out.Reason != schemagen.RejectUnknownModule || out.Format.OwnerLogTypeID != "acme" || string(p.UnknownModuleToken()) != "zzz" {
		t.Fatalf("표에 없는 값: %+v 값 %q", out, p.UnknownModuleToken())
	}
}

// TestSelectorRejects: §4.12 R5 겹침 (a)~(f)와 R4를 고르기 표 만들 때 거절한다.
func TestSelectorRejects(t *testing.T) {
	cat := buildWith(t,
		xtgKind(t, "k9999", "9999", 1), xtgKind(t, "k9999b", "9999", 2), xtgKind(t, "k2101", "2101", 3),
		leefOwner(t, "leef-a", 4, true), leefOwner(t, "leef-b", 5, true), leefOwner(t, "leef-plain", 6, false),
		userBundle(t, "xtg-recv-a", map[string]any{"id": "xtg-recv-a-p", "format_of": "xtg-syslog-csv-v1",
			"body": map[string]any{"module_id_source": "const:ra"}}, 7, userMod{key: "xtg_recv_a", logID: "ra",
			fields: []any{strField("c0", ""), strField("c1", ""), strField("c2", ""), strField("c3", ""), strField("c4", ""), strField("c5", "")}}),
		userBundle(t, "xtg-recv-b", map[string]any{"id": "xtg-recv-b-p", "format_of": "xtg-syslog-csv-v1",
			"body": map[string]any{"module_id_source": "const:rb"}}, 8, userMod{key: "xtg_recv_b", logID: "rb",
			fields: []any{strField("c0", ""), strField("c1", ""), strField("c2", ""), strField("c3", ""), strField("c4", ""), strField("c5", "")}}),
	)
	cases := []struct {
		name, rule string
		ids        []string
	}{
		{"(a) 조건 없는 칸 둘", catalog.RuleTwoUnconditioned, []string{"xtg-syslog-csv-v1", "leef-plain"}},
		{"(a) 기본 제공 둘", catalog.RuleTwoUnconditioned, []string{"xtg-syslog-csv-v1", "dpx-csv-v3"}},
		{"(b) 조건이 똑같다", catalog.RuleSameCondition, []string{"xtg-syslog-csv-v1", "leef-a", "leef-b"}},
		{"(c) 같은 종류 값 둘", catalog.RuleSameKind, []string{"xtg-syslog-csv-v1", "k9999", "k9999b"}},
		{"(c) 기본 제공 종류와 같은 값", catalog.RuleSameKind, []string{"xtg-syslog-csv-v1", "k2101"}},
		{"(d) 받는 쪽 둘", catalog.RuleTwoReceivers, []string{"xtg-syslog-csv-v1", "xtg-recv-a", "xtg-recv-b"}},
		{"(e) 주인이 목록에 없다", catalog.RuleOwnerMissing, []string{"leef-a", "k9999"}},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			_, err := listOf(t, cat, tc.ids...)
			var se *catalog.SelectorError
			if !errors.As(err, &se) || se.Rule != tc.rule {
				t.Fatalf("오류 %v, 기대 규칙 %s", err, tc.rule)
			}
		})
	}
	t.Run("(f) 목록 33개", func(t *testing.T) {
		list := make([]catalog.ListEntry, 33)
		for i := range list {
			list[i] = catalog.ListEntry{LogTypeID: "x", Parser: cat.ParserByID("xtg-syslog-csv-v1")}
		}
		var se *catalog.SelectorError
		if _, err := catalog.NewSelector(list); !errors.As(err, &se) || se.Rule != catalog.RuleLimit {
			t.Fatalf("오류 %v", err)
		}
	})
	t.Run("(f) 형식 칸 9개", func(t *testing.T) {
		var bundles []*Bundle
		var ids []string
		for i := 0; i < 9; i++ {
			lt := "leef-n" + string(rune('a'+i))
			b := leefOwner(t, lt, 20+i, true)
			var pj map[string]any
			_ = json.Unmarshal(b.Parser, &pj)
			pj["select"].(map[string]any)["shape"] = map[string]any{"when": []any{map[string]any{"starts_with": "N" + string(rune('a'+i))}}}
			b.Parser = mustJSON(t, pj)
			bundles = append(bundles, b)
			ids = append(ids, lt)
		}
		c := buildWith(t, bundles...)
		var se *catalog.SelectorError
		if _, err := listOf(t, c, ids...); !errors.As(err, &se) || se.Rule != catalog.RuleLimit {
			t.Fatalf("오류 %v", err)
		}
	})
}

// TestFormatOfCompileRejects: format_of 정의는 형식 칸을 다시 적지 않고, 주인은 이 판에 있어야 하며 사슬이 없다(IC-D33).
func TestFormatOfCompileRejects(t *testing.T) {
	fields := []any{strField("c0", ""), strField("c1", ""), strField("c2", ""), strField("c3", ""), strField("c4", ""), strField("module_flag", "module")}
	mk := func(parser map[string]any) *Bundle {
		return userBundle(t, "bad", parser, 1, userMod{key: "bad_mod", logID: "9999", fields: fields})
	}
	cases := map[string]*Bundle{
		"주인이 없다":          mk(map[string]any{"id": "bad-p", "format_of": "no-such"}),
		"framing을 다시 적었다": mk(map[string]any{"id": "bad-p", "format_of": "xtg-syslog-csv-v1", "framing": map[string]any{"kind": "none"}}),
		"body 칸을 다시 적었다":  mk(map[string]any{"id": "bad-p", "format_of": "xtg-syslog-csv-v1", "body": map[string]any{"kind": "delimited"}}),
		"종류 칸을 바꿨다":       mk(map[string]any{"id": "bad-p", "format_of": "xtg-syslog-csv-v1", "body": map[string]any{"module_id_source": "column:3"}}),
		"shape를 적었다": mk(map[string]any{"id": "bad-p", "format_of": "xtg-syslog-csv-v1",
			"select": map[string]any{"shape": map[string]any{"when": []any{map[string]any{"starts_with": "X"}}}}}),
	}
	for name, b := range cases {
		t.Run(name, func(t *testing.T) {
			_, err := Build(testRef(t), catalog.Generated(), testRef(t).SchemaVersion+1, []*Bundle{b}, nil)
			if err == nil {
				t.Fatal("거절해야 한다")
			}
			t.Log(err)
		})
	}
	t.Run("사슬", func(t *testing.T) {
		chain := userBundle(t, "chain", map[string]any{"id": "chain-p", "format_of": "first"}, 2,
			userMod{key: "chain_mod", logID: "8888", fields: fields})
		if _, err := Build(testRef(t), catalog.Generated(), testRef(t).SchemaVersion+1,
			[]*Bundle{xtgKind(t, "first", "9999", 1), chain}, nil); err == nil {
			t.Fatal("format_of의 주인이 format_of면 거절해야 한다")
		}
	})
	t.Run("받는 쪽 주인에 종류를 더한다(R4)", func(t *testing.T) {
		kind := userBundle(t, "onto-recv", map[string]any{"id": "onto-recv-p", "format_of": "leef-r"}, 3,
			userMod{key: "onto_recv", logID: "x", fields: []any{strField("src_ip", "")}})
		if _, err := Build(testRef(t), catalog.Generated(), testRef(t).SchemaVersion+1,
			[]*Bundle{leefOwner(t, "leef-r", 1, true), kind}, nil); err == nil {
			t.Fatal("주인이 받는 쪽이면 종류를 더할 수 없다")
		}
	})
}

// TestSelectDoesNotAllocate: 형식 칸 고르기 + 파싱은 줄마다 할당하지 않는다(AGENTS.md §5.6, IC-N16).
func TestSelectDoesNotAllocate(t *testing.T) {
	cat := buildWith(t, xtgKind(t, "ngfw-fw5-session", "9999", 1), leefOwner(t, "ngfw-vpn-leef", 2, true))
	sel := mustList(t, cat, "xtg-syslog-csv-v1", "ngfw-fw5-session", "ngfw-vpn-leef")
	leef := append([]byte("<134>Dec  6 10:00:00 vpn1 vpn: "), goldenLines(t)["Aips_Event"]...)
	for name, line := range map[string][]byte{"xtg": goldenLines(t)["traffic_allow"], "9999": xtgLine(t, "9999"), "leef": leef,
		"unknown": xtgLine(t, "7777")} {
		if n := testing.AllocsPerRun(200, func() { _ = sel.Select(line) }); n != 0 {
			t.Errorf("%s: Select 할당 %.1f", name, n)
		}
		p := parse.New(cat, 1<<20)
		src := &parse.Source{Selector: sel, RecvTimeUS: 7}
		dst, _ := p.AppendRecord(nil, line, src)
		if n := testing.AllocsPerRun(200, func() { dst, _ = p.AppendRecord(dst[:0], line, src) }); n != 0 {
			t.Errorf("%s: 파싱 할당 %.1f", name, n)
		}
	}
}

// cachingResolver는 confsync resolver와 같은 규칙(목록 ID 순서열 → 고르기 표 하나)의 시험용 resolver다 — confsync는 이 패키지를
// 가져오므로 여기서 confsync를 부를 수 없다.
type cachingResolver struct {
	cat   *catalog.Catalog
	cache map[string]*catalog.Selector
	built int
}

func (r *cachingResolver) parser(id string) *catalog.Parser {
	if p := r.cat.ParserByID(id); p != nil {
		return p
	}
	return r.cat.ParserByID(id + "-p")
}

func (r *cachingResolver) LogType(id string) (*catalog.Parser, bool) {
	p := r.parser(id)
	return p, p != nil
}

func (r *cachingResolver) DefaultLogType(uint32) (string, *catalog.Parser) { return "", nil }

func (r *cachingResolver) Selector(ids []string) (*catalog.Selector, error) {
	key := strings.Join(ids, "\x00")
	if s, ok := r.cache[key]; ok {
		return s, nil
	}
	list := make([]catalog.ListEntry, 0, len(ids))
	for _, id := range ids {
		list = append(list, catalog.ListEntry{LogTypeID: id, Parser: r.parser(id)})
	}
	s, err := catalog.NewSelector(list)
	if err == nil {
		r.cache[key] = s
		r.built++
	}
	return s, err
}

// TestBuildTenThousandDevicesHundredLists: 장비 1만 대, 서로 다른 유효 목록 100개(목록마다 xtg + 종류 하나 더한 사용자 유형 —
// xtg 종류 표를 목록마다 복사하는 무거운 쪽)의 장비 표 + 고르기 표 만들기 시간과 메모리(§4.13 목표 100 ms 안). 수치는 -v로 본다.
func TestBuildTenThousandDevicesHundredLists(t *testing.T) {
	if testing.Short() {
		t.Skip("묶음 100개 컴파일")
	}
	const lists, devices = 100, devtable.MaxDevices
	var bundles []*Bundle
	for i := 0; i < lists; i++ {
		bundles = append(bundles, xtgKind(t, "k"+strconv.Itoa(i), strconv.Itoa(90000+i), 10+i))
	}
	cat := buildWith(t, bundles...)
	specs := make([]devtable.Spec, 0, devices)
	for i := 0; i < devices; i++ {
		ip := netip.AddrFrom4([4]byte{10, byte(i >> 16), byte(i >> 8), byte(i)})
		specs = append(specs, devtable.Spec{ID: uint64(i + 1), DeviceTypeCode: 1, SourceIPs: []string{ip.String()}, Enabled: true,
			ListGiven: true, LogTypeIDs: []string{"xtg-syslog-csv-v1", "k" + strconv.Itoa(i%lists)}})
	}
	var best time.Duration
	var res *cachingResolver
	for round := 0; round < 3; round++ {
		res = &cachingResolver{cat: cat, cache: map[string]*catalog.Selector{}}
		runtime.GC()
		start := time.Now()
		tab, probs := devtable.Build(specs, res)
		el := time.Since(start)
		if probs != nil || tab.Len() != devices {
			t.Fatalf("Build: %v", probs)
		}
		if round == 0 || el < best {
			best = el
		}
	}
	if res.built != lists {
		t.Fatalf("고르기 표 %d개, 기대 %d(같은 목록은 표 하나)", res.built, lists)
	}
	var before, after runtime.MemStats
	runtime.GC()
	runtime.ReadMemStats(&before)
	res = &cachingResolver{cat: cat, cache: map[string]*catalog.Selector{}}
	for i := 0; i < lists; i++ {
		if _, err := res.Selector([]string{"xtg-syslog-csv-v1", "k" + strconv.Itoa(i)}); err != nil {
			t.Fatal(err)
		}
	}
	runtime.GC()
	runtime.ReadMemStats(&after)
	t.Logf("장비 %d대·목록 %d개: 장비 표 + 고르기 표 %v(3회 중 최소), 고르기 표 %d개가 쥔 힙 %.1f KiB",
		devices, lists, best, res.built, float64(after.HeapAlloc-before.HeapAlloc)/1024)
	if best > 100*time.Millisecond {
		t.Errorf("만들기 %v가 목표 100 ms를 넘는다", best)
	}
	runtime.KeepAlive(res)
}
