package metrics

import (
	"context"
	"encoding/json"
	"net/http/httptest"
	"sync"
	"testing"
	"time"
)

// TestRefreshConcurrent는 Run의 주기 계산과 Refresh가 겹쳐도 안전한지 본다(-race로 돌린다).
func TestRefreshConcurrent(t *testing.T) {
	r := New(1, []ModuleInfo{{ID: 2101, Label: "traffic_allow", Origin: "content"}}, func(uint32) string { return "" }, time.Millisecond)
	ctx, cancel := context.WithCancel(context.Background())
	var wg sync.WaitGroup
	wg.Add(1)
	go func() { defer wg.Done(); r.Run(ctx) }()
	for i := 0; i < 50; i++ {
		r.Parse.Events.Add(1)
		r.Parse.Observe(time.Duration(i) * time.Microsecond)
		r.AddModule(2101, 1, 0, 0)
		r.Refresh()
	}
	cancel()
	wg.Wait()
	if len(r.Snapshot()) == 0 {
		t.Fatal("스냅샷이 없다")
	}
}

// TestModulesFollowSnapshot은 by_module의 모듈 목록이 지금 판(SetModules)을 따르고, 실행 중 등록한 모듈도 행이 생기며,
// 모듈별 실패·부분 파싱·출처가 담기는지 본다(S5, IC-R11).
func TestModulesFollowSnapshot(t *testing.T) {
	r := New(3, []ModuleInfo{{ID: 2101, Label: "a", Origin: "content", LogTypeID: "xtg"}}, nil, time.Second)
	r.AddModule(2101, 5, 1, 2)
	r.AddModule(1_000_000_001, 3, 0, 0) // 아직 목록에 없다
	r.Refresh()
	var pm processMetrics
	if err := json.Unmarshal(r.Snapshot(), &pm); err != nil {
		t.Fatal(err)
	}
	if len(pm.Ingest.ByModule) != 1 || *pm.Ingest.ByModule[0].ParseFailedTotal != 1 || *pm.Ingest.ByModule[0].ParsePartialTotal != 2 {
		t.Fatalf("by_module %+v", pm.Ingest.ByModule)
	}
	r.SetModules(4, []ModuleInfo{{ID: 2101, Label: "a", Origin: "content"}, {ID: 1_000_000_001, Label: "u", Origin: "user", LogTypeID: "acme"}}, nil)
	r.Refresh()
	pm = processMetrics{}
	if err := json.Unmarshal(r.Snapshot(), &pm); err != nil {
		t.Fatal(err)
	}
	if len(pm.Ingest.ByModule) != 2 || *pm.SchemaVersion != 4 {
		t.Fatalf("by_module %+v, schema_version %v", pm.Ingest.ByModule, *pm.SchemaVersion)
	}
	for _, m := range pm.Ingest.ByModule {
		if m.ModuleID == 1_000_000_001 && (*m.Origin != "user" || *m.LogTypeID != "acme") {
			t.Fatalf("사용자 모듈 행 %+v", m)
		}
	}
}

// TestIncludeTables는 큰 표를 include로 고를 때만 담는지 본다(ops-metrics.yaml GET /internal/metrics).
func TestIncludeTables(t *testing.T) {
	r := New(3, nil, nil, time.Second)
	var gotSince string
	r.Extras.Devices = func(since string) DeviceTable {
		gotSince = since
		return DeviceTable{Rows: []DeviceCounter{{DeviceID: 7, EventsTotal: U64(1)}}, Changed: since == "c1", Cursor: "c2"}
	}
	r.Extras.Unregistered = func(rows bool) *UnregisteredTable {
		t := &UnregisteredTable{Tracked: 1, Limit: 65536}
		if rows {
			t.Sources = []UnregisteredSourceCounter{{SourceIP: "192.0.2.9", EventsTotal: 2}}
		}
		return t
	}
	r.Refresh()
	get := func(q string) processMetrics {
		w := httptest.NewRecorder()
		r.ServeHTTP(w, httptest.NewRequest("GET", "/internal/metrics"+q, nil))
		var pm processMetrics
		if err := json.Unmarshal(w.Body.Bytes(), &pm); err != nil {
			t.Fatal(err)
		}
		return pm
	}
	if pm := get(""); pm.Ingest.ByDevice != nil || pm.Ingest.Unregistered.Sources != nil || *pm.Ingest.UnregisteredDevices != 1 {
		t.Fatalf("기본 응답에 큰 표가 있다: %+v", pm.Ingest)
	}
	if pm := get("?include=devices,unregistered,nope"); len(pm.Ingest.ByDevice) != 1 || len(pm.Ingest.Unregistered.Sources) != 1 ||
		pm.Ingest.ByDeviceMode != DeviceModeFull || pm.Ingest.ByDeviceCursor != "c2" || gotSince != "" {
		t.Fatalf("include 응답: %+v", pm.Ingest)
	}
	// S24: devices_since를 그대로 넘기고, 바뀐 장비만이면 by_device_mode가 changed다.
	if pm := get("?include=devices&devices_since=c1"); pm.Ingest.ByDeviceMode != DeviceModeChanged || gotSince != "c1" {
		t.Fatalf("devices_since 응답: %+v (since %q)", pm.Ingest, gotSince)
	}
	// devices를 고르지 않으면 커서·모드를 담지 않는다.
	if pm := get("?include=unregistered&devices_since=c1"); pm.Ingest.ByDeviceMode != "" || pm.Ingest.ByDeviceCursor != "" {
		t.Fatalf("devices 없이 모드·커서가 있다: %+v", pm.Ingest)
	}
}
