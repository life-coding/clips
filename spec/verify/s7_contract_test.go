package verify

// S7 계약 검사: IR 지표 min·max·avg, 펼치기(expand) 규칙, metrics 카테고리 필드.
// 문서(spec/ir/README.md §3.2, spec/journal/expand.md)와 기계가 읽는 파일이 서로 어긋나지 않는지 본다.

import (
	"encoding/json"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"testing"
)

// s7ExpandMaxRows는 줄 하나에서 나오는 레코드 수 상한이다(spec/journal/expand.md §5).
// 문서·transforms.json·record.proto 주석이 모두 이 값을 말해야 한다.
const s7ExpandMaxRows = 64

func readFileT(t *testing.T, path string) []byte {
	t.Helper()
	b, err := os.ReadFile(path)
	if err != nil {
		t.Fatalf("%s: 읽을 수 없다: %v", path, err)
	}
	return b
}

func schemaRoot() string { return filepath.Join(specRoot(), "..", "schema") }

// TestS7MetricOpsAppendOnly는 MetricOp가 v0 값 뒤에 min·max·avg를 **덧붙인** 것인지 본다.
// 같은 메이저 버전에서는 추가만 허용한다(spec/ir/README.md §9).
func TestS7MetricOpsAppendOnly(t *testing.T) {
	var common struct {
		Defs map[string]struct {
			Enum []string `json:"enum"`
			Cnst string   `json:"const"`
		} `json:"$defs"`
	}
	if err := json.Unmarshal(readFileT(t, filepath.Join(irDir(), "common.schema.json")), &common); err != nil {
		t.Fatal(err)
	}
	want := []string{"count", "distinct_count", "sum", "min", "max", "avg"}
	if got := common.Defs["MetricOp"].Enum; !reflect.DeepEqual(got, want) {
		t.Errorf("MetricOp = %v, want %v (v0 값 순서 유지 + 끝에 추가)", got, want)
	}
	if v := common.Defs["Version"].Cnst; v != "v0" {
		t.Errorf("Version = %q. 지표 추가는 같은 메이저 버전이다 — v0를 유지한다", v)
	}
}

// TestS7ExpandJournalFields는 record.proto에 펼치기 묶음 필드가 정한 번호로 있는지 본다.
func TestS7ExpandJournalFields(t *testing.T) {
	proto := string(readFileT(t, filepath.Join(specRoot(), "journal", "record.proto")))
	for _, line := range []string{"uint32 expand_index = 12;", "uint32 expand_count = 13;"} {
		if !strings.Contains(proto, line) {
			t.Errorf("record.proto에 %q가 없다(spec/journal/expand.md §7)", line)
		}
	}
}

// TestS7ExpandLimitsAgree는 펼치기 상한이 transforms.json과 문서에서 같은지 본다.
func TestS7ExpandLimitsAgree(t *testing.T) {
	var transforms struct {
		Transforms map[string]struct {
			Params []string       `json:"params"`
			Limits map[string]int `json:"limits"`
		} `json:"transforms"`
	}
	if err := json.Unmarshal(readFileT(t, filepath.Join(schemaRoot(), "model", "transforms.json")), &transforms); err != nil {
		t.Fatal(err)
	}
	expand, ok := transforms.Transforms["expand"]
	if !ok {
		t.Fatal("transforms.json에 expand가 없다")
	}
	if !reflect.DeepEqual(expand.Params, []string{"dimensions", "values", "rows"}) {
		t.Errorf("expand.params = %v", expand.Params)
	}
	wantLimits := map[string]int{"rows": s7ExpandMaxRows, "dimensions": 4, "values": 4}
	if !reflect.DeepEqual(expand.Limits, wantLimits) {
		t.Errorf("expand.limits = %v, want %v", expand.Limits, wantLimits)
	}
	doc := string(readFileT(t, filepath.Join(specRoot(), "journal", "expand.md")))
	if !strings.Contains(doc, "| 줄 하나에서 나오는 레코드 수 | **64**") {
		t.Errorf("expand.md §5의 상한이 %d가 아니다", s7ExpandMaxRows)
	}
	if !strings.Contains(doc, "`expand_count > 64`") {
		t.Errorf("expand.md §4.4 X2의 상한이 %d가 아니다", s7ExpandMaxRows)
	}
}

// TestS7MetricsFields는 metrics 카테고리에 카운터 필드가 **끝에** 붙었는지(field_id 할당 순서 유지),
// 타입이 계약대로인지 본다.
func TestS7MetricsFields(t *testing.T) {
	type field struct {
		Name string   `json:"name"`
		Type string   `json:"type"`
		Enum []string `json:"enum"`
	}
	var categories struct {
		Categories []struct {
			Name   string  `json:"name"`
			Fields []field `json:"fields"`
		} `json:"categories"`
	}
	if err := json.Unmarshal(readFileT(t, filepath.Join(schemaRoot(), "model", "categories.json")), &categories); err != nil {
		t.Fatal(err)
	}
	byCategory := map[string][]field{}
	for _, c := range categories.Categories {
		byCategory[c.Name] = c.Fields
	}
	want := []struct{ name, typ string }{
		// A6에서 정한 다섯 개. 순서를 바꾸면 field_id가 밀린다.
		{"cpu_usage", "double"}, {"memory_usage", "double"}, {"disk_usage", "double"},
		{"session_count", "int64"}, {"interface_name", "string"},
		// S7
		{"stat_zone", "string"}, {"stat_direction", "string"}, {"outcome", "string"},
		{"interval_ms", "int64"}, {"summary", "bool"},
		{"cpu_usage_max", "double"}, {"memory_usage_max", "double"}, {"disk_usage_max", "double"},
	}
	got := byCategory["metrics"]
	if len(got) < len(want) {
		t.Fatalf("metrics 필드 %d개, 적어도 %d개여야 한다", len(got), len(want))
	}
	for i, w := range want {
		if got[i].Name != w.name || got[i].Type != w.typ {
			t.Errorf("metrics[%d] = %s %s, want %s %s", i, got[i].Name, got[i].Type, w.name, w.typ)
		}
	}
	// 방향 라벨은 threat.direction과 같은 집합이다 — 위젯이 같은 라벨로 거른다.
	var threatDir, statDir []string
	for _, f := range byCategory["threat"] {
		if f.Name == "direction" {
			threatDir = f.Enum
		}
	}
	for _, f := range got {
		if f.Name == "stat_direction" {
			statDir = f.Enum
		}
	}
	if len(threatDir) == 0 || !reflect.DeepEqual(threatDir, statDir) {
		t.Errorf("stat_direction enum %v != threat.direction enum %v", statDir, threatDir)
	}
}
