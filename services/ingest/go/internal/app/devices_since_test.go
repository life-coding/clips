// devices_since_test는 GET /internal/metrics?include=devices&devices_since= 를 실제 수신과 함께 본다
// (ops-metrics.yaml "바뀐 장비만", S24 — server 상태 평가기의 1초 로그 끊김 판정 입력).
package app

import (
	"encoding/json"
	"net"
	"net/http"
	"net/url"
	"testing"
)

// deviceTableResp는 응답에서 이 시험이 보는 칸이다. 칸 이름은 ops-metrics.yaml IngestMetrics 그대로다.
type deviceTableResp struct {
	Ingest struct {
		ByDevice []struct {
			DeviceID       uint64  `json:"device_id"`
			EventsTotal    *uint64 `json:"events_total"`
			LastReceivedAt *string `json:"last_received_at"`
			// S33: 장비별 파싱 실패·일부 매핑(선택 항목 — 이 ingest는 늘 채운다).
			ParseFailedTotal  *uint64 `json:"parse_failed_total"`
			ParsePartialTotal *uint64 `json:"parse_partial_total"`
		} `json:"by_device"`
		ByDeviceMode   string `json:"by_device_mode"`
		ByDeviceCursor string `json:"by_device_cursor"`
	} `json:"ingest"`
}

func getDevices(t *testing.T, a *testApp, since string) deviceTableResp {
	t.Helper()
	q := url.Values{"include": {"devices"}}
	if since != "" {
		q.Set("devices_since", since)
	}
	resp, err := http.Get("http://" + a.MetricsAddr().String() + "/internal/metrics?" + q.Encode())
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("상태 %d", resp.StatusCode)
	}
	var m deviceTableResp
	if err := json.NewDecoder(resp.Body).Decode(&m); err != nil {
		t.Fatal(err)
	}
	return m
}

func TestMetricsDevicesSince(t *testing.T) {
	a := startApp(t, nil, "")
	postNDJSON(t, "http://"+a.addr("ips-http")+"/api/v1/ingest/raw", ndjsonLine(goldenLine(t, "Aips_Event")), nil)
	waitFor(t, "IPS 장비 집계", func() bool { return len(getDevices(t, a, "").Ingest.ByDevice) == 1 })

	// 기동 때: 커서 없이 표 전체.
	full := getDevices(t, a, "")
	if full.Ingest.ByDeviceMode != "full" || full.Ingest.ByDeviceCursor == "" || full.Ingest.ByDevice[0].DeviceID != 3 ||
		full.Ingest.ByDevice[0].LastReceivedAt == nil {
		t.Fatalf("표 전체: %+v", full.Ingest)
	}
	cur := full.Ingest.ByDeviceCursor

	// 그 뒤로 아무것도 받지 않았다: 바뀐 장비 없음. 행이 없어도 by_device는 빈 배열로 둔다.
	if m := getDevices(t, a, cur); m.Ingest.ByDeviceMode != "changed" || len(m.Ingest.ByDevice) != 0 || m.Ingest.ByDeviceCursor != cur {
		t.Fatalf("바뀜 없음: %+v", m.Ingest)
	}

	// DDOS 장비(2)가 TCP로 보낸다: 바뀐 장비만 2가 나온다(IPS 3은 그 뒤로 받지 않았다).
	c, err := net.Dial("tcp", a.addr("ddos-tcp"))
	if err != nil {
		t.Fatal(err)
	}
	if _, err := c.Write(append(goldenLine(t, "dpxIps"), '\n')); err != nil {
		t.Fatal(err)
	}
	_ = c.Close()
	var changed deviceTableResp
	waitFor(t, "DDOS 장비 바뀜", func() bool {
		changed = getDevices(t, a, cur)
		return len(changed.Ingest.ByDevice) > 0
	})
	if changed.Ingest.ByDeviceMode != "changed" || len(changed.Ingest.ByDevice) != 1 || changed.Ingest.ByDevice[0].DeviceID != 2 ||
		changed.Ingest.ByDeviceCursor == cur {
		t.Fatalf("바뀐 장비만: %+v", changed.Ingest)
	}
	if r := changed.Ingest.ByDevice[0]; r.ParseFailedTotal == nil || *r.ParseFailedTotal != 0 || r.ParsePartialTotal == nil {
		t.Fatalf("장비별 파싱 실패 칸: %+v", r)
	}

	// DDOS 장비가 읽지 못하는 줄(칸 수 부족)을 보낸다: 장비별 parse_failed_total이 오른다(IC-R28, S33).
	bad, derr := net.Dial("tcp", a.addr("ddos-tcp"))
	if derr != nil {
		t.Fatal(derr)
	}
	if _, werr := bad.Write([]byte("not a dpx line\n")); werr != nil {
		t.Fatal(werr)
	}
	_ = bad.Close()
	waitFor(t, "DDOS 장비 파싱 실패", func() bool {
		for _, r := range getDevices(t, a, "").Ingest.ByDevice {
			if r.DeviceID == 2 && r.ParseFailedTotal != nil && *r.ParseFailedTotal == 1 {
				return true
			}
		}
		return false
	})

	// 모르는 커서(재시작 전·다른 instance): 표 전체로 물러선다.
	if m := getDevices(t, a, "ZZZZ-1"); m.Ingest.ByDeviceMode != "full" || len(m.Ingest.ByDevice) != 2 {
		t.Fatalf("모르는 커서: %+v", m.Ingest)
	}
}
