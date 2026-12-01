// opsapi의 Go 타입이 spec/openapi/ops-metrics.yaml과 어긋나지 않는지 본다.
//
// **명세가 원천이고 이 패키지가 따라간다** (AGENTS.md §5.4). 손으로 옮긴
// 타입은 명세가 바뀌면 조용히 틀려진다. 이 테스트가 그때 깨진다.
//
// YAML 라이브러리를 쓰지 않는 이유: tools 모듈을 흐름 C와 공유하므로
// go.mod 변경을 피한다 (docs/plan/tasks/B1.md §담당 디렉터리). 대신 확인
// 대상을 좁힌다 — 속성 이름 집합과 열거값만 본다. 타입·최솟값 검증은
// 하지 않는다(그건 명세 검증기인 spec/verify의 일이다).
package opsapi

import (
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"testing"
)

// specRelPath는 저장소 뿌리에서 본 명세 경로다.
const specRelPath = "spec/openapi/ops-metrics.yaml"

// loadSpec은 명세 파일을 줄 단위로 읽는다.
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
			return strings.Split(string(b), "\n")
		}
		parent := filepath.Dir(dir)
		if parent == dir {
			t.Fatalf("상위 디렉터리에서 %s를 찾지 못했다", specRelPath)
		}
		dir = parent
	}
}

// schemaBlock은 components.schemas 아래 스키마 하나의 줄들을 돌려준다.
//
// 스키마 이름은 공백 4개로 들여쓴 `<이름>:` 줄이다. 블록은 그보다 깊게
// 들여쓴 줄과 빈 줄로 이어진다.
func schemaBlock(t *testing.T, lines []string, name string) []string {
	t.Helper()
	const schemaIndent = 4
	header := strings.Repeat(" ", schemaIndent) + name + ":"
	start := -1
	for i, l := range lines {
		if l == header {
			start = i + 1
			break
		}
	}
	if start < 0 {
		t.Fatalf("명세에서 스키마 %s를 찾지 못했다", name)
	}
	var out []string
	for _, l := range lines[start:] {
		if strings.TrimSpace(l) == "" {
			out = append(out, l)
			continue
		}
		if indentOf(l) <= schemaIndent {
			break
		}
		out = append(out, l)
	}
	return out
}

func indentOf(line string) int {
	for i := 0; i < len(line); i++ {
		if line[i] != ' ' {
			return i
		}
	}
	return len(line)
}

// specProperties는 스키마의 properties 키를 명세에 적힌 순서로 돌려준다.
func specProperties(t *testing.T, lines []string, name string) []string {
	t.Helper()
	block := schemaBlock(t, lines, name)
	const propsIndent = 6
	start := -1
	for i, l := range block {
		if l == strings.Repeat(" ", propsIndent)+"properties:" {
			start = i + 1
			break
		}
	}
	if start < 0 {
		t.Fatalf("%s에 properties가 없다", name)
	}
	var out []string
	for _, l := range block[start:] {
		if strings.TrimSpace(l) == "" {
			continue
		}
		indent := indentOf(l)
		if indent <= propsIndent {
			break
		}
		if indent == propsIndent+2 && strings.HasSuffix(strings.TrimSpace(l), ":") {
			out = append(out, strings.TrimSuffix(strings.TrimSpace(l), ":"))
		}
	}
	return out
}

// specEnum은 `enum: [a, b, c]` 한 줄을 읽는다. 스키마 전체에서 처음 나오는
// enum을 쓰므로 열거가 하나뿐인 스키마(ListenerProtocol)나 속성 블록에만
// 쓴다.
func specEnum(t *testing.T, lines []string, schema, property string) []string {
	t.Helper()
	block := schemaBlock(t, lines, schema)
	if property != "" {
		const propsIndent = 6
		header := strings.Repeat(" ", propsIndent+2) + property + ":"
		start := -1
		for i, l := range block {
			if l == header {
				start = i + 1
				break
			}
		}
		if start < 0 {
			t.Fatalf("%s에 속성 %s가 없다", schema, property)
		}
		end := len(block)
		for i, l := range block[start:] {
			if strings.TrimSpace(l) != "" && indentOf(l) <= propsIndent+2 {
				end = start + i
				break
			}
		}
		block = block[start:end]
	}
	for _, l := range block {
		trimmed := strings.TrimSpace(l)
		if !strings.HasPrefix(trimmed, "enum:") {
			continue
		}
		list := strings.TrimSpace(strings.TrimPrefix(trimmed, "enum:"))
		list = strings.TrimSuffix(strings.TrimPrefix(list, "["), "]")
		parts := strings.Split(list, ",")
		out := make([]string, 0, len(parts))
		for _, p := range parts {
			out = append(out, strings.TrimSpace(p))
		}
		return out
	}
	t.Fatalf("%s.%s에 enum이 없다", schema, property)
	return nil
}

