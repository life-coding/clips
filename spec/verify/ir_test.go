package verify

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/santhosh-tekuri/jsonschema/v6"
)

// spec/ir의 스키마 파일. 루트 문서인 두 개(query, aggregation)만 예제 검증에 쓴다.
var irSchemaFiles = []string{
	"common.schema.json",
	"filter.schema.json",
	"query.schema.json",
	"aggregation.schema.json",
}

// 예제 디렉터리 -> 그 예제를 검증할 루트 스키마.
var irExampleDirs = map[string]string{
	"search": "query.schema.json",
	"stats":  "aggregation.schema.json",
	// S15 무늬 연산(ends_with·wildcard·regex) 예제 q24~q27 — 엔진(H·G)이 구현하면 search/·stats/로 옮긴다.
	"pending-search": "query.schema.json",
	"pending":        "aggregation.schema.json",
	// 엔진이 아직 실행하지 못하는 새 기능의 예제는 pending/(집계)·pending-search/(검색)에 두고 여기 항목을 더해
	// 스키마 검사만 받게 한다(구현 테스트는 stats/·search/만 읽는다). S7 예제는 H14가, S8 원천 attacks 예제는 H15가, S12 원천 entities 예제(q19)는 H18이, S13 예제(q20~q23)는 H19가 옮겼다.
}

// F4 완료 기준: IR 예제 8개 이상.
const minIRExamples = 8

func irDir() string { return filepath.Join(specRoot(), "ir") }

// loadJSON은 JSON 파일 하나를 JSON Schema 라이브러리가 쓰는 any로 읽는다.
func loadJSON(t *testing.T, path string) any {
	t.Helper()
	f, err := os.Open(path)
	if err != nil {
		t.Fatalf("%s: 열 수 없다: %v", path, err)
	}
	defer f.Close()
	doc, err := jsonschema.UnmarshalJSON(f)
	if err != nil {
		t.Fatalf("%s: JSON이 아니다: %v", path, err)
	}
	return doc
}

// newIRCompiler는 spec/ir의 스키마 네 개를 각자의 $id로 등록한 컴파일러를 만든다.
//
// $id 네임스페이스는 네트워크 주소처럼 보이지만 실제로 받아오지 않는다. 파일을 미리
// 등록하므로 $ref가 네트워크로 나가지 않는다(단위 테스트는 네트워크에 의존하지 않는다, AGENTS.md §6).
func newIRCompiler(t *testing.T) *jsonschema.Compiler {
	t.Helper()
	c := jsonschema.NewCompiler()
	// format을 단정으로 쓴다: date-time, ipv4, ipv6 (spec/ir/README.md §8).
	c.AssertFormat()
	c.AssertContent()

	for _, name := range irSchemaFiles {
		path := filepath.Join(irDir(), name)
		doc := loadJSON(t, path)

		obj, ok := doc.(map[string]any)
		if !ok {
			t.Fatalf("%s: 최상위가 객체가 아니다", name)
		}
		id, ok := obj["$id"].(string)
		if !ok || id == "" {
			t.Fatalf("%s: $id가 없다", name)
		}
		// $id의 마지막 조각과 파일 이름이 같아야 한다. 어긋나면 $ref가 조용히 엉킨다.
		if got := path2base(id); got != name {
			t.Errorf("%s: $id의 파일 이름이 다르다: %q", name, got)
		}
		if err := c.AddResource(id, doc); err != nil {
			t.Fatalf("%s: 등록 실패: %v", name, err)
		}
	}
	return c
}

func path2base(id string) string {
	if i := strings.LastIndex(id, "/"); i >= 0 {
		return id[i+1:]
	}
	return id
}

// schemaID는 스키마 파일 이름을 그 파일의 $id로 바꾼다.
func schemaID(t *testing.T, name string) string {
	t.Helper()
	obj := loadJSON(t, filepath.Join(irDir(), name)).(map[string]any)
	return obj["$id"].(string)
}

