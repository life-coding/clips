package verify

// S24 계약 검사: 알람(docs/spec/alerting.md 확정 v2)과 로그 전송(docs/spec/forwarding.md 확정 v1).
//
// 왜 테스트로 못 박나:
//   - 룰 형식이 두 곳에 있다 — 콘텐츠(spec/content/alert-rule.schema.json, 기본 알람)와 API(alerting.yaml, 사용자 룰·응답).
//     심각도·종류·대상 열거가 어긋나면 기본 알람과 사용자 룰이 다른 말을 한다.
//   - 비밀 값(SMTP 비밀번호, Webhook 서명 키·헤더, TLS 개인 키)이 응답에 실리면 되돌릴 수 없다(AL-N9, FW-N9).
//   - 확정 명세의 결정 번호가 계약에서 빠지면 구현 흐름이 근거를 찾지 못한다(S24 완료 기준).

import (
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strings"
	"testing"

	"github.com/pb33f/libopenapi/datamodel/high/base"
)

func s24Enum(t *testing.T, proxy *base.SchemaProxy) []string {
	t.Helper()
	if proxy == nil || proxy.Schema() == nil {
		t.Fatal("스키마가 없다")
	}
	var out []string
	for _, v := range proxy.Schema().Enum {
		out = append(out, v.Value)
	}
	sort.Strings(out)
	return out
}

func s24ContentEnum(t *testing.T, def string) []string {
	t.Helper()
	doc := loadJSON(t, filepath.Join(contentDir(), "alert-rule.schema.json")).(map[string]any)
	d, ok := doc["$defs"].(map[string]any)[def].(map[string]any)
	if !ok {
		t.Fatalf("alert-rule.schema.json $defs.%s가 없다", def)
	}
	var out []string
	for _, v := range d["enum"].([]any) {
		out = append(out, v.(string))
	}
	sort.Strings(out)
	return out
}

// 콘텐츠 형식과 API의 열거가 같아야 한다. 하나만 고치면 기본 알람과 사용자 룰의 값 공간이 갈라진다.
func TestS24RuleEnumsMatchContent(t *testing.T) {
	doc := s19doc(t, "alerting.yaml")
	for _, name := range []string{"Severity", "AlertRuleKind", "AlertScopeType"} {
		api := s24Enum(t, doc.Components.Schemas.GetOrZero(name))
		content := s24ContentEnum(t, name)
		if strings.Join(api, ",") != strings.Join(content, ",") {
			t.Errorf("%s: alerting.yaml %v ≠ alert-rule.schema.json %v", name, api, content)
		}
	}
}

// 공개 경로는 모두 x-permission(ADR-0003 형식)을 가진다. /internal/*은 전송 계층이 막으므로 뺀다.
func TestS24PublicOperationsDeclarePermission(t *testing.T) {
	for _, file := range []string{"alerting.yaml", "forwarding.yaml"} {
		doc := s19doc(t, file)
		for pair := doc.Paths.PathItems.First(); pair != nil; pair = pair.Next() {
			path, item := pair.Key(), pair.Value()
			internal := strings.HasPrefix(path, "/internal/")
			for op := item.GetOperations().First(); op != nil; op = op.Next() {
				perm, ok := op.Value().Extensions.Get("x-permission")
				if internal {
					if ok {
						t.Errorf("%s %s %s: 내부 경로에 x-permission이 있다", file, strings.ToUpper(op.Key()), path)
					}
					if len(op.Value().Security) != 0 {
						t.Errorf("%s %s %s: 내부 경로는 security: []이다", file, strings.ToUpper(op.Key()), path)
					}
					continue
				}
				if !ok {
					t.Errorf("%s %s %s: x-permission이 없다", file, strings.ToUpper(op.Key()), path)
					continue
				}
				var v string
				_ = perm.Decode(&v)
				if parts := strings.Split(v, ":"); len(parts) != 3 || parts[0] == "" || parts[1] == "" || parts[2] == "" {
					t.Errorf("%s %s %s: x-permission %q가 <도메인>:<리소스>:<동작>이 아니다", file, strings.ToUpper(op.Key()), path, v)
				}
			}
		}
	}
	// 바꾸는 쪽과 보는 쪽 권한을 나눈다 — 채널·전송은 관리자 몫이다(alerting.md §4.6, forwarding.md §4.11).
	want := map[string]map[string]string{
		"alerting.yaml": {
			"GET /api/v1/alerts":                                  "alerts:alert:read",
			"POST /api/v1/alerts/{alertId}/resolve":               "alerts:alert:manage",
			"POST /api/v1/alert-rules":                            "alerts:rule:write",
			"POST /api/v1/notification-channels/{channelId}/test": "alerts:channel:write",
		},
		"forwarding.yaml": {
			"GET /api/v1/forwarding/status": "forwarding:rule:read",
			"POST /api/v1/forwarding/rules": "forwarding:rule:write",
			"POST /api/v1/forwarding/test":  "forwarding:rule:test",
		},
	}
	for file, ops := range want {
		doc := s19doc(t, file)
		for key, perm := range ops {
			method, path, _ := strings.Cut(key, " ")
			item := doc.Paths.PathItems.GetOrZero(path)
			if item == nil {
				t.Errorf("%s: %s가 없다", file, path)
				continue
			}
			op := item.GetOperations().GetOrZero(strings.ToLower(method))
			if op == nil {
				t.Errorf("%s: %s가 없다", file, key)
				continue
			}
			got, _ := op.Extensions.Get("x-permission")
			var v string
			_ = got.Decode(&v)
			if v != perm {
				t.Errorf("%s %s: x-permission %q, 기대 %q", file, key, v, perm)
			}
		}
	}
}

