package app

import (
	"encoding/json"
	"net/http"
	"testing"

	"github.com/life-coding/clips/services/ingest/go/internal/parse"
)

// TestSkewedDeviceClockStoredAtRecvTime: 기본 설정에서 장비 시계가 틀린 로그(골든 표본은 2019년 시각이다 — 기본 과거 폭 90일 밖)는
// 수신 시각으로 Journal에 들어가고 PARTIAL로 표시되며, 지표 event_time_out_of_range_total로 센다.
func TestSkewedDeviceClockStoredAtRecvTime(t *testing.T) {
	a := startApp(t, nil, "")
	postNDJSON(t, "http://"+a.addr("ips-http")+"/api/v1/ingest/raw", ndjsonLine(goldenLine(t, "Aips_Event")), nil)
	waitFor(t, "append", func() bool { return a.Registry().Append.Events.Load() == 1 })
	if got := a.Registry().EventTimeOutOfRange.Load(); got != 1 {
		t.Errorf("event_time_out_of_range %d, 기대 1", got)
	}
	a.Registry().Refresh()
	resp, err := http.Get("http://" + a.MetricsAddr().String() + "/internal/metrics")
	if err != nil {
		t.Fatal(err)
	}
	var m struct {
		Ingest struct {
			EventTimeOutOfRangeTotal *uint64 `json:"event_time_out_of_range_total"`
			ParsePartialTotal        *uint64 `json:"parse_partial_total"`
		}
	}
	err = json.NewDecoder(resp.Body).Decode(&m)
	_ = resp.Body.Close()
	if err != nil {
		t.Fatal(err)
	}
	if m.Ingest.EventTimeOutOfRangeTotal == nil || *m.Ingest.EventTimeOutOfRangeTotal != 1 || *m.Ingest.ParsePartialTotal != 1 {
		t.Fatalf("지표 %+v", m.Ingest)
	}
	recs := a.stopAndRead()
	if len(recs) != 1 {
		t.Fatalf("레코드 %d", len(recs))
	}
	if r := recs[0]; r.GetEventTimeUs() != r.GetRecvTimeUs() || r.GetFlags()&parse.FlagParsePartial == 0 {
		t.Fatalf("event %d recv %d flags %#x", r.GetEventTimeUs(), r.GetRecvTimeUs(), r.GetFlags())
	}
}
