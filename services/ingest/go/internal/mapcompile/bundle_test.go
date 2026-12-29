package mapcompile

import (
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"

	journalv1alpha1 "github.com/life-coding/clips/journal/go/gen/journalv1alpha1"
	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
	"github.com/life-coding/clips/services/ingest/go/internal/catalog"
	"github.com/life-coding/clips/services/ingest/go/internal/parse"
	"google.golang.org/protobuf/proto"
)

const (
	acmeModuleID  = UserIDFrom + 1
	acmeBlock     = UserIDFrom
	acmeParserID  = "acme-kv-v1"
	acmeModuleKey = "acme_traffic"
)

// acmeLine은 테스트 장비의 줄이다(RFC 3164 봉투 + kv). 값은 log-schema.json의 example에서 만들었다.
const acmeLine = `<134>Dec  6 10:00:00 fw1 acme: type=traffic time=1733650061 act=accept src=192.0.2.10 spt=51515 ` +
	`dst=198.51.100.20 dpt=443 proto=tcp policy_name="allow web" sent=1200 rcvd=3400 zone=dmz severity=3`

// fixture는 등록 묶음의 문서를 고칠 수 있게 풀어 둔 것이다. 거절 테스트가 한 곳씩 바꾼다.
type fixture struct {
	parser, logSchema, mapping, dict map[string]any
	// ledgerType은 대장 entries에 적을 칸 타입이다(server 대장이 발급할 때 적는 값).
	blocks      map[string]any
	extraFields []map[string]any
	moduleIDs   []map[string]any
	skipLedger  map[string]bool
	idOverride  map[string]int64
	typeFor     map[string]string
}

func loadJSON(t testing.TB, name string) map[string]any {
	t.Helper()
	raw, err := os.ReadFile(filepath.Join("testdata", "acme", name))
	if err != nil {
		t.Fatal(err)
	}
	var v map[string]any
	if err := json.Unmarshal(raw, &v); err != nil {
		t.Fatal(err)
	}
	return v
}

func newFixture(t testing.TB) *fixture {
	return &fixture{
		parser: loadJSON(t, "parser.json"), logSchema: loadJSON(t, "log-schema.json"),
		mapping: loadJSON(t, "mapping.json"), dict: loadJSON(t, "dictionary.json"),
		blocks:     map[string]any{acmeModuleKey: acmeBlock},
		moduleIDs:  []map[string]any{{"module_id": acmeModuleID, "module": acmeModuleKey, "source_log_id": "traffic"}},
		skipLedger: map[string]bool{}, idOverride: map[string]int64{},
		typeFor: map[string]string{"string": "string", "long": "int64", "int": "int32", "ip": "ip"},
	}
}

func (f *fixture) fields() []any {
	return f.logSchema[acmeModuleKey].(map[string]any)["fields"].([]any)
}

// bundle은 묶음을 만든다. 번호 대장은 server 대장이 하듯 칸 순서대로 블록 안에서 발급한다(원래 이름 i, raw 500+i).
func (f *fixture) bundle(t testing.TB) *Bundle {
	t.Helper()
	var entries []map[string]any
	for mod, base := range f.blocks {
		def, ok := f.logSchema[mod].(map[string]any)
		if !ok {
			continue
		}
		for i, raw := range def["fields"].([]any) {
			fld := raw.(map[string]any)
			name := fld["fieldName"].(string)
			for _, k := range []struct {
				key  string
				id   int64
				typ  string
				name string
			}{
				{mod + "." + name, toInt(base) + int64(i), f.typeFor[fld["type"].(string)], name},
				{mod + ".raw." + name, toInt(base) + 500 + int64(i), "string", "raw." + name},
			} {
				if f.skipLedger[k.key] {
					continue
				}
				id := k.id
				if o, ok := f.idOverride[k.key]; ok {
					id = o
				}
				entries = append(entries, map[string]any{"field_id": id, "key": k.key, "layer": "device:" + mod, "type": k.typ})
			}
		}
	}
	entries = append(entries, f.extraFields...)
	return &Bundle{
		Name:         "acme",
		Parser:       mustJSON(t, f.parser),
		LogSchema:    mustJSON(t, f.logSchema),
		Mappings:     []json.RawMessage{mustJSON(t, f.mapping)},
		Dictionaries: []json.RawMessage{mustJSON(t, f.dict)},
		FieldIDs:     mustJSON(t, map[string]any{"module_device_blocks": f.blocks, "entries": entries}),
		ModuleIDs:    mustJSON(t, map[string]any{"modules": f.moduleIDs}),
	}
}

