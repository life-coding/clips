package verify

import "testing"

// TestH39RollupSafetyFreshness는 롤업 안정성·숫자 신선도 계약이 있는지 본다(작업 H39, MG PA-4·PA-5).
//
//   - 통계 meta의 data_as_of: 위젯·보고서가 "롤업 기준 hh:mm(최대 n분 지연)"을 보이는 근거다. 없으면 화면이 지연을 모른다.
//   - io.store_rollup_errors_total: MV 오류를 무시하고 원본을 저장하므로(materialized_views_ignore_errors) 빠진 롤업을
//     알리는 유일한 신호다. 장애 판정 store.rollup_error가 이 값을 본다.
func TestH39RollupSafetyFreshness(t *testing.T) {
	query := s19doc(t, "data-query.yaml")
	if !hasProperty(query.Components.Schemas.GetOrZero("StatsMeta"), "data_as_of") {
		t.Error("StatsMeta에 data_as_of가 없다")
	}
	ops := s19doc(t, "ops-metrics.yaml")
	io := ops.Components.Schemas.GetOrZero("IoMetrics")
	for _, field := range []string{"store_rollup_errors_total", "store_rollup_last_error_view"} {
		if !hasProperty(io, field) {
			t.Errorf("IoMetrics에 %s가 없다", field)
		}
	}
}
