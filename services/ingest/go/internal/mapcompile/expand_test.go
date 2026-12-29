package mapcompile

import (
	"errors"
	"testing"

	journalv1alpha1 "github.com/life-coding/clips/journal/go/gen/journalv1alpha1"
	"github.com/life-coding/clips/schema/gen/go/generated/schemagen"
	"github.com/life-coding/clips/services/ingest/go/internal/parse"
	"google.golang.org/protobuf/proto"
)

// 사용자 등록 매핑의 펼치기 (spec/journal/expand.md §2·§5, 작업 D5). 등록 묶음도 생성기와 같은 검사 E1~E8과 상한을
// 지나야 한다 — 레코드 수는 콘텐츠가 정하므로 그 콘텐츠가 관리자 입력일 때 상한이 증폭을 묶는다.

// metricsFixture는 acme 장비의 송신·수신 바이트 칸을 metrics 카운터로 펴는 묶음이다(sent → tx, rcvd → rx).
func metricsFixture(t testing.TB) *fixture {
	f := newFixture(t)
	f.mapping["category"] = "metrics"
	f.mapping["ocsf"] = map[string]any{"class_uid": 5999, "activity_id": 1}
	f.mapping["common"] = []any{
		map[string]any{"target": "event_time", "transform": "time", "from": "time", "format": "epoch_s"},
		map[string]any{"target": "src_ip", "transform": "copy", "from": "src"},
		map[string]any{"target": "rule", "transform": "copy", "from": "policy_name"},
	}
	f.mapping["category_fields"] = []any{
		map[string]any{"target": "summary", "transform": "const", "value": false, "reason": "합계 행 칸이 없다"},
	}
	f.mapping["expand"] = map[string]any{
		"$comment":   "송신·수신 바이트",
		"dimensions": []any{"outcome", "proto"},
		"values":     []any{"bytes"},
		"rows": []any{
			map[string]any{"set": map[string]any{"outcome": "tx", "proto": 6}, "from": map[string]any{"bytes": "sent"}},
			map[string]any{"set": map[string]any{"outcome": "rx", "proto": 6}, "from": map[string]any{"bytes": "rcvd"}},
		},
	}
	return f
}

func expandOf(f *fixture) map[string]any { return f.mapping["expand"].(map[string]any) }

func rowsOf(f *fixture) []any { return expandOf(f)["rows"].([]any) }

// TestUserBundleExpand는 등록 묶음의 펼치기가 적용 뒤 레코드 N개를 내는지 본다(칸 표·펼치기 표가 생성물과 같은 규칙).
func TestUserBundleExpand(t *testing.T) {
	ap, _ := newApplier(t)
	cat, err := ap.Apply(testRef(t).SchemaVersion+1, []*Bundle{metricsFixture(t).bundle(t)})
	if err != nil {
		t.Fatal(err)
	}
	pd := cat.ParserByID(acmeParserID)
	p := parse.New(cat, 1<<20)
	buf, out := p.AppendRecord(nil, []byte(acmeLine), &parse.Source{Selector: selectorOf(t, pd), RecvTimeUS: 7, DeviceType: pd.DeviceTypeCodes[0]})
	if out.Failed || out.Records != 2 {
		t.Fatalf("결과 %+v, 레코드 2개를 기대", out)
	}
	if mod := out.Module; mod.Expand == nil || !mod.Columns[mustCol(t, mod.ColumnIndex, "sent")].Mapped {
		t.Fatal("펼치기 칸이 매핑된 칸이어야 한다(장비 고유 필드로 다시 담지 않는다)")
	}
	want := []struct {
		outcome string
		bytes   int64
	}{{"tx", 1200}, {"rx", 3400}}
	from := 0
	for k, end := range p.RecordEnds() {
		var r journalv1alpha1.JournalRecord
		if err := proto.Unmarshal(buf[from:end], &r); err != nil {
			t.Fatal(err)
		}
		from = end
		f := fieldsByID(&r)
		if r.GetExpandIndex() != uint32(k) || r.GetExpandCount() != 2 || (len(r.GetRaw()) > 0) != (k == 0) {
			t.Errorf("[%d] %d/%d 원문 %d바이트", k, r.GetExpandIndex(), r.GetExpandCount(), len(r.GetRaw()))
		}
		if f[uint32(schemagen.FieldMetricsOutcome)].GetStr() != want[k].outcome || f[uint32(schemagen.FieldBytes)].GetI64() != want[k].bytes ||
			f[uint32(schemagen.FieldProto)].GetI64() != 6 || f[uint32(schemagen.FieldMetricsSummary)] == nil {
			t.Errorf("[%d] 필드 %v", k, f)
		}
	}
}

func mustCol(t testing.TB, lookup func(string) (int, bool), name string) int {
	t.Helper()
	i, ok := lookup(name)
	if !ok {
		t.Fatalf("칸 %s가 없다", name)
	}
	return i
}

