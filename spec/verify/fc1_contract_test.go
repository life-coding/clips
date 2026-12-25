package verify

// FC1 마무리 정리 계약(docs/plan/tasks/FC1.md):
//   - POST /api/v1/query/parse — DSL → IR 필터 노드. 화면이 같은 문법을 따로 읽지 않게 한다(J41 남은 문제)
//   - GET /api/v1/alerts의 device_type_code — 유형 탭에 사용자 룰 알람(A27 남은 문제 ②)
//   - AlertRule.defaults — 기본 룰의 콘텐츠 값(칸 단위 되돌리기, J41 남은 문제)

import (
	"slices"
	"testing"
)

// TestFC1QueryParse는 DSL 해석 경로의 모양을 본다. 권한 분류(x-permission)가 빠지면 운영에서 기본 거부(403)다.
func TestFC1QueryParse(t *testing.T) {
	doc := s19doc(t, "data-query.yaml")
	item := doc.Paths.PathItems.GetOrZero("/api/v1/query/parse")
	if item == nil || item.Post == nil {
		t.Fatal("POST /api/v1/query/parse가 없다")
	}
	op := item.Post
	if perm, ok := s28Ext(t, op, "x-permission"); !ok || perm != "logs:event:read" {
		t.Errorf("x-permission = %q, logs:event:read여야 한다(검색과 같은 권한)", perm)
	}
	for _, code := range []string{"200", "400", "401", "403", "413"} {
		if op.Responses.Codes.GetOrZero(code) == nil {
			t.Errorf("POST /api/v1/query/parse에 %s 응답이 없다", code)
		}
	}
	req := doc.Components.Schemas.GetOrZero("QueryParseRequest").Schema()
	if !slices.Contains(req.Required, "dsl") {
		t.Error("QueryParseRequest.dsl이 필수가 아니다")
	}
	if dsl := req.Properties.GetOrZero("dsl").Schema(); dsl.MaxLength == nil || *dsl.MaxLength != 8192 {
		t.Error("QueryParseRequest.dsl maxLength는 검색과 같은 8192여야 한다")
	}
	if req.Properties.GetOrZero("time_range") != nil || req.Properties.GetOrZero("tenant_id") != nil {
		t.Error("해석 요청은 시간 범위·테넌트를 받지 않는다")
	}
	res := doc.Components.Schemas.GetOrZero("QueryParseResponse").Schema()
	filter := res.Properties.GetOrZero("filter")
	if filter == nil || !slices.Contains(res.Required, "filter") {
		t.Fatal("QueryParseResponse.filter가 필수 칸이 아니다")
	}
	if !slices.Contains(filter.Schema().Type, "null") {
		t.Error("QueryParseResponse.filter는 null(조건 없음)을 받아야 한다")
	}
}

// TestFC1AlertsDeviceTypeFilter는 알람 목록이 devices/status와 같은 모양의 장비 유형 인자를 받는지 본다.
func TestFC1AlertsDeviceTypeFilter(t *testing.T) {
	doc := s19doc(t, "alerting.yaml")
	op := doc.Paths.PathItems.GetOrZero("/api/v1/alerts").Get
	if op == nil {
		t.Fatal("GET /api/v1/alerts가 없다")
	}
	for _, p := range op.Parameters {
		if p.Name != "device_type_code" || p.In != "query" {
			continue
		}
		if p.Explode == nil || !*p.Explode {
			t.Error("device_type_code는 explode: true여야 한다(코드마다 한 번)")
		}
		schema := p.Schema.Schema()
		if !slices.Contains(schema.Type, "array") {
			t.Errorf("device_type_code 타입 = %v, array여야 한다", schema.Type)
		}
		if schema.MaxItems == nil || *schema.MaxItems != 16 {
			t.Error("device_type_code maxItems는 16이어야 한다(devices/status와 같다)")
		}
		return
	}
	t.Error("/api/v1/alerts에 device_type_code가 없다")
}

// TestFC1AlertRuleDefaults는 룰 응답의 기본값 칸이 덮어쓰기 칸을 모두 덮는지 본다 — 빠진 칸은 화면이 되돌릴 수 없다.
func TestFC1AlertRuleDefaults(t *testing.T) {
	doc := s19doc(t, "alerting.yaml")
	rule := doc.Components.Schemas.GetOrZero("AlertRule").Schema()
	if rule.Properties.GetOrZero("defaults") == nil {
		t.Fatal("AlertRule에 defaults가 없다")
	}
	if slices.Contains(rule.Required, "defaults") {
		t.Error("defaults는 추가 칸이라 필수가 아니어야 한다(옛 server는 주지 않는다 — ADR-0008 추가만)")
	}
	defaults := doc.Components.Schemas.GetOrZero("AlertRuleDefaults").Schema()
	override := doc.Components.Schemas.GetOrZero("AlertRuleOverride").Schema()
	for name := range override.Properties.KeysFromOldest() {
		if defaults.Properties.GetOrZero(name) == nil {
			t.Errorf("AlertRuleDefaults에 덮어쓰기 칸 %s가 없다", name)
		}
		if !slices.Contains(defaults.Required, name) {
			t.Errorf("AlertRuleDefaults.%s가 필수가 아니다 — 기본값은 늘 있다(없으면 null)", name)
		}
	}
}
