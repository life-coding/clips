package verify

import (
	"strings"
	"testing"
)

// TestFX6AlertingContract는 알람·전송·보고서 견고성 계약이 있는지 본다: 콘솔 링크 모양, 알람 엔진 마지막 판정 시각,
// 시험 발송 감사 실패 시 503, 만들어진 보고서 받기는 보기 권한(access.md §4.2).
func TestFX6AlertingContract(t *testing.T) {
	alerting := s19doc(t, "alerting.yaml")
	if !strings.Contains(alerting.Info.Description, "/#/monitor/alerts?alert=") {
		t.Error("alerting.yaml info에 콘솔 링크 모양(/#/monitor/alerts?alert=)이 없다")
	}
	if !hasProperty(alerting.Components.Schemas.GetOrZero("AlertListResponse"), "engine") {
		t.Error("AlertListResponse에 engine이 없다")
	}
	engine := alerting.Components.Schemas.GetOrZero("AlertEngineStatus")
	for _, field := range []string{"evaluated_at", "interval_seconds", "stale"} {
		if !hasProperty(engine, field) {
			t.Errorf("AlertEngineStatus에 %s가 없다", field)
		}
	}
	test := alerting.Paths.PathItems.GetOrZero("/api/v1/notification-channels/{channelId}/test")
	if test == nil || test.Post.Responses.Codes.GetOrZero("503") == nil {
		t.Error("시험 발송에 503(감사를 남기지 못함)이 없다")
	}

	reports := s19doc(t, "reports.yaml")
	file := reports.Paths.PathItems.GetOrZero("/api/v1/reports/runs/{runId}/files/{format}")
	if file == nil {
		t.Fatal("보고서 파일 받기 경로가 없다")
	}
	if perm, ok := s28Ext(t, file.Get, "x-permission"); !ok || !strings.HasSuffix(perm, ":read") {
		t.Errorf("보고서 파일 받기 x-permission = %q, 보기(:read)여야 한다(access.md §4.2)", perm)
	}
}