func toInt(v any) int64 {
	switch n := v.(type) {
	case int:
		return int64(n)
	case uint32:
		return int64(n)
	case int64:
		return n
	case float64:
		return int64(n)
	}
	panic(fmt.Sprintf("정수가 아니다: %T", v))
}

func mustJSON(t testing.TB, v any) json.RawMessage {
	t.Helper()
	raw, err := json.Marshal(v)
	if err != nil {
		t.Fatal(err)
	}
	return raw
}

func newApplier(t testing.TB) (*Applier, *catalog.Active) {
	t.Helper()
	base := catalog.Generated()
	cat, err := catalog.BuildFrom(base)
	if err != nil {
		t.Fatal(err)
	}
	active := catalog.NewActive(cat)
	return NewApplier(testRef(t), base, active), active
}

// parseOne은 줄 하나를 표로 처리해 레코드를 풀어 돌려준다.
func parseOne(t testing.TB, cat *catalog.Catalog, parserID, line string) (*journalv1alpha1.JournalRecord, parse.Outcome) {
	t.Helper()
	pd := cat.ParserByID(parserID)
	if pd == nil {
		t.Fatalf("파서 %s가 표에 없다", parserID)
	}
	p := parse.New(cat, 1<<20)
	buf, out := p.AppendRecord(nil, []byte(line), &parse.Source{Selector: selectorOf(t, pd), RecvTimeUS: 7, DeviceType: pd.DeviceTypeCodes[0]})
	if ends := p.RecordEnds(); len(ends) > 1 {
		buf = buf[:ends[0]] // 펼친 줄은 머리 레코드만 본다(원문·장비 고유 필드를 가진 레코드)
	}
	var rec journalv1alpha1.JournalRecord
	if err := proto.Unmarshal(buf, &rec); err != nil {
		t.Fatalf("레코드를 읽지 못한다: %v", err)
	}
	return &rec, out
}

func fieldsByID(rec *journalv1alpha1.JournalRecord) map[uint32]*journalv1alpha1.Field {
	out := map[uint32]*journalv1alpha1.Field{}
	for _, f := range rec.GetFields() {
		out[f.GetFieldId()] = f
	}
	return out
}