// TestUserBundleExpandRejects는 펼치기 검사 E1~E8과 상한을 등록 묶음에서도 거는지 본다. 거절하면 앞 표를 그대로 둔다.
func TestUserBundleExpandRejects(t *testing.T) {
	row := func(outcome string, proto any, col string) map[string]any {
		return map[string]any{"set": map[string]any{"outcome": outcome, "proto": proto}, "from": map[string]any{"bytes": col}}
	}
	cases := []struct {
		name   string
		mutate func(f *fixture)
		want   string
	}{
		{"줄 수 상한(65)", func(f *fixture) {
			rows := []any{}
			for i := 0; i <= schemagen.ExpandMaxRows; i++ {
				rows = append(rows, row("tx", i, "sent"))
			}
			expandOf(f)["rows"] = rows
		}, "E7"},
		{"차원 수 상한", func(f *fixture) {
			expandOf(f)["dimensions"] = []any{"outcome", "proto", "stat_zone", "stat_direction", "interface_name"}
		}, "E7"},
		{"줄이 없다", func(f *fixture) { expandOf(f)["rows"] = []any{} }, "E7"},
		{"모르는 키", func(f *fixture) { expandOf(f)["row"] = []any{} }, "모르는 키"},
		{"줄의 모르는 키", func(f *fixture) { rowsOf(f)[0].(map[string]any)["sets"] = 1 }, "모르는 키"},
		{"없는 필드", func(f *fixture) { expandOf(f)["dimensions"] = []any{"outcome", "acme_dir"} }, "E1"},
		{"헤더 칸", func(f *fixture) { expandOf(f)["dimensions"] = []any{"outcome", "event_time"} }, "E1"},
		{"category", func(f *fixture) { expandOf(f)["dimensions"] = []any{"outcome", "category"} }, "E1"},
		{"다른 카테고리의 필드", func(f *fixture) { expandOf(f)["values"] = []any{"rx_bytes"} }, "E1"},
		{"값이 수 타입이 아님", func(f *fixture) {
			expandOf(f)["values"] = []any{"stat_zone"}
			for _, r := range rowsOf(f) {
				r.(map[string]any)["from"] = map[string]any{"stat_zone": "sent"}
			}
		}, "E3"},
		{"common도 채우는 차원", func(f *fixture) {
			f.mapping["common"] = append(f.mapping["common"].([]any), map[string]any{"target": "proto", "transform": "dict", "from": "proto", "table": "proto_labels"})
		}, "E2"},
		{"set 키가 dimensions와 다름", func(f *fixture) {
			rowsOf(f)[0].(map[string]any)["set"] = map[string]any{"outcome": "tx"}
		}, "E4"},
		{"정수 차원에 문자열", func(f *fixture) { rowsOf(f)[0] = row("tx", "6", "sent") }, "E4"},
		{"정수 차원에 소수", func(f *fixture) { rowsOf(f)[0] = row("tx", 6.5, "sent") }, "E4"},
		{"int32 범위 밖", func(f *fixture) { rowsOf(f)[0] = row("tx", int64(1)<<40, "sent") }, "E4"},
		{"닫힌 목록 밖", func(f *fixture) { rowsOf(f)[0] = row("passed", 6, "sent") }, "E4"},
		{"원천에 없는 칸", func(f *fixture) { rowsOf(f)[0] = row("tx", 6, "sent_bytes") }, "E5"},
		{"한 칸을 두 줄이 읽음", func(f *fixture) { rowsOf(f)[1] = row("rx", 6, "sent") }, "E5"},
		{"common도 읽는 칸", func(f *fixture) {
			f.mapping["common"] = append(f.mapping["common"].([]any), map[string]any{"target": "pkts", "transform": "copy", "from": "sent"})
		}, "E5"},
		{"같은 set 조합", func(f *fixture) { rowsOf(f)[1] = row("tx", 6, "rcvd") }, "E6"},
		{"metrics인데 summary 없음", func(f *fixture) { f.mapping["category_fields"] = []any{} }, "E8"},
		{"bool const 값이 true/false가 아님", func(f *fixture) {
			f.mapping["category_fields"].([]any)[0].(map[string]any)["value"] = "no"
		}, "true/false"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			ap, active := newApplier(t)
			before := active.Load()
			f := metricsFixture(t)
			tc.mutate(f)
			_, err := ap.Apply(testRef(t).SchemaVersion+1, []*Bundle{f.bundle(t)})
			var ce *Error
			if !errors.As(err, &ce) {
				t.Fatalf("거절되지 않았다(또는 이유 목록이 아니다): %v", err)
			}
			if !anyContains(ce.Problems, tc.want) {
				t.Fatalf("이유에 %q가 없다: %v", tc.want, ce.Problems)
			}
			if active.Load() != before {
				t.Fatal("거절했는데 활성 표가 바뀌었다")
			}
		})
	}
}

// TestCaseInsensitiveDictKeys는 대소문자 무시 사전의 키가 대문자가 아니면 거절하는지 본다. 엔진은 입력을 대문자로 올려
// 찾으므로 소문자가 섞인 키는 어떤 줄과도 맞지 않는다(A12 aips_pkt_dir 'Inbound' 버그).
func TestCaseInsensitiveDictKeys(t *testing.T) {
	ap, _ := newApplier(t)
	f := newFixture(t)
	tbl := f.dict["tables"].(map[string]any)["acme_action"].(map[string]any)
	tbl["case_insensitive"] = true
	tbl["values"].(map[string]any)["Accept"] = "allow"
	_, err := ap.Apply(testRef(t).SchemaVersion+1, []*Bundle{f.bundle(t)})
	var ce *Error
	if !errors.As(err, &ce) || !anyContains(ce.Problems, "대문자") {
		t.Fatalf("소문자가 섞인 키를 거절하지 않았다: %v", err)
	}
}
