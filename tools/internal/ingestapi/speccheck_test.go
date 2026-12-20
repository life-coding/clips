// ingestapi의 상수·타입이 spec/openapi/ingest.yaml과 어긋나지 않는지 본다.
//
// 명세가 원천이다 (AGENTS.md §5.4). YAML 라이브러리 없이 줄 단위로 읽는다 —
// tools 모듈의 go.mod를 늘리지 않으려는 것이다(opsapi/speccheck_test.go와 같은 이유).
// 그래서 확인 대상을 좁힌다: 경로, 형식, 상한 기본값, 속성 이름 집합, 사유 값.
package ingestapi

import (
	"os"
	"path/filepath"
	"reflect"
	"sort"
	"strings"
	"testing"
)

const specRelPath = "spec/openapi/ingest.yaml"

func loadSpec(t *testing.T) []string {
	t.Helper()
	dir, err := filepath.Abs(".")
	if err != nil {
		t.Fatalf("현재 디렉터리를 알 수 없다: %v", err)
	}
	for {
		candidate := filepath.Join(dir, specRelPath)
		if _, err := os.Stat(candidate); err == nil {
			b, err := os.ReadFile(candidate) //nolint:gosec // 테스트가 저장소 안에서 찾은 경로다
			if err != nil {
				t.Fatalf("%s 읽기: %v", candidate, err)
			}
			return strings.Split(strings.ReplaceAll(string(b), "\r\n", "\n"), "\n")
		}
		parent := filepath.Dir(dir)
		if parent == dir {
			t.Fatalf("상위 디렉터리에서 %s를 찾지 못했다", specRelPath)
		}
		dir = parent
	}
}

// schemaProperties는 components.schemas.<name>.properties의 이름들을 돌려준다.
func schemaProperties(t *testing.T, lines []string, name string) []string {
	t.Helper()
	header := "    " + name + ":"
	start := -1
	for i, l := range lines {
		if l == header {
			start = i + 1
			break
		}
	}
	if start < 0 {
		t.Fatalf("명세에 스키마 %s가 없다", name)
	}
	var props []string
	inProps := false
	for _, l := range lines[start:] {
		if strings.TrimSpace(l) == "" {
			continue
		}
		indent := len(l) - len(strings.TrimLeft(l, " "))
		if indent <= 4 {
			break // 다음 스키마
		}
		if indent == 6 {
			inProps = strings.TrimSpace(l) == "properties:"
			continue
		}
		if inProps && indent == 8 && strings.HasSuffix(l, ":") {
			props = append(props, strings.TrimSuffix(strings.TrimSpace(l), ":"))
		}
	}
	sort.Strings(props)
	return props
}

func jsonNames(v any) []string {
	var names []string
	rt := reflect.TypeOf(v)
	for i := 0; i < rt.NumField(); i++ {
		tag := rt.Field(i).Tag.Get("json")
		names = append(names, strings.Split(tag, ",")[0])
	}
	sort.Strings(names)
	return names
}

func TestSchemasMatchSpec(t *testing.T) {
	lines := loadSpec(t)
	for _, c := range []struct {
		schema string
		value  any
	}{
		{"IngestResult", Result{}},
		{"IngestRejection", Rejection{}},
	} {
		got, want := jsonNames(c.value), schemaProperties(t, lines, c.schema)
		if !reflect.DeepEqual(got, want) {
			t.Errorf("%s 속성이 %v다. 명세는 %v다", c.schema, got, want)
		}
	}
}

func TestConstantsMatchSpec(t *testing.T) {
	text := strings.Join(loadSpec(t), "\n")
	for _, needle := range []string{
		"  " + Path + ":",
		ContentType + ":",
		"enum: [" + EncodingGzip + "]",
		// 상한 표의 기본값
		"| 8 MiB | `data.ingest.http.max_request_bytes`",
		"| 10,000 | `data.ingest.http.max_lines`",
		"| 256 KiB | `data.ingest.http.max_line_bytes`",
		"maxItems: 10\n",
		"maxItems: 64\n",
		ProblemPayloadTooLarge,
		ProblemBackpressure,
		"지수 백오프(1초부터, 최대 60초)",
	} {
		if !strings.Contains(text, needle) {
			t.Errorf("명세에서 %q를 찾지 못했다. ingestapi가 명세와 어긋났다", needle)
		}
	}
	if DefaultMaxRequestBytes != 8<<20 || DefaultMaxLines != 10000 || DefaultMaxLineBytes != 256<<10 {
		t.Error("상한 기본값이 명세 표와 다르다")
	}
	if MaxRejectionLines != 10 || MaxRejections != 64 {
		t.Error("rejections 상한이 명세와 다르다")
	}
}

func TestReasonsMatchSpec(t *testing.T) {
	text := strings.Join(loadSpec(t), "\n")
	want := "examples: [" + strings.Join(Reasons, ", ") + "]"
	if !strings.Contains(text, want) {
		t.Errorf("명세의 IngestRejectReason 예시가 %q와 다르다", want)
	}
}