// TestUserBundleApplies는 사용자 등록 묶음(kv 형식, 사용자 범위 번호)을 적용하면 재빌드 없이 그 로그가 공통·카테고리·
// 분류·장비 고유 필드로 정규화되는 것을 본다.
func TestUserBundleApplies(t *testing.T) {
	ap, active := newApplier(t)
	rev := testRef(t).SchemaVersion + 1
	cat, err := ap.Apply(rev, []*Bundle{newFixture(t).bundle(t)})
	if err != nil {
		t.Fatalf("Apply: %v", err)
	}
	if active.Load() != cat {
		t.Fatal("적용한 표가 활성 표가 아니다")
	}
	rec, out := parseOne(t, cat, acmeParserID, acmeLine)
	if out.Failed || out.Flags != 0 {
		t.Fatalf("처리 결과 %+v", out)
	}
	if rec.GetModuleId() != acmeModuleID || rec.GetSchemaVersion() != rev || rec.GetEventTimeUs() != 1733650061_000000 {
		t.Fatalf("헤더: module_id %d, schema_version %d, event_time %d", rec.GetModuleId(), rec.GetSchemaVersion(), rec.GetEventTimeUs())
	}
	f := fieldsByID(rec)
	str := func(id schemagen.FieldID) string { return f[uint32(id)].GetStr() }
	i64 := func(id schemagen.FieldID) int64 { return f[uint32(id)].GetI64() }
	checks := []struct {
		name      string
		got, want any
	}{
		{"category", str(schemagen.FieldCategory), "traffic"},
		{"action(사전, 대소문자 무시)", str(schemagen.FieldAction), "allow"},
		{"src_port", i64(schemagen.FieldSrcPort), int64(51515)},
		{"dst_port", i64(schemagen.FieldDstPort), int64(443)},
		{"proto(콘텐츠 팩 사전)", i64(schemagen.FieldProto), int64(6)},
		{"rule", str(schemagen.FieldRule), "allow web"},
		{"bytes(sum)", i64(schemagen.FieldBytes), int64(4600)},
		{"class_uid", i64(schemagen.FieldClassUid), int64(4001)},
		{"category_uid", i64(schemagen.FieldCategoryUid), int64(4)},
		{"activity_id", i64(schemagen.FieldActivityID), int64(6)},
		{"type_uid", i64(schemagen.FieldTypeUid), int64(400106)},
		{"action_id(파생 사전)", i64(schemagen.FieldActionID), int64(1)},
		{"disposition_id(파생 사전)", i64(schemagen.FieldDispositionID), int64(1)},
		{"policy", str(schemagen.FieldTrafficPolicy), "allow web"},
		{"tx_bytes", i64(schemagen.FieldTrafficTxBytes), int64(1200)},
		{"장비 고유 zone", f[acmeBlock+11].GetStr(), "dmz"},
		{"장비 고유 severity(dev.severity)", f[acmeBlock+12].GetI64(), int64(3)},
	}
	for _, c := range checks {
		if c.got != c.want {
			t.Errorf("%s = %v, 기대 %v", c.name, c.got, c.want)
		}
	}
	if _, dup := f[acmeBlock+3]; dup {
		t.Error("매핑한 칸(src)이 장비 고유 필드로도 담겼다")
	}
	mod := moduleIn(t, cat, acmeModuleKey)
	if mod.Columns[12].QueryName != "dev.severity" {
		t.Errorf("공통 필드 이름과 겹치는 칸의 질의 이름 = %s, 기대 dev.severity", mod.Columns[12].QueryName)
	}

	// 사전에 없는 코드는 값을 버리지 않는다: raw.act로 보존하고 PARTIAL(transforms.json keep_raw).
	rec, out = parseOne(t, cat, acmeParserID, strings.Replace(acmeLine, "act=accept", "act=weird", 1))
	if out.Flags&parse.FlagParsePartial == 0 || fieldsByID(rec)[acmeBlock+500+2].GetStr() != "weird" {
		t.Errorf("사전에 없는 코드: flags %x, raw.act %q", out.Flags, fieldsByID(rec)[acmeBlock+500+2].GetStr())
	}
}

// TestUserBundleKeepsContentModules는 적용 뒤에도 콘텐츠 팩 모듈이 같은 레코드를 내는지 본다(schema_version만 다르다).
func TestUserBundleKeepsContentModules(t *testing.T) {
	ap, _ := newApplier(t)
	gen := generatedCatalog(t)
	cat, err := ap.Apply(testRef(t).SchemaVersion+1, []*Bundle{newFixture(t).bundle(t)})
	if err != nil {
		t.Fatal(err)
	}
	for key, line := range goldenLines(t) {
		mod := moduleIn(t, gen, key)
		before, _ := parseOne(t, gen, mod.Parser.ID, string(line))
		after, _ := parseOne(t, cat, mod.Parser.ID, string(line))
		if after.GetSchemaVersion() != cat.SchemaVersion {
			t.Errorf("%s: schema_version %d, 기대 %d", key, after.GetSchemaVersion(), cat.SchemaVersion)
		}
		after.SchemaVersion = before.SchemaVersion
		if !proto.Equal(before, after) {
			t.Errorf("%s: 적용 뒤 콘텐츠 팩 모듈의 레코드가 달라졌다", key)
		}
	}
}

