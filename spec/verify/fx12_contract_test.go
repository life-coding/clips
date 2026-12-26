package verify

// FX12 계약 검사: 시계열 버킷 시간대(spec/ir README §3.8 3.8a)와 기간 알람 요약(alerting.yaml summarizeAlerts,
// spec/content README §4.36). 모양만 본다. 시간대 이름이 실제로 있는지·간격이 하루를 나눠떨어뜨리는지(4.21)는 실행 계층(H)이 본다.

import (
	"encoding/json"
	"testing"
)

func TestFX12TimeSeriesTimeZoneShape(t *testing.T) {
	c := newIRCompiler(t)
	agg, err := c.Compile(schemaID(t, "aggregation.schema.json"))
	if err != nil {
		t.Fatal(err)
	}
	series := func(extra string) string {
		return s13Agg(`{"kind":"time_series","interval":"1d","metrics":[{"op":"count"}]` + extra + `}`)
	}
	cases := []struct {
		name string
		doc  string
		ok   bool
	}{
		{"생략하면 옛 질의 그대로", series(``), true},
		{"IANA 이름", series(`,"time_zone":"Asia/Seoul"`), true},
		{"UTC", series(`,"time_zone":"UTC"`), true},
		{"세 단계 이름", series(`,"time_zone":"America/Argentina/Buenos_Aires"`), true},
		{"고정 오프셋은 받지 않는다", series(`,"time_zone":"+09:00"`), false},
		{"빈 이름", series(`,"time_zone":""`), false},
		{"경로 조작 모양", series(`,"time_zone":"../etc/passwd"`), false},
		{"65자 넘음", series(`,"time_zone":"Aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"`), false},
		{"문자열만", series(`,"time_zone":9`), false},
		{"top_n에는 없다", s13Agg(`{"kind":"top_n","field":"src_ip","limit":10,"time_zone":"Asia/Seoul"}`), false},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			var doc any
			if err := json.Unmarshal([]byte(tc.doc), &doc); err != nil {
				t.Fatalf("JSON: %v", err)
			}
			err := agg.Validate(doc)
			if tc.ok != (err == nil) {
				t.Errorf("기대 %v, 결과 %v", tc.ok, err)
			}
		})
	}
}

// TestFX12AlertSummary는 보고서의 기간 알람 요약이 화면·파일에서 같은 API를 쓸 계약이 있는지 본다(RP-R12).
func TestFX12AlertSummary(t *testing.T) {
	alerting := s19doc(t, "alerting.yaml")
	if alerting.Paths.PathItems.GetOrZero("/api/v1/alerts/summary") == nil {
		t.Error("GET /api/v1/alerts/summary가 없다")
	}
	summary := alerting.Components.Schemas.GetOrZero("AlertPeriodSummary")
	for _, field := range []string{"from", "to", "raised", "resolved", "open_at_end", "mean_resolve_seconds"} {
		if !hasProperty(summary, field) {
			t.Errorf("AlertPeriodSummary에 %s가 없다", field)
		}
	}
	content := s19doc(t, "content.yaml")
	if content.Components.Schemas.GetOrZero("AlertSummaryWidgetSource") == nil {
		t.Error("content.yaml에 AlertSummaryWidgetSource가 없다")
	}
}
