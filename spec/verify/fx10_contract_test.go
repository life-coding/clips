package verify

// FX10: 프로세스 사이 내부 API(/internal/...)는 루프백 바인드에 더해 내부 토큰(common.yaml internalToken)을 요구한다.
// 예외는 조회만인 /internal/metrics와 PoC remote-query.yaml이다(common.yaml §5).

import (
	"strings"
	"testing"
)

// 내부 경로를 가진 계약 파일. remote-query.yaml(PoC store-lucene)은 뺀다 — 설치물에 없다.
var fx10InternalFiles = []string{"ingest-config.yaml", "alerting.yaml", "forwarding.yaml", "ops-metrics.yaml"}

// 토큰 없이 여는 내부 경로. 조회만이고 카운터·상태뿐이다(로그 원문·비밀 값이 없다).
const fx10OpenPath = "/internal/metrics"

func TestFX10InternalPathsRequireToken(t *testing.T) {
	common := s19doc(t, "common.yaml")
	scheme, ok := common.Components.SecuritySchemes.Get("internalToken")
	if !ok {
		t.Fatal("common.yaml에 securitySchemes.internalToken이 없다")
	}
	if scheme.Type != "apiKey" || scheme.In != "header" || scheme.Name != "X-Internal-Token" {
		t.Errorf("internalToken 스킴이 %s/%s/%s다 — 헤더 X-Internal-Token apiKey여야 한다", scheme.Type, scheme.In, scheme.Name)
	}
	seen := 0
	for _, file := range fx10InternalFiles {
		doc := s19doc(t, file)
		if _, ok := doc.Components.SecuritySchemes.Get("internalToken"); !ok {
			t.Errorf("%s: components.securitySchemes에 internalToken이 없다", file)
		}
		for pair := doc.Paths.PathItems.First(); pair != nil; pair = pair.Next() {
			path := pair.Key()
			if !strings.HasPrefix(path, "/internal/") {
				continue
			}
			for op := pair.Value().GetOperations().First(); op != nil; op = op.Next() {
				where := file + " " + strings.ToUpper(op.Key()) + " " + path
				security := op.Value().Security
				if path == fx10OpenPath {
					if security == nil || len(security) != 0 {
						t.Errorf("%s: 지표는 security: []다(토큰 없이 연다)", where)
					}
					continue
				}
				seen++
				if len(security) != 1 || security[0].ContainsEmptyRequirement {
					t.Errorf("%s: 요구가 internalToken 하나여야 한다", where)
					continue
				}
				if _, ok := security[0].Requirements.Get("internalToken"); !ok || security[0].Requirements.Len() != 1 {
					t.Errorf("%s: 요구가 internalToken 하나여야 한다", where)
				}
				if op.Value().Responses == nil || op.Value().Responses.FindResponseByCode(401) == nil {
					t.Errorf("%s: 401 응답이 없다", where)
				}
			}
		}
	}
	// 지금 13개(설정 2·격리 2·알람 3·전송 4·리스너 2). 경로를 지워 시험이 빈 채로 통과하지 않게 하한만 본다.
	if seen < 13 {
		t.Errorf("토큰을 요구하는 내부 연산이 %d개다, 13개 이상이어야 한다", seen)
	}
}