// TestRejects는 거절 사례마다 이유와 함께 거절하고 앞 표를 그대로 두는지 본다(D3 완료 기준).
func TestRejects(t *testing.T) {
	long := strings.Repeat("a", MaxNameBytes+1)
	cases := []struct {
		name   string
		mutate func(f *fixture)
		want   string
	}{
		{"새 공통 필드 대상", func(f *fixture) {
			f.mapping["common"] = append(f.mapping["common"].([]any), map[string]any{"target": "acme_score", "transform": "copy", "from": "zone"})
		}, "새 공통·카테고리 필드는 등록으로 만들 수 없다"},
		{"새 카테고리 필드 대상", func(f *fixture) {
			f.mapping["category_fields"] = append(f.mapping["category_fields"].([]any), map[string]any{"target": "zone", "transform": "copy", "from": "zone"})
		}, "새 공통·카테고리 필드는 등록으로 만들 수 없다"},
		{"새 카테고리", func(f *fixture) { f.mapping["category"] = "acme" }, "새 카테고리는 등록으로 만들 수 없다"},
		{"분류 필드를 common에 직접", func(f *fixture) {
			f.mapping["common"] = append(f.mapping["common"].([]any), map[string]any{"target": "type_uid", "transform": "const", "value": 1, "reason": "x"})
		}, "ocsf 블록에 쓴다"},
		{"module_id가 10억 미만", func(f *fixture) { f.moduleIDs[0]["module_id"] = 2101 }, "사용자 범위"},
		{"field_id 블록이 빌드 대장 범위", func(f *fixture) { f.blocks[acmeModuleKey] = 100000 }, "블록 시작"},
		{"field_id가 블록 밖", func(f *fixture) { f.idOverride[acmeModuleKey+".zone"] = int64(acmeBlock) + 1500 }, "블록"},
		{"field_id가 대장에 없음", func(f *fixture) { f.skipLedger[acmeModuleKey+".raw.zone"] = true }, "대장에 키"},
		{"대장 타입과 칸 타입이 다름", func(f *fixture) { f.typeFor["int"] = "string" }, "타입을 바꾸지 않는다"},
		{"모듈 키가 콘텐츠 팩과 겹침", func(f *fixture) {
			f.logSchema["traffic_allow"] = f.logSchema[acmeModuleKey]
			delete(f.logSchema, acmeModuleKey)
			f.mapping["module"] = "traffic_allow"
			f.blocks = map[string]any{"traffic_allow": acmeBlock}
			f.moduleIDs[0]["module"] = "traffic_allow"
		}, "콘텐츠 팩 모듈 키와 겹친다"},
		{"스냅샷에 없는 class_uid", func(f *fixture) { f.mapping["ocsf"] = map[string]any{"class_uid": 4999, "activity_id": 6} }, "스냅샷에도 자체 확장에도 없다"},
		{"폐기 클래스", func(f *fixture) { f.mapping["ocsf"] = map[string]any{"class_uid": 2001, "activity_id": 1} }, "폐기된 클래스"},
		{"카테고리가 허락하지 않는 클래스", func(f *fixture) { f.mapping["ocsf"] = map[string]any{"class_uid": 2004, "activity_id": 1} }, "ocsf_classes에 없다"},
		{"활동이 클래스 enum 밖", func(f *fixture) { f.mapping["ocsf"] = map[string]any{"class_uid": 4001, "activity_id": 77} }, "enum에 없다"},
		{"닫힌 목록 밖의 action", func(f *fixture) {
			f.dict["tables"].(map[string]any)["acme_action"].(map[string]any)["values"].(map[string]any)["ACCEPT"] = "maybe"
		}, "닫힌 목록에 없다"},
		{"모르는 변환", func(f *fixture) {
			f.mapping["common"].([]any)[2].(map[string]any)["transform"] = "regex"
		}, "copy·const·dict·time·sum이 아니다"},
		{"남은 장비 칸이 별칭과 겹침", func(f *fixture) {
			f.fields()[11].(map[string]any)["fieldName"] = "app_name"
		}, "별칭"},
		{"질의 이름 충돌(dev.)", func(f *fixture) {
			f.logSchema[acmeModuleKey].(map[string]any)["fields"] = append(f.fields(),
				map[string]any{"section": "body", "fieldName": "dev.severity", "type": "string"})
		}, "질의 이름"},
		{"칸 이름 중복", func(f *fixture) {
			f.logSchema[acmeModuleKey].(map[string]any)["fields"] = append(f.fields(),
				map[string]any{"section": "body", "fieldName": "zone", "type": "string"})
		}, "유일"},
		{"칸 이름 길이 상한", func(f *fixture) { f.fields()[11].(map[string]any)["fieldName"] = long }, "바이트"},
		{"칸 수 상한", func(f *fixture) {
			fs := f.fields()
			for i := 0; len(fs) <= MaxColumnsPerModule; i++ {
				fs = append(fs, map[string]any{"fieldName": fmt.Sprintf("c%d", i), "type": "string"})
			}
			f.logSchema[acmeModuleKey].(map[string]any)["fields"] = fs
		}, "칸 수"},
		{"사전 크기 상한", func(f *fixture) {
			vals := map[string]any{}
			for i := 0; i <= MaxDictEntries; i++ {
				vals[fmt.Sprint(i)] = "allow"
			}
			f.dict["tables"].(map[string]any)["acme_action"].(map[string]any)["values"] = vals
		}, "사전 항목"},
		{"파서 max_fields 상한", func(f *fixture) {
			f.parser["limits"].(map[string]any)["max_fields"] = maxParserFields + 1
		}, "limits"},
		{"파서 id 모양", func(f *fixture) { f.parser["id"] = "../etc"; f.mapping["parser"] = "../etc" }, "파서 id"},
		{"구분자가 1바이트가 아님", func(f *fixture) { f.parser["body"].(map[string]any)["kv_separator"] = "=>" }, "1바이트"},
		{"사전 이름이 콘텐츠 팩과 겹침", func(f *fixture) {
			f.dict["tables"] = map[string]any{"proto_labels": map[string]any{"key_type": "string", "values": map[string]any{"X": "allow"}}}
		}, "겹친다"},
		{"파서 id가 콘텐츠 팩과 겹침", func(f *fixture) {
			f.parser["id"] = "dpx-csv-v3"
			f.mapping["parser"] = "dpx-csv-v3"
		}, "이미 있다"},
		{"선택 키가 콘텐츠 팩 파서와 겹침", func(f *fixture) {
			f.parser["select"].(map[string]any)["format_version"] = "1"
		}, "선택 키"},
		{"없는 장비 종류", func(f *fixture) { f.parser["select"].(map[string]any)["device_types"] = []any{"TOASTER"} }, "device_types"},
		// 형식 묶음(S16·D6): 정의 하나 안의 규칙은 읽을 때, 묶음끼리의 규칙은 표 조립(catalog)에서 거절한다.
		{"형식 묶음에 order 없음", func(f *fixture) { f.selectShape(map[string]any{"group": "acme"}) }, "group과 order"},
		{"형식 묶음 when이 starts_with·contains 둘 다", func(f *fixture) {
			f.selectShape(map[string]any{"group": "acme", "order": 1,
				"when": []any{map[string]any{"starts_with": "<", "contains": "x", "within": 8}}})
		}, "starts_with 하나"},
		{"형식 묶음 when이 빈 목록", func(f *fixture) {
			f.selectShape(map[string]any{"group": "acme", "order": 1, "when": []any{}})
		}, "1개 이상"},
		{"형식 묶음에 정의 하나뿐", func(f *fixture) { f.selectShape(map[string]any{"group": "acme", "order": 1}) }, "형식 묶음 acme"},
		{"형식 묶음 비교 바이트 상한", func(f *fixture) {
			f.selectShape(map[string]any{"group": "acme", "order": 1,
				"when": []any{map[string]any{"starts_with": strings.Repeat("a", 33)}}})
		}, "비교 바이트"},
		{"장비 종류가 다른 콘텐츠 묶음에 들어감", func(f *fixture) {
			f.selectShape(map[string]any{"group": "mds", "order": 5, "when": []any{map[string]any{"starts_with": "<134>"}}})
		}, "장비 종류"},
		{"콘텐츠 묶음에 두 번째 기본", func(f *fixture) {
			sel := f.parser["select"].(map[string]any)
			sel["device_types"], sel["format_version"] = []any{"ATP"}, "3"
			f.selectShape(map[string]any{"group": "mds", "order": 5})
		}, "기본 정의"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			ap, active := newApplier(t)
			before := active.Load()
			f := newFixture(t)
			tc.mutate(f)
			_, err := ap.Apply(testRef(t).SchemaVersion+1, []*Bundle{f.bundle(t)})
			var ce *Error
			if !errors.As(err, &ce) {
				t.Fatalf("거절되지 않았다(또는 이유 목록이 아니다): %v", err)
			}
			if !strings.Contains(err.Error(), tc.want) && !anyContains(ce.Problems, tc.want) {
				t.Fatalf("이유에 %q가 없다: %v", tc.want, ce.Problems)
			}
			if active.Load() != before || ap.Revision() != before.SchemaVersion {
				t.Fatal("거절했는데 활성 표나 리비전이 바뀌었다")
			}
		})
	}
}