// 비밀 값은 쓰기 전용이다(AL-N9, FW-N9). 응답에는 "저장돼 있나"만 나간다.
func TestS24SecretsAreWriteOnly(t *testing.T) {
	cases := []struct{ file, schema, prop, flag string }{
		{"alerting.yaml", "EmailChannelConfig", "password", "password_set"},
		{"alerting.yaml", "WebhookChannelConfig", "signing_secret", "signing_secret_set"},
		{"alerting.yaml", "WebhookChannelConfig", "headers", "header_names"},
		{"forwarding.yaml", "ForwardTls", "client_key_pem", "client_key_set"},
	}
	for _, c := range cases {
		doc := s19doc(t, c.file)
		s := doc.Components.Schemas.GetOrZero(c.schema)
		if s == nil {
			t.Errorf("%s: %s가 없다", c.file, c.schema)
			continue
		}
		p := s.Schema().Properties.GetOrZero(c.prop)
		if p == nil || p.Schema().WriteOnly == nil || !*p.Schema().WriteOnly {
			t.Errorf("%s %s.%s: writeOnly가 아니다", c.file, c.schema, c.prop)
		}
		f := s.Schema().Properties.GetOrZero(c.flag)
		if f == nil || f.Schema().ReadOnly == nil || !*f.Schema().ReadOnly {
			t.Errorf("%s %s.%s: 응답 표시 칸이 readOnly가 아니다", c.file, c.schema, c.flag)
		}
	}
}

// Webhook 발신 계약(alerting.md §4.6·§4.9 #4): 본문 판 칸과 서명 헤더가 있고, 헤더 이름에 제품명이 없다.
func TestS24WebhookContract(t *testing.T) {
	doc := s19doc(t, "alerting.yaml")
	if doc.Webhooks == nil || doc.Webhooks.GetOrZero("alertNotification") == nil {
		t.Fatal("webhooks.alertNotification이 없다")
	}
	op := doc.Webhooks.GetOrZero("alertNotification").Post
	if op == nil {
		t.Fatal("webhooks.alertNotification.post가 없다")
	}
	headers := map[string]bool{}
	for _, p := range op.Parameters {
		if p.In == "header" {
			headers[p.Name] = true
			if strings.Contains(strings.ToLower(p.Name), "clips") {
				t.Errorf("헤더 %s에 제품명이 있다 (ADR-0008)", p.Name)
			}
		}
	}
	for _, h := range []string{"X-Webhook-Id", "X-Webhook-Timestamp", "X-Webhook-Signature"} {
		if !headers[h] {
			t.Errorf("Webhook 헤더 %s가 없다", h)
		}
	}
	n := doc.Components.Schemas.GetOrZero("AlertNotification").Schema()
	if !contains(n.Required, "schema_version") {
		t.Error("AlertNotification.schema_version이 필수가 아니다 — 받는 쪽이 판을 모른다")
	}
	// 원본 로그를 싣지 않는다(§4.6). 알람 본문에 raw 칸이 생기면 막는다.
	notice := doc.Components.Schemas.GetOrZero("AlertNotice").Schema()
	for p := notice.Properties.First(); p != nil; p = p.Next() {
		if strings.Contains(p.Key(), "raw") {
			t.Errorf("AlertNotice.%s: Webhook 본문에 원본 로그를 싣지 않는다", p.Key())
		}
	}
}