// jsonFields는 구조체의 json 태그 이름을 선언 순서대로 돌려준다.
func jsonFields(t *testing.T, v any) []string {
	t.Helper()
	rt := reflect.TypeOf(v)
	out := make([]string, 0, rt.NumField())
	for i := 0; i < rt.NumField(); i++ {
		tag := rt.Field(i).Tag.Get("json")
		if tag == "" || tag == "-" {
			t.Fatalf("%s.%s에 json 태그가 없다", rt.Name(), rt.Field(i).Name)
		}
		name, _, _ := strings.Cut(tag, ",")
		out = append(out, name)
	}
	return out
}

// TestSchemaFieldsMatchSpec은 구조체 필드가 명세의 속성과 **정확히 같은
// 집합**인지 본다.
//
// 명세의 LoadgenCommand·LoadgenModule·LoadgenTarget은 모두
// additionalProperties: false다. 빠진 속성도 남는 필드도 둘 다 틀린 것이다.
func TestSchemaFieldsMatchSpec(t *testing.T) {
	lines := loadSpec(t)
	for _, tc := range []struct {
		schema string
		value  any
	}{
		{"LoadgenModule", Module{}},
		{"LoadgenTarget", Target{}},
		{"LoadgenCommand", Command{}},
		{"LoadgenState", LoadgenState{}},
	} {
		t.Run(tc.schema, func(t *testing.T) {
			want := specProperties(t, lines, tc.schema)
			got := jsonFields(t, tc.value)
			if !reflect.DeepEqual(want, got) {
				t.Errorf("필드가 명세와 다르다.\n명세: %v\n구조체: %v\n"+
					"명세를 바꿔야 한다면 구현을 멈추고 spec/ 단독 PR을 먼저 올린다 (AGENTS.md §5.4)",
					want, got)
			}
		})
	}
}

// TestEnumsMatchSpec은 열거값이 명세와 같은지 본다.
func TestEnumsMatchSpec(t *testing.T) {
	lines := loadSpec(t)

	protocols := make([]string, 0, len(Protocols))
	for _, p := range Protocols {
		protocols = append(protocols, string(p))
	}
	if want := specEnum(t, lines, "ListenerProtocol", ""); !reflect.DeepEqual(want, protocols) {
		t.Errorf("Protocols가 ListenerProtocol과 다르다. 명세: %v, 코드: %v", want, protocols)
	}

	states := make([]string, 0, len(States))
	for _, s := range States {
		states = append(states, string(s))
	}
	if want := specEnum(t, lines, "LoadgenState", "state"); !reflect.DeepEqual(want, states) {
		t.Errorf("States가 LoadgenState.state와 다르다. 명세: %v, 코드: %v", want, states)
	}

	actions := make([]string, 0, len(Actions))
	for _, a := range Actions {
		actions = append(actions, string(a))
	}
	if want := specEnum(t, lines, "LoadgenCommand", "action"); !reflect.DeepEqual(want, actions) {
		t.Errorf("Actions가 LoadgenCommand.action과 다르다. 명세: %v, 코드: %v", want, actions)
	}
}

// TestRequiredFieldsAreNotPointers는 명세가 required로 못박은 속성이 포인터가
// 아닌지 본다.
//
// 선택 필드만 포인터여야 한다. required 속성이 포인터면 null을 보낼 수 있게
// 되고, 받는 쪽(콘솔)이 그 null을 처리하게 된다 (common.yaml §6).
func TestRequiredFieldsAreNotPointers(t *testing.T) {
	for _, tc := range []struct {
		name     string
		value    any
		required []string
	}{
		// required: [module_id, weight]
		{"LoadgenModule", Module{}, []string{"module_id", "weight"}},
		// required: [protocol, host, port]
		{"LoadgenTarget", Target{}, []string{"protocol", "host", "port"}},
		// required: [action]
		{"LoadgenCommand", Command{}, []string{"action"}},
		// required: [state]
		{"LoadgenState", LoadgenState{}, []string{"state"}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			rt := reflect.TypeOf(tc.value)
			for _, want := range tc.required {
				field, ok := fieldByJSONName(rt, want)
				if !ok {
					t.Fatalf("required 속성 %s에 맞는 필드가 없다", want)
				}
				if field.Type.Kind() == reflect.Pointer {
					t.Errorf("%s는 required인데 포인터다", want)
				}
			}
		})
	}
}

func fieldByJSONName(rt reflect.Type, name string) (reflect.StructField, bool) {
	for i := 0; i < rt.NumField(); i++ {
		tag, _, _ := strings.Cut(rt.Field(i).Tag.Get("json"), ",")
		if tag == name {
			return rt.Field(i), true
		}
	}
	return reflect.StructField{}, false
}
