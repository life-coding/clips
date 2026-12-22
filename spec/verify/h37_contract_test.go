package verify

import (
	"slices"
	"testing"
)

// TestH37DeviceStatusTypeFilter는 장비 상태 API가 보기의 장비 유형을 받는지 본다(H37, spec/content/README.md §4.2 7번).
// 이 인자가 없으면 유형 보기의 "수신 끊긴 장비"에 모든 유형의 장비가 나온다.
func TestH37DeviceStatusTypeFilter(t *testing.T) {
	doc := s19doc(t, "device-registry.yaml")
	op := doc.Paths.PathItems.GetOrZero("/api/v1/devices/status").Get
	if op == nil {
		t.Fatal("GET /api/v1/devices/status가 없다")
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
			t.Error("device_type_code maxItems는 16이어야 한다(BoardView.device_types 상한)")
		}
		return
	}
	t.Error("/api/v1/devices/status에 device_type_code가 없다")
}