// 확정 명세의 결정 번호가 계약에 남아 있어야 한다(S24 완료 기준).
func TestS24ContractsCiteDecisions(t *testing.T) {
	cite := map[string][]string{
		"alerting.yaml": {
			"AL-D2", "AL-D3", "AL-D5", "AL-D6", "AL-D7", "AL-D13", "AL-D14", "AL-D15", "AL-D16", "AL-D17", "AL-D18",
			"AL-D19", "AL-D20", "AL-D21", "AL-D22", "AL-D23", "AL-D24", "AL-D25", "AL-D26",
		},
		"forwarding.yaml": {
			"FW-D1", "FW-D2", "FW-D3", "FW-D4", "FW-D5", "FW-D6", "FW-D7", "FW-D8", "FW-D9", "FW-D10", "FW-D11", "FW-D12", "FW-D13",
		},
	}
	for file, ids := range cite {
		raw, err := os.ReadFile(filepath.Join(openapiDir(), file))
		if err != nil {
			t.Fatal(err)
		}
		for _, id := range ids {
			if !regexp.MustCompile(regexp.QuoteMeta(id) + `\b`).Match(raw) {
				t.Errorf("%s: 결정 %s를 참조하지 않는다", file, id)
			}
		}
	}
}

// x-json-schema가 가리키는 파일·위치가 있어야 한다. OpenAPI 파서는 x- 확장을 따라가지 않는다.
func TestS24JSONSchemaRefsExist(t *testing.T) {
	for _, file := range []string{"alerting.yaml", "forwarding.yaml"} {
		raw, err := os.ReadFile(filepath.Join(openapiDir(), file))
		if err != nil {
			t.Fatal(err)
		}
		found := 0
		for _, line := range strings.Split(string(raw), "\n") {
			_, ref, ok := strings.Cut(strings.TrimSpace(line), "x-json-schema:")
			if !ok {
				continue
			}
			found++
			ref = strings.TrimSpace(ref)
			path, frag, _ := strings.Cut(ref, "#")
			node := loadJSON(t, filepath.Join(openapiDir(), filepath.FromSlash(path)))
			for _, part := range strings.Split(strings.TrimPrefix(frag, "/"), "/") {
				if part == "" {
					continue
				}
				m, ok := node.(map[string]any)
				if !ok {
					node = nil
					break
				}
				node = m[part]
			}
			if node == nil {
				t.Errorf("%s: x-json-schema %s가 가리키는 정의가 없다", file, ref)
			}
		}
		if found == 0 {
			t.Errorf("%s: x-json-schema가 없다", file)
		}
	}
}

// 기본 알람 9개(alerting.md §4.4.1)가 형식 예제로 모두 담긴다 — "9개를 담을 형식"(S24 할 일 2)의 증거.
func TestS24DefaultAlertExamples(t *testing.T) {
	want := map[string]string{
		"sys.device_log_gap": "health", "sys.disk_low": "health", "sys.ingest_backlog": "health",
		"sys.process_down": "health", "sys.realtime_lag": "health", "sys.notify_failure": "health",
		"fw.mass_block_same_src": "realtime", "ips.high_severity_attack": "realtime", "ddos.attack_start": "realtime",
	}
	for id, kind := range want {
		path := filepath.Join(contentDir(), "examples", "alerts", id+".json")
		doc, ok := loadJSON(t, path).(map[string]any)
		if !ok {
			t.Errorf("%s: 예제가 없다", id)
			continue
		}
		if doc["kind"] != kind {
			t.Errorf("%s: kind %v, 기대 %s", id, doc["kind"], kind)
		}
	}
}

