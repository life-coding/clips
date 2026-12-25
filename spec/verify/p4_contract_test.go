package verify

// P4 계약 검사: 감사 검색·CSV의 "대상 종류" 거르기(spec/openapi/audit.yaml, docs/plan/tasks/P4.md 할 일 2).
// 화면 거르기와 CSV 작업 본문이 같은 뜻이어야 한다 — 검색에서 본 것과 받은 파일이 달라지지 않게.

import "testing"

func TestP4AuditResourceTypeFilter(t *testing.T) {
	doc := s19doc(t, "audit.yaml")
	item, ok := doc.Paths.PathItems.Get("/api/v1/audit-events")
	if !ok || item.Get == nil {
		t.Fatal("GET /api/v1/audit-events가 없다")
	}
	var param bool
	for _, p := range item.Get.Parameters {
		if p.Name == "resource_type" && p.In == "query" {
			param = true
			schema := p.Schema.Schema()
			if schema.MaxLength == nil || *schema.MaxLength != 64 {
				t.Error("resource_type은 64자까지다(AuditTarget.resource_type과 같다)")
			}
		}
	}
	if !param {
		t.Error("GET /api/v1/audit-events에 resource_type 질의 인자가 없다")
	}
	filter := doc.Components.Schemas.GetOrZero("AuditEventFilter").Schema()
	if filter.Properties.GetOrZero("resource_type") == nil {
		t.Error("AuditEventFilter.resource_type이 없다 — CSV 작업이 검색과 같은 거르기를 못 한다")
	}
}