// selectShape는 파서 정의의 select.shape를 바꾼다.
func (f *fixture) selectShape(shape map[string]any) {
	f.parser["select"].(map[string]any)["shape"] = shape
}

// TestUserParserJoinsContentShapeGroup은 사용자 파서가 콘텐츠 팩의 형식 묶음(mds)에 조건 있는 정의로 들어가면, 같은 장비 종류·
// 포맷 버전이어도 선택 키 충돌이 아니고, 묶음이 줄마다 사용자 정의와 콘텐츠 정의를 고르는지 본다(S16 IC-R21).
func TestUserParserJoinsContentShapeGroup(t *testing.T) {
	ap, _ := newApplier(t)
	f := newFixture(t)
	sel := f.parser["select"].(map[string]any)
	sel["device_types"], sel["format_version"] = []any{"ATP"}, "3"
	f.selectShape(map[string]any{"group": "mds", "order": 5, "when": []any{map[string]any{"starts_with": "<134>"}}})
	cat, err := ap.Apply(testRef(t).SchemaVersion+1, []*Bundle{f.bundle(t)})
	if err != nil {
		t.Fatalf("Apply: %v", err)
	}
	// 장비의 로그 유형은 콘텐츠 정의(mds-csv-v3)를 가리킨다 — 묶음이 줄 머리로 고른다.
	for line, want := range map[string]string{acmeLine: acmeModuleKey, string(goldenLines(t)["1001"]): "1001",
		string(goldenLines(t)["vmCallback"]): "vmCallback"} {
		_, out := parseOne(t, cat, "mds-csv-v3", line)
		if out.Failed || out.Module == nil || out.Module.Key != want {
			t.Errorf("%.20q: %+v, 기대 모듈 %s", line, out, want)
		}
	}
}