// TestIRSchemasCompile은 네 스키마 파일이 draft 2020-12로 컴파일되는지 본다.
// 컴파일 과정에서 메타스키마 검증과 $ref 해석이 함께 일어난다.
func TestIRSchemasCompile(t *testing.T) {
	c := newIRCompiler(t)
	for _, name := range irSchemaFiles {
		if _, err := c.Compile(schemaID(t, name)); err != nil {
			t.Errorf("%s: 컴파일 실패:\n%v", name, err)
		}
	}
}

// TestIRExamplesValidate는 spec/ir/examples/**의 모든 예제가 해당 루트 스키마를 통과하는지 본다.
// 이 테스트가 통과해야 다른 흐름(H, F, G, I, J)이 예제를 그대로 쓸 수 있다.
func TestIRExamplesValidate(t *testing.T) {
	c := newIRCompiler(t)
	total := 0

	for dir, schemaFile := range irExampleDirs {
		sch, err := c.Compile(schemaID(t, schemaFile))
		if err != nil {
			t.Fatalf("%s: 컴파일 실패: %v", schemaFile, err)
		}

		glob := filepath.Join(irDir(), "examples", dir, "*.json")
		paths, err := filepath.Glob(glob)
		if err != nil {
			t.Fatalf("%s: glob 실패: %v", glob, err)
		}
		if len(paths) == 0 {
			t.Errorf("%s: 예제가 없다", glob)
		}

		for _, path := range paths {
			rel, _ := filepath.Rel(specRoot(), path)
			t.Run(rel, func(t *testing.T) {
				inst := loadJSON(t, path)
				if err := sch.Validate(inst); err != nil {
					t.Errorf("%s를 통과하지 못한다:\n%v", schemaFile, err)
				}
			})
			total++
		}
	}

	if total < minIRExamples {
		t.Errorf("예제가 %d개다. F4 완료 기준은 %d개 이상", total, minIRExamples)
	}
}

// TestIRExamplesAreFormatted는 예제 JSON이 사람이 읽을 수 있게 들여쓰기되어 있는지 본다.
// 예제는 다른 흐름이 눈으로 읽는 문서이기도 하다.
func TestIRExamplesAreFormatted(t *testing.T) {
	paths, err := filepath.Glob(filepath.Join(irDir(), "examples", "*", "*.json"))
	if err != nil {
		t.Fatal(err)
	}
	for _, path := range paths {
		raw, err := os.ReadFile(path)
		if err != nil {
			t.Fatal(err)
		}
		var v any
		if err := json.Unmarshal(raw, &v); err != nil {
			t.Errorf("%s: JSON이 아니다: %v", path, err)
			continue
		}
		if !strings.Contains(string(raw), "\n  ") {
			t.Errorf("%s: 한 줄로 되어 있다. 들여쓴 JSON으로 둔다", path)
		}
	}
}

// irRejectCase는 "스키마가 반드시 거절해야 하는" 질의 하나다.
type irRejectCase struct {
	name   string
	schema string
	doc    string
}

