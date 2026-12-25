package verify

import "testing"

// TestH39StorageDailyAndOutages는 H39 PR 2 계약이 있는지 본다: 일별 저장 사용량(ST-K6), 기간 안 장비 끊긴 시간(RP-R10)과
// 그것을 그리는 위젯 원천 device_outages. 위젯·보고서가 같은 API를 써야 화면과 파일의 숫자가 같다(RP-R12).
func TestH39StorageDailyAndOutages(t *testing.T) {
	ops := s19doc(t, "ops-metrics.yaml")
	if ops.Paths.PathItems.GetOrZero("/api/v1/ops/storage/daily") == nil {
		t.Error("GET /api/v1/ops/storage/daily가 없다")
	}
	usage := ops.Components.Schemas.GetOrZero("StorageDailyUsage")
	for _, field := range []string{"days", "average_bytes", "max_bytes", "rollup_bytes"} {
		if !hasProperty(usage, field) {
			t.Errorf("StorageDailyUsage에 %s가 없다", field)
		}
	}
	devices := s19doc(t, "device-registry.yaml")
	if devices.Paths.PathItems.GetOrZero("/api/v1/devices/outages") == nil {
		t.Error("GET /api/v1/devices/outages가 없다")
	}
	if !hasProperty(devices.Components.Schemas.GetOrZero("DeviceOutageListResponse"), "summary") {
		t.Error("DeviceOutageListResponse에 summary가 없다(보고서 머리 n대·합계 h시간)")
	}
	content := s19doc(t, "content.yaml")
	if content.Components.Schemas.GetOrZero("DeviceOutagesWidgetSource") == nil {
		t.Error("content.yaml에 DeviceOutagesWidgetSource가 없다")
	}
}