func anyContains(ps []Problem, s string) bool {
	for _, p := range ps {
		if strings.Contains(p.Reason, s) || strings.Contains(p.Where, s) {
			return true
		}
	}
	return false
}

// TestDocumentSizeLimit은 문서 크기 상한을 읽기 전에 거절하는지 본다.
func TestDocumentSizeLimit(t *testing.T) {
	b := newFixture(t).bundle(t)
	b.LogSchema = json.RawMessage(`{"x":"` + strings.Repeat("a", MaxDocumentBytes) + `"}`)
	_, err := testRef(t).CompileBundle(b)
	if err == nil || !strings.Contains(err.Error(), "상한") {
		t.Fatalf("큰 문서를 거절하지 않았다: %v", err)
	}
	b = newFixture(t).bundle(t)
	b.Dictionaries = []json.RawMessage{json.RawMessage(strings.Repeat(" ", MaxBundleBytes))}
	if _, err := testRef(t).CompileBundle(b); err == nil || !strings.Contains(err.Error(), "묶음 크기") {
		t.Fatalf("큰 묶음을 거절하지 않았다: %v", err)
	}
}

// TestCrossBundleConflicts는 묶음끼리 번호가 겹치면 적용 전체를 거절하는지 본다.
func TestCrossBundleConflicts(t *testing.T) {
	ap, active := newApplier(t)
	before := active.Load()
	a := newFixture(t)
	b := newFixture(t)
	b.parser["id"] = "acme-kv-v2"
	b.parser["select"].(map[string]any)["format_version"] = "acme-2"
	b.mapping["parser"] = "acme-kv-v2"
	b.dict["tables"] = map[string]any{"acme_action2": b.dict["tables"].(map[string]any)["acme_action"]}
	b.mapping["common"].([]any)[1].(map[string]any)["table"] = "acme_action2"
	// 모듈 키와 module_id는 다르지만 field_id 블록이 같다.
	b.logSchema = map[string]any{"acme_traffic2": a.logSchema[acmeModuleKey]}
	b.mapping["module"] = "acme_traffic2"
	b.blocks = map[string]any{"acme_traffic2": acmeBlock}
	b.moduleIDs = []map[string]any{{"module_id": acmeModuleID + 1, "module": "acme_traffic2"}}
	_, err := ap.Apply(testRef(t).SchemaVersion+1, []*Bundle{a.bundle(t), b.bundle(t)})
	if err == nil || !strings.Contains(err.Error(), "field_id") {
		t.Fatalf("겹치는 field_id를 거절하지 않았다: %v", err)
	}
	if active.Load() != before {
		t.Fatal("거절했는데 활성 표가 바뀌었다")
	}
	b.blocks = map[string]any{"acme_traffic2": acmeBlock + UserFieldBlockSize}
	if _, err := ap.Apply(testRef(t).SchemaVersion+1, []*Bundle{a.bundle(t), b.bundle(t)}); err != nil {
		t.Fatalf("겹치지 않는 두 묶음: %v", err)
	}
}