// TestIRSchemasRejectInvalid는 계약의 강제 사항이 실제로 강제되는지 본다.
//
// 특히 다음 두 가지는 docs/architecture.md §5.2의 강제 사항이므로 테스트로 못박는다.
//   - 시간 범위를 뺄 수 없다
//   - 질의에 tenant_id를 담을 수 없다
func TestIRSchemasRejectInvalid(t *testing.T) {
	cases := []irRejectCase{
		{
			"검색: time_range 없음",
			"query.schema.json",
			`{"version":"v0","limit":10}`,
		},
		{
			"검색: time_range.to 없음",
			"query.schema.json",
			`{"version":"v0","time_range":{"from":"2026-12-01T00:00:00Z"}}`,
		},
		{
			"검색: 질의에 tenant_id를 담았다",
			"query.schema.json",
			`{"version":"v0","tenant_id":0,
			  "time_range":{"from":"2026-11-30T00:00:00Z","to":"2026-12-01T00:00:00Z"}}`,
		},
		{
			"검색: version이 v0가 아니다",
			"query.schema.json",
			`{"version":"v1",
			  "time_range":{"from":"2026-11-30T00:00:00Z","to":"2026-12-01T00:00:00Z"}}`,
		},
		{
			"검색: version이 없다",
			"query.schema.json",
			`{"time_range":{"from":"2026-11-30T00:00:00Z","to":"2026-12-01T00:00:00Z"}}`,
		},
		{
			"필터: 모르는 op",
			"query.schema.json",
			`{"version":"v0","time_range":{"from":"2026-11-30T00:00:00Z","to":"2026-12-01T00:00:00Z"},
			  "filter":{"op":"regex","field":"url","value":{"type":"string","value":"a.*"}}}`,
		},
		{
			"필터: 리터럴 타입과 값이 다르다",
			"query.schema.json",
			`{"version":"v0","time_range":{"from":"2026-11-30T00:00:00Z","to":"2026-12-01T00:00:00Z"},
			  "filter":{"op":"eq","field":"dst_port","value":{"type":"int64","value":"445"}}}`,
		},
		{
			"필터: 타입 없는 리터럴",
			"query.schema.json",
			`{"version":"v0","time_range":{"from":"2026-11-30T00:00:00Z","to":"2026-12-01T00:00:00Z"},
			  "filter":{"op":"eq","field":"dst_port","value":445}}`,
		},
		{
			"필터: ip 리터럴이 주소가 아니다",
			"query.schema.json",
			`{"version":"v0","time_range":{"from":"2026-11-30T00:00:00Z","to":"2026-12-01T00:00:00Z"},
			  "filter":{"op":"eq","field":"src_ip","value":{"type":"ip","value":"203.0.113.999"}}}`,
		},
		{
			"필터: country가 소문자다",
			"query.schema.json",
			`{"version":"v0","time_range":{"from":"2026-11-30T00:00:00Z","to":"2026-12-01T00:00:00Z"},
			  "filter":{"op":"eq","field":"src_country","value":{"type":"country","value":"cn"}}}`,
		},
		{
			"필터: range에 from도 to도 없다",
			"query.schema.json",
			`{"version":"v0","time_range":{"from":"2026-11-30T00:00:00Z","to":"2026-12-01T00:00:00Z"},
			  "filter":{"op":"range","field":"severity"}}`,
		},
		{
			"필터: and의 nodes가 비었다",
			"query.schema.json",
			`{"version":"v0","time_range":{"from":"2026-11-30T00:00:00Z","to":"2026-12-01T00:00:00Z"},
			  "filter":{"op":"and","nodes":[]}}`,
		},
		{
			"필터: exists에 value를 붙였다",
			"query.schema.json",
			`{"version":"v0","time_range":{"from":"2026-11-30T00:00:00Z","to":"2026-12-01T00:00:00Z"},
			  "filter":{"op":"exists","field":"user","value":{"type":"bool","value":true}}}`,
		},
		{
			"집계: aggregation이 없다",
			"aggregation.schema.json",
			`{"version":"v0","time_range":{"from":"2026-11-30T00:00:00Z","to":"2026-12-01T00:00:00Z"}}`,
		},
		{
			"집계: 모르는 kind",
			"aggregation.schema.json",
			`{"version":"v0","time_range":{"from":"2026-11-30T00:00:00Z","to":"2026-12-01T00:00:00Z"},
			  "aggregation":{"kind":"percentile","field":"bytes"}}`,
		},
		{
			"집계: top_n에 limit이 없다",
			"aggregation.schema.json",
			`{"version":"v0","time_range":{"from":"2026-11-30T00:00:00Z","to":"2026-12-01T00:00:00Z"},
			  "aggregation":{"kind":"top_n","field":"src_ip"}}`,
		},
		{
			"지표: count에 field를 붙였다",
			"aggregation.schema.json",
			`{"version":"v0","time_range":{"from":"2026-11-30T00:00:00Z","to":"2026-12-01T00:00:00Z"},
			  "aggregation":{"kind":"top_n","field":"src_ip","limit":10,
			                 "metric":{"op":"count","field":"bytes"}}}`,
		},
		{
			"지표: sum에 field가 없다",
			"aggregation.schema.json",
			`{"version":"v0","time_range":{"from":"2026-11-30T00:00:00Z","to":"2026-12-01T00:00:00Z"},
			  "aggregation":{"kind":"top_n","field":"src_ip","limit":10,"metric":{"op":"sum"}}}`,
		},
		{
			"지표: count에 approximate를 붙였다",
			"aggregation.schema.json",
			`{"version":"v0","time_range":{"from":"2026-11-30T00:00:00Z","to":"2026-12-01T00:00:00Z"},
			  "aggregation":{"kind":"top_n","field":"src_ip","limit":10,
			                 "metric":{"op":"count","approximate":false}}}`,
		},
		// S7: min·max·avg (spec/ir/README.md §3.2). 필드 타입 검사(4.11)는 스키마가 아니라 엔진이 한다.
		{
			"지표: min에 field가 없다",
			"aggregation.schema.json",
			`{"version":"v0","time_range":{"from":"2026-11-30T00:00:00Z","to":"2026-12-01T00:00:00Z"},
			  "aggregation":{"kind":"group_by","fields":["attack_id"],"limit":10,"metrics":[{"op":"min"}]}}`,
		},
		{
			"지표: max에 field가 없다",
			"aggregation.schema.json",
			`{"version":"v0","time_range":{"from":"2026-11-30T00:00:00Z","to":"2026-12-01T00:00:00Z"},
			  "aggregation":{"kind":"top_n","field":"zone","limit":10,"metric":{"op":"max"}}}`,
		},
		{
			"지표: avg에 field가 없다",
			"aggregation.schema.json",
			`{"version":"v0","time_range":{"from":"2026-11-30T00:00:00Z","to":"2026-12-01T00:00:00Z"},
			  "aggregation":{"kind":"time_series","interval":"1m","metrics":[{"op":"avg"}]}}`,
		},
		{
			"지표: avg에 approximate를 붙였다(min·max·avg는 정확한 값이다)",
			"aggregation.schema.json",
			`{"version":"v0","time_range":{"from":"2026-11-30T00:00:00Z","to":"2026-12-01T00:00:00Z"},
			  "aggregation":{"kind":"time_series","interval":"1m",
			                 "metrics":[{"op":"avg","field":"cpu_usage","approximate":true}]}}`,
		},
		{
			"지표: 모르는 op(median)",
			"aggregation.schema.json",
			`{"version":"v0","time_range":{"from":"2026-11-30T00:00:00Z","to":"2026-12-01T00:00:00Z"},
			  "aggregation":{"kind":"time_series","interval":"1m",
			                 "metrics":[{"op":"median","field":"cpu_usage"}]}}`,
		},
		{
			"집계: time_series의 interval 형식이 틀렸다",
			"aggregation.schema.json",
			`{"version":"v0","time_range":{"from":"2026-11-30T00:00:00Z","to":"2026-12-01T00:00:00Z"},
			  "aggregation":{"kind":"time_series","interval":"5 minutes",
			                 "metrics":[{"op":"count"}]}}`,
		},
		{
			"집계: group_by의 fields가 비었다",
			"aggregation.schema.json",
			`{"version":"v0","time_range":{"from":"2026-11-30T00:00:00Z","to":"2026-12-01T00:00:00Z"},
			  "aggregation":{"kind":"group_by","fields":[],"metrics":[{"op":"count"}],"limit":10}}`,
		},
	}

	c := newIRCompiler(t)
	compiled := map[string]*jsonschema.Schema{}
	for _, name := range []string{"query.schema.json", "aggregation.schema.json"} {
		sch, err := c.Compile(schemaID(t, name))
		if err != nil {
			t.Fatalf("%s: 컴파일 실패: %v", name, err)
		}
		compiled[name] = sch
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			inst, err := jsonschema.UnmarshalJSON(strings.NewReader(tc.doc))
			if err != nil {
				t.Fatalf("테스트 입력이 JSON이 아니다: %v", err)
			}
			if err := compiled[tc.schema].Validate(inst); err == nil {
				t.Errorf("%s가 이 질의를 통과시켰다. 거절해야 한다", tc.schema)
			}
		})
	}
}