// 룰 형식이 막아야 하는 것(종류별 칸 조합, AL-D20 자동 해결, realtime 묶음 키 2개).
func TestS24AlertRuleRejects(t *testing.T) {
	c := newContentCompiler(t)
	sch := compileContent(t, c, "alert-rule.schema.json")
	load := func(id string) map[string]any {
		return loadJSON(t, filepath.Join(contentDir(), "examples", "alerts", id+".json")).(map[string]any)
	}
	cases := []struct {
		name, base string
		mutate     func(r map[string]any)
	}{
		{"위협 룰은 자동 해결하지 않는다(AL-D20)", "fw.mass_block_same_src", func(r map[string]any) { r["auto_resolve"] = true }},
		{"realtime 묶음 키는 2개까지(AL-D22)", "fw.mass_block_same_src", func(r map[string]any) {
			r["group_by"] = []any{"src_ip", "dst_ip", "dst_port"}
		}},
		{"realtime에 임계가 없다", "fw.mass_block_same_src", func(r map[string]any) { delete(r, "threshold") }},
		{"realtime에 집계를 둘 수 없다", "fw.mass_block_same_src", func(r map[string]any) {
			r["aggregation"] = map[string]any{"kind": "count"}
		}},
		{"위협 룰 대상은 tenant·site·device만", "fw.mass_block_same_src", func(r map[string]any) { r["scope"] = "process" }},
		{"health 룰에 로그 조건을 둘 수 없다", "sys.disk_low", func(r map[string]any) {
			r["filter"] = map[string]any{"op": "exists", "field": "action"}
		}},
		{"health 룰에 판정이 없다", "sys.disk_low", func(r map[string]any) { delete(r, "health") }},
		{"periodic에 임계와 집계를 함께 둘 수 없다", "fw.mass_block_same_src", func(r map[string]any) {
			r["kind"] = "periodic"
			delete(r, "clear_filter")
			r["aggregation"] = map[string]any{"kind": "count"}
			r["condition"] = map[string]any{"column": "count", "op": "gt", "value": 10}
		}},
		{"심각도는 OCSF 이름(숫자 아님)", "sys.disk_low", func(r map[string]any) { r["severity"] = 4 }},
		{"unknown 심각도는 알람에 쓰지 않는다", "sys.disk_low", func(r map[string]any) { r["severity"] = "unknown" }},
		{"길이는 단위를 붙인다", "sys.disk_low", func(r map[string]any) { r["suppress"] = "900" }},
		{"룰 판 번호가 없다", "sys.disk_low", func(r map[string]any) { delete(r, "rule_version") }},
		{"장비 유형은 이름(대문자)으로", "fw.mass_block_same_src", func(r map[string]any) { r["applies_to"] = []any{"firewall"} }},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			r := load(tc.base)
			tc.mutate(r)
			if err := sch.Validate(r); err == nil {
				t.Error("통과했다. 거절해야 한다")
			}
		})
	}
	t.Run("periodic + 집계 판정은 통과한다", func(t *testing.T) {
		r := load("fw.mass_block_same_src")
		r["kind"] = "periodic"
		delete(r, "threshold")
		delete(r, "clear_filter")
		r["aggregation"] = map[string]any{
			"kind": "group_by", "fields": []any{"src_ip"},
			"metrics": []any{map[string]any{"op": "distinct_count", "field": "dst_ip", "alias": "targets"}},
			"limit":   100,
		}
		r["condition"] = map[string]any{"column": "targets", "op": "gte", "value": 50}
		r["evaluate_every"] = "1m"
		if err := sch.Validate(r); err != nil {
			t.Errorf("거절됐다: %v", err)
		}
	})
}

// ops-metrics 장비 조회 변경(alerting.md §4.9 #3)과 전송 지표 자리(forwarding.md §4.12)가 있다.
func TestS24OpsMetricsAdditions(t *testing.T) {
	doc := s19doc(t, "ops-metrics.yaml")
	op := doc.Paths.PathItems.GetOrZero("/internal/metrics").Get
	found := false
	for _, p := range op.Parameters {
		if p.Name == "devices_since" && p.In == "query" {
			found = true
		}
	}
	if !found {
		t.Error("/internal/metrics에 devices_since가 없다 — 로그 끊김 1초 판정(§4.2.4 #3)")
	}
	ingest := doc.Components.Schemas.GetOrZero("IngestMetrics").Schema()
	for _, f := range []string{"by_device_mode", "by_device_cursor"} {
		if ingest.Properties.GetOrZero(f) == nil {
			t.Errorf("IngestMetrics.%s가 없다", f)
		}
	}
	if doc.Components.Schemas.GetOrZero("ProcessMetrics").Schema().Properties.GetOrZero("forwarding") == nil {
		t.Error("ProcessMetrics.forwarding이 없다")
	}
	rule := doc.Components.Schemas.GetOrZero("ForwardRuleMetrics").Schema()
	for _, f := range []string{"state", "lag_records", "lag_seconds", "hold_ratio", "gaps", "disconnected_since", "e2e_latency_p95_ms"} {
		if rule.Properties.GetOrZero(f) == nil {
			t.Errorf("ForwardRuleMetrics.%s가 없다 (forwarding.md §4.12)", f)
		}
	}
}
