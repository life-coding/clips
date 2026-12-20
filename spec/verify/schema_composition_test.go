package verify

import (
	"os"
	"path/filepath"
	"strings"
	"testing"

	"gopkg.in/yaml.v3"
)

// TestAllOfBranchesAreNotClosed는 `allOf`로 조합하는 스키마가 닫힌 가지를 참조하지
// 않는지 본다.
//
// 왜 이 검사가 있는가: JSON Schema에서 `allOf`의 각 가지는 **독립적으로** 평가된다.
// 가지 안에 `additionalProperties: false`가 있으면 그 가지는 자기 `properties`만
// 알기 때문에, 형제 가지가 더한 속성을 "모르는 속성"으로 거절한다. 결과는 **어떤
// 값으로도 만족할 수 없는 스키마**이고, 파싱·$ref 해석은 전부 통과하므로 조용히 지나간다.
//
// 실제로 StatsMeta가 이 모양이었다. `allOf: [SearchMeta, {from_rollup}]`인데
// SearchMeta가 `additionalProperties: false`라서 from_rollup을 담은 응답이 하나도
// 통과할 수 없었다. H1이 구현하다 발견했다.
//
// 닫는 일은 조합이 끝난 **잎 스키마**가 `unevaluatedProperties: false`로 맡는다.
func TestAllOfBranchesAreNotClosed(t *testing.T) {
	closedSchemas = collectClosedSchemas(t)

	for _, name := range openapiFiles {
		path := filepath.Join(openapiDir(), name)
		raw, err := os.ReadFile(path)
		if err != nil {
			t.Fatalf("%s 읽기 실패: %v", name, err)
		}
		var root yaml.Node
		if err := yaml.Unmarshal(raw, &root); err != nil {
			t.Fatalf("%s YAML 파싱 실패: %v", name, err)
		}
		walkSchemas(t, name, "", &root)
	}
}

// walkSchemas는 문서를 훑으면서 allOf를 가진 매핑마다 그 가지를 검사한다.
// 경로(`components.schemas.StatsMeta.allOf[0]`)를 함께 들고 다녀 오류를 읽을 수 있게 한다.
func walkSchemas(t *testing.T, file, path string, n *yaml.Node) {
	t.Helper()
	switch n.Kind {
	case yaml.DocumentNode:
		for _, c := range n.Content {
			walkSchemas(t, file, path, c)
		}
	case yaml.SequenceNode:
		for i, c := range n.Content {
			walkSchemas(t, file, path+"["+itoa(i)+"]", c)
		}
	case yaml.MappingNode:
		for i := 0; i+1 < len(n.Content); i += 2 {
			key, val := n.Content[i].Value, n.Content[i+1]
			child := path
			if child != "" {
				child += "."
			}
			child += key
			if key == "allOf" && val.Kind == yaml.SequenceNode {
				checkAllOfBranches(t, file, child, val)
			}
			walkSchemas(t, file, child, val)
		}
	}
}

// checkAllOfBranches는 allOf 가지가 인라인으로 닫혀 있거나, 닫힌 스키마를 $ref로
// 참조하지 않는지 본다.
func checkAllOfBranches(t *testing.T, file, path string, seq *yaml.Node) {
	t.Helper()
	for i, branch := range seq.Content {
		where := file + " " + path + "[" + itoa(i) + "]"
		if branch.Kind != yaml.MappingNode {
			continue
		}
		for j := 0; j+1 < len(branch.Content); j += 2 {
			key, val := branch.Content[j].Value, branch.Content[j+1]
			if (key == "additionalProperties" || key == "unevaluatedProperties") && val.Value == "false" {
				t.Errorf("%s: allOf 가지가 `"+key+": false`로 닫혀 있다. "+
					"형제 가지가 더한 속성을 거절해 만족 불가능한 스키마가 된다. "+
					"가지는 열어 두고 조합이 끝난 잎에서 `unevaluatedProperties: false`로 닫아라", where)
			}
			if key == "$ref" {
				if target := localSchemaName(val.Value); target != "" && closedSchemas[target] {
					t.Errorf("%s: 닫힌 스키마 %q를 allOf 가지로 참조한다. "+
						"형제 가지가 더한 속성을 거절한다. 열린 공통 베이스를 참조해라", where, target)
				}
			}
		}
	}
}

// closedSchemas는 닫힌 컴포넌트 이름이다.
// `additionalProperties: false`와 `unevaluatedProperties: false` **둘 다** 닫힘이다.
// 어느 쪽이든 allOf 가지로 참조하면 형제 가지가 더한 속성을 거절한다.
// 검사 전에 모든 명세를 훑어 채운다. 파일을 가로질러 참조할 수 있기 때문이다.
var closedSchemas = map[string]bool{}

// collectClosedSchemas는 components.schemas 아래에서 닫힌 이름을 모은다.
// 여기 있는 이름을 allOf 가지에서 $ref로 참조하면 만족 불가능해진다.
func collectClosedSchemas(t *testing.T) map[string]bool {
	t.Helper()
	closed := map[string]bool{}
	for _, name := range openapiFiles {
		raw, err := os.ReadFile(filepath.Join(openapiDir(), name))
		if err != nil {
			t.Fatalf("%s 읽기 실패: %v", name, err)
		}
		var doc struct {
			Components struct {
				Schemas map[string]struct {
					AdditionalProperties  *bool `yaml:"additionalProperties"`
					UnevaluatedProperties *bool `yaml:"unevaluatedProperties"`
				} `yaml:"schemas"`
			} `yaml:"components"`
		}
		if err := yaml.Unmarshal(raw, &doc); err != nil {
			continue // 스키마 모양이 아닌 파일은 건너뛴다. 파싱 자체는 다른 테스트가 본다.
		}
		for schemaName, schema := range doc.Components.Schemas {
			if schema.AdditionalProperties != nil && !*schema.AdditionalProperties {
				closed[schemaName] = true
			}
			if schema.UnevaluatedProperties != nil && !*schema.UnevaluatedProperties {
				closed[schemaName] = true
			}
		}
	}
	return closed
}

func localSchemaName(ref string) string {
	const prefix = "#/components/schemas/"
	if strings.HasPrefix(ref, prefix) {
		return strings.TrimPrefix(ref, prefix)
	}
	if i := strings.Index(ref, prefix); i >= 0 {
		return ref[i+len(prefix):]
	}
	return ""
}

func itoa(i int) string {
	if i == 0 {
		return "0"
	}
	var b []byte
	for i > 0 {
		b = append([]byte{byte('0' + i%10)}, b...)
		i /= 10
	}
	return string(b)
}