// TestCheckPath는 ocsf_path 검사가 빌드 시와 같은 규칙인지 본다(스냅샷에 없는 경로, 폐기 객체, 객체를 가리키는 잎).
func TestCheckPath(t *testing.T) {
	o := testRef(t).ocsf
	netAct, _ := o.usableClass(4001)
	secFinding := o.classes[2001] // 폐기 클래스. 경로 검사 범위로만 쓴다
	cases := []struct {
		path  string
		scope []*ocsfClass
		want  string
	}{
		{"src_endpoint.ip", []*ocsfClass{netAct}, ""},
		{"unmapped.acme_zone", []*ocsfClass{netAct}, ""},
		{"site_uid", []*ocsfClass{netAct}, ""}, // 자체 확장 속성
		{"src_endpoint.nope", []*ocsfClass{netAct}, "없다"},
		{"no_such_attr", []*ocsfClass{netAct}, "없다"},
		{"src_endpoint", []*ocsfClass{netAct}, "객체"},
		{"finding.uid", []*ocsfClass{secFinding}, "폐기된 객체"},
		{"Src_Endpoint.ip", []*ocsfClass{netAct}, "[a-z0-9_]+"},
		{"unmapped.a.b", []*ocsfClass{netAct}, "한 단계"},
	}
	for _, c := range cases {
		got := o.checkPath(c.path, c.scope)
		if (c.want == "") != (got == "") || !strings.Contains(got, c.want) {
			t.Errorf("checkPath(%s) = %q, 기대 %q", c.path, got, c.want)
		}
	}
}
