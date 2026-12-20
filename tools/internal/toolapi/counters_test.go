package toolapi

// B6: 카탈로그의 카운터 모듈, 시나리오 점검의 counters, 대조에서 카운터 모듈 빼기.

import (
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/life-coding/clips/tools/internal/runctl"
	"github.com/life-coding/clips/tools/internal/scenario"
	"github.com/life-coding/clips/tools/internal/store"
)

func TestCatalogCounterModules(t *testing.T) {
	f := newFixture(t, "")
	r, b := f.do(t, "GET", api+"/catalog", nil, testToken)
	if r.StatusCode != 200 {
		t.Fatalf("%d %s", r.StatusCode, b)
	}
	var cat struct {
		CounterModules []struct {
			Key        string `json:"key"`
			DeviceType string `json:"device_type"`
			ModuleID   *int64 `json:"module_id"`
			Attack     bool   `json:"attack"`
		} `json:"counter_modules"`
	}
	if err := json.Unmarshal(b, &cat); err != nil {
		t.Fatal(err)
	}
	byKey := map[string]int{}
	for i, m := range cat.CounterModules {
		byKey[m.Key] = i
	}
	for key, want := range map[string]struct {
		dt     string
		attack bool
	}{"bridgePort": {"DDOS", false}, "Attack_Start": {"DDOS", true}, "stat_interface": {"NGFW", false}} {
		i, ok := byKey[key]
		if !ok {
			t.Fatalf("카운터 모듈 %s가 없다: %s", key, b)
		}
		m := cat.CounterModules[i]
		if m.DeviceType != want.dt || m.Attack != want.attack || m.ModuleID == nil {
			t.Errorf("%s = %+v, 기대 %s attack=%v module_id 있음", key, m, want.dt, want.attack)
		}
	}
}

func TestValidateScenarioCounters(t *testing.T) {
	f := newFixture(t, "")
	base := func(counters map[string]any) map[string]any {
		return map[string]any{
			"format_version": 1, "name": "c",
			"targets":  []any{map[string]any{"name": "sink", "protocol": "udp", "host": "127.0.0.1", "port": 5514}},
			"mix":      []any{map[string]any{"template": "builtin:traffic_allow", "weight": 1}},
			"rate":     map[string]any{"mode": "constant", "eps": 10},
			"counters": counters,
		}
	}
	r, b := f.do(t, "POST", api+"/scenarios/validate", base(map[string]any{
		"modules": []string{"bridgePort", "Attack_Start", "Attack_End"}, "devices": 2, "zones": 3,
		"attacks": map[string]any{"every_seconds": 600}}), testToken)
	if r.StatusCode != 200 || !strings.Contains(string(b), `"ok":true`) || !strings.Contains(string(b), `"counter_lines_per_tick":`) {
		t.Fatalf("점검: %d %s", r.StatusCode, b)
	}
	for name, c := range map[string]map[string]any{
		"모르는 모듈":     {"modules": []string{"traffic_allow"}},
		"대상 번호 밖":    {"target_index": 1},
		"공격 길이 거꾸로":  {"attacks": map[string]any{"every_seconds": 600, "min_seconds": 300, "max_seconds": 200}},
		"모르는 칸":      {"zone": 3},
		"공격 간격 < 주기": {"interval_seconds": 60, "attacks": map[string]any{"every_seconds": 30}},
	} {
		r, b := f.do(t, "POST", api+"/scenarios/validate", base(c), testToken)
		if r.StatusCode == 200 && strings.Contains(string(b), `"ok":true`) {
			t.Errorf("%s: 거절해야 한다: %s", name, b)
		}
	}
}

func TestVerifyExcludesCounterModules(t *testing.T) {
	var lastBody string
	stats := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		raw, _ := io.ReadAll(r.Body)
		lastBody = string(raw)
		w.Header().Set("Content-Type", "application/json")
		_, _ = io.WriteString(w, `{"meta":{},"result":{"columns":[{"name":"module_id","role":"dimension"},{"name":"events","role":"metric"}],"rows":[[2101,100]]}}`)
	}))
	defer stats.Close()
	f := newFixture(t, "")
	sent, mod := int64(100), int64(2101)
	ended := f.now.Add(-time.Minute).UTC().Format(time.RFC3339)
	rec := runctl.RunRecord{
		Summary:  runctl.RunSummary{RunID: "run-c", StartedAt: f.now.Add(-2 * time.Minute).UTC().Format(time.RFC3339), EndedAt: &ended, State: "finished"},
		Scenario: &scenario.Scenario{FormatVersion: 1, Name: "c", Counters: &scenario.CounterPlan{Modules: []string{"bridgePort"}}},
		Totals:   runctl.RunCounters{SentEvents: &sent},
		Modules:  []runctl.ModuleStatus{{Template: "builtin:traffic_allow", ModuleID: &mod, SentEvents: &sent}},
	}
	if err := f.st.Put(store.KindRuns, "run-c", rec); err != nil {
		t.Fatal(err)
	}
	r, b := f.do(t, "POST", api+"/runs/run-c/verify", map[string]any{"query": map[string]any{"base_url": stats.URL}, "device_ids": []int{9001}}, testToken)
	if r.StatusCode != 200 || !strings.Contains(string(b), `"verdict":"match"`) {
		t.Fatalf("판정: %d %s", r.StatusCode, b)
	}
	if !strings.Contains(lastBody, `"op":"not"`) || !strings.Contains(lastBody, `"field":"module_id"`) {
		t.Fatalf("카운터 모듈을 빼는 조건이 질의에 없다: %s", lastBody)
	}
}
