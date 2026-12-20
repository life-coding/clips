package verify

import (
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"testing"

	"github.com/pb33f/libopenapi/datamodel/high/base"
	v3 "github.com/pb33f/libopenapi/datamodel/high/v3"
)

// section48은 docs/spec/ingest-config.md §4.8 API 목록의 줄마다 계약이 있어야 할 (파일, 경로, 메서드)다 (작업 S5).
//
// 명세 표를 그대로 옮겨 둔다. 표의 줄이 계약에서 빠지면 H9·D4·J11이 서로 다른 것을 만든다.
// `/api/v1/ingest/log-types*`·`candidates*`(J5 기존 줄)와 loadgen(H10 담당)은 기존 검사가 본다.
var section48 = []struct {
	file, path string
	methods    []string
}{
	{"device-registry.yaml", "/api/v1/devices", []string{"GET", "POST"}},
	{"device-registry.yaml", "/api/v1/devices/{deviceId}", []string{"GET", "PUT", "DELETE"}},
	{"device-registry.yaml", "/api/v1/devices/{deviceId}/tokens", []string{"POST"}},
	{"device-registry.yaml", "/api/v1/devices/{deviceId}/tokens/{tokenId}", []string{"DELETE"}},
	{"device-registry.yaml", "/api/v1/devices/unregistered", []string{"GET"}},
	{"device-registry.yaml", "/api/v1/devices/status", []string{"GET"}},
	{"ops-metrics.yaml", "/api/v1/ops/listeners", []string{"GET", "POST"}},
	{"ops-metrics.yaml", "/api/v1/ops/listeners/{listenerId}", []string{"GET", "PUT", "DELETE"}},
	{"ops-metrics.yaml", "/api/v1/ops/listeners/{listenerId}/test-logs", []string{"POST"}},
	{"device-registry.yaml", "/api/v1/device-types", []string{"GET", "POST"}},
	{"device-registry.yaml", "/api/v1/device-types/{code}", []string{"GET", "PUT", "DELETE"}},
	{"log-onboarding.yaml", "/api/v1/ingest/candidates/{candidateId}/quarantine", []string{"GET"}},
	{"log-onboarding.yaml", "/api/v1/ingest/candidates/{candidateId}/reprocess", []string{"POST"}},
	{"ingest-config.yaml", "/api/v1/ingest/config/revision", []string{"GET"}},
	{"ingest-config.yaml", "/internal/config/snapshot", []string{"GET"}},
	{"ingest-config.yaml", "/internal/config/applied", []string{"POST"}},
	{"ingest-config.yaml", "/internal/quarantine", []string{"GET"}},
	{"ingest-config.yaml", "/internal/quarantine/reprocess", []string{"POST"}},
	{"ops-metrics.yaml", "/internal/metrics", []string{"GET"}},
}

func operation(item *v3.PathItem, method string) *v3.Operation {
	switch method {
	case "GET":
		return item.Get
	case "POST":
		return item.Post
	case "PUT":
		return item.Put
	case "DELETE":
		return item.Delete
	}
	return nil
}

// TestSection48Coverage는 §4.8의 모든 줄이 계약에 있는지 본다. 내부 경로는 internal 태그와 루프백 server를 가져야 한다.
func TestSection48Coverage(t *testing.T) {
	models := map[string]*v3.Document{}
	for _, row := range section48 {
		doc, ok := models[row.file]
		if !ok {
			m := buildDoc(t, row.file)
			if m == nil {
				continue
			}
			doc = &m.Model
			models[row.file] = doc
		}
		item := doc.Paths.PathItems.GetOrZero(row.path)
		if item == nil {
			t.Errorf("%s: 경로 %s가 없다 (§4.8)", row.file, row.path)
			continue
		}
		for _, m := range row.methods {
			op := operation(item, m)
			if op == nil {
				t.Errorf("%s: %s %s가 없다 (§4.8)", row.file, m, row.path)
				continue
			}
			if strings.HasPrefix(row.path, "/internal/") {
				if !contains(op.Tags, "internal") {
					t.Errorf("%s %s에 internal 태그가 없다 (외부 노출 금지, ADR-0008)", m, row.path)
				}
				servers := op.Servers
				if len(servers) == 0 || !strings.Contains(servers[0].URL, "127.0.0.1") {
					t.Errorf("%s %s의 server가 루프백이 아니다", m, row.path)
				}
			}
		}
	}
}

// TestTestLogsLimits는 테스트 로그 상한(≤1,000건, ≤100 EPS)이 스키마에 숫자로 있는지 본다 (IC-R16, server 강제).
func TestTestLogsLimits(t *testing.T) {
	model := buildDoc(t, "ops-metrics.yaml")
	if model == nil {
		return
	}
	req := model.Model.Components.Schemas.GetOrZero("TestLogsRequest")
	if req == nil {
		t.Fatal("TestLogsRequest가 없다")
	}
	for field, max := range map[string]float64{"count": 1000, "eps": 100} {
		p := req.Schema().Properties.GetOrZero(field)
		if p == nil {
			t.Errorf("TestLogsRequest.%s가 없다", field)
			continue
		}
		s := p.Schema()
		if s.Maximum == nil || *s.Maximum != max {
			t.Errorf("TestLogsRequest.%s의 maximum이 %v가 아니다", field, max)
		}
		if s.Minimum == nil || *s.Minimum != 1 {
			t.Errorf("TestLogsRequest.%s의 minimum이 1이 아니다", field)
		}
	}
	// 보낼 곳을 요청으로 받지 않는다(임의 주소로 보내는 도구가 되지 않게).
	for _, f := range []string{"host", "port", "target", "address"} {
		if hasProperty(req, f) {
			t.Errorf("TestLogsRequest에 %s가 있다. 대상은 리스너 하나로 고정이다", f)
		}
	}
	post := model.Model.Paths.PathItems.GetOrZero("/api/v1/ops/listeners/{listenerId}/test-logs").Post
	if post.Responses.Codes.GetOrZero("202") == nil {
		t.Error("POST …/test-logs에 202가 없다")
	}
}

// TestDeviceTokenSecretOnlyOnIssue는 토큰 원문이 발급 응답에만 있는지 본다 (IC-N6).
func TestDeviceTokenSecretOnlyOnIssue(t *testing.T) {
	reg := buildDoc(t, "device-registry.yaml")
	cfg := buildDoc(t, "ingest-config.yaml")
	if reg == nil || cfg == nil {
		return
	}
	rs := reg.Model.Components.Schemas
	if !hasProperty(rs.GetOrZero("IssuedDeviceToken"), "token") {
		t.Error("IssuedDeviceToken에 token(원문)이 없다")
	}
	for _, name := range []string{"Device", "DeviceToken", "DeviceSpec"} {
		if hasProperty(rs.GetOrZero(name), "token") {
			t.Errorf("%s에 token(원문)이 있다. 원문은 발급 응답에만 있어야 한다", name)
		}
	}
	dev := cfg.Model.Components.Schemas.GetOrZero("SnapshotDevice")
	if hasProperty(dev, "token") || hasProperty(dev, "tokens") {
		t.Error("SnapshotDevice에 토큰 원문 칸이 있다. 스냅샷은 해시만 싣는다")
	}
	if !hasProperty(dev, "token_hashes") {
		t.Error("SnapshotDevice에 token_hashes가 없다")
	}
}

func maxItemsOf(t *testing.T, s *base.SchemaProxy, field string) int64 {
	t.Helper()
	p := s.Schema().Properties.GetOrZero(field)
	if p == nil || p.Schema() == nil || p.Schema().MaxItems == nil {
		return -1
	}
	return *p.Schema().MaxItems
}

// TestIngestConfigLimits는 IC-N3 상한이 스키마 숫자로 있는지 본다.
func TestIngestConfigLimits(t *testing.T) {
	cfg := buildDoc(t, "ingest-config.yaml")
	reg := buildDoc(t, "device-registry.yaml")
	if cfg == nil || reg == nil {
		return
	}
	snap := cfg.Model.Components.Schemas.GetOrZero("ConfigSnapshot")
	if snap == nil {
		t.Fatal("ConfigSnapshot이 없다")
	}
	for _, f := range []string{"revision", "listeners", "devices", "device_types", "log_types", "digest"} {
		if !contains(snap.Schema().Required, f) {
			t.Errorf("ConfigSnapshot.%s가 required가 아니다 (§4.5 스냅샷 내용)", f)
		}
	}
	for field, want := range map[string]int64{"devices": 10000, "listeners": 32, "log_types": 1024, "device_types": 1000} {
		if got := maxItemsOf(t, snap, field); got != want {
			t.Errorf("ConfigSnapshot.%s maxItems = %d, 원하는 값 %d (IC-N3)", field, got, want)
		}
	}
	keys := reg.Model.Components.Schemas.GetOrZero("MatchKeys")
	for _, f := range []string{"source_ips", "hostnames", "header_ids", "allowed_sources"} {
		if got := maxItemsOf(t, keys, f); got != 32 {
			t.Errorf("MatchKeys.%s maxItems = %d, 원하는 값 32 (장비당 식별 키 32개)", f, got)
		}
	}
	name := reg.Model.Components.Schemas.GetOrZero("DeviceSpec").Schema().Properties.GetOrZero("name").Schema()
	if name.MinLength == nil || *name.MinLength != 1 || name.MaxLength == nil || *name.MaxLength != 64 {
		t.Error("DeviceSpec.name이 1~64자가 아니다")
	}
	if !strings.Contains(cfg.Model.Info.Description, "# 상한 (IC-N3") {
		t.Error("ingest-config.yaml info에 상한 표(IC-N3)가 없다")
	}
}

// TestIngestRequiresDeviceToken은 HTTP 수집이 장비 토큰 없이 열리지 않는지 본다 (IC-R17).
func TestIngestRequiresDeviceToken(t *testing.T) {
	model := buildDoc(t, "ingest.yaml")
	if model == nil {
		return
	}
	for _, req := range model.Model.Security {
		if req == nil || req.Requirements == nil || req.Requirements.Len() == 0 {
			t.Error("ingest.yaml security에 인증 없음({})이 남아 있다")
			continue
		}
		// 값(스코프 목록)은 빈 배열이라 GetOrZero로는 있는지 알 수 없다. 키로 본다.
		for k := range req.Requirements.KeysFromOldest() {
			if k != "deviceToken" {
				t.Errorf("ingest.yaml security에 deviceToken이 아닌 요구 %s가 있다", k)
			}
		}
	}
	post := model.Model.Paths.PathItems.GetOrZero("/api/v1/ingest/raw").Post
	if post.Responses.Codes.GetOrZero("401") == nil {
		t.Error("POST /api/v1/ingest/raw에 401이 없다")
	}
	if strings.Contains(model.Model.Info.Description, "v0(PoC): **리스너 설정**") {
		t.Error("ingest.yaml에 리스너 설정으로 장비를 정한다는 옛 문구가 남아 있다")
	}
}

// TestS5MetricsCoverage는 IC-R11(IC-D13) 지표의 자리가 있는지 본다.
func TestS5MetricsCoverage(t *testing.T) {
	model := buildDoc(t, "ops-metrics.yaml")
	if model == nil {
		return
	}
	s := model.Model.Components.Schemas
	want := map[string][]string{
		"ModuleCounter":    {"parse_failed_total", "parse_partial_total"},
		"IngestMetrics":    {"by_device", "unregistered", "candidates", "quarantine"},
		"LatencyMetrics":   {"recv_p99_ms"},
		"ProcessMetrics":   {"config"},
		"PipelineSnapshot": {"databases", "config"},
		"IoMetrics":        {"retention_days", "oldest_event_time", "days_until_disk_full"},
		"QuarantineUsage":  {"bytes_used", "deleted_lines_total", "deleted_bytes_total", "dropped_total"},
		"DeviceCounter":    {"device_id", "eps", "last_received_at"},
	}
	for name, fields := range want {
		for _, f := range fields {
			if !hasProperty(s.GetOrZero(name), f) {
				t.Errorf("%s에 %s가 없다 (IC-R11)", name, f)
			}
		}
	}
	// 설명은 `$ref`의 형제라 해석한 스키마(Count)에서는 보이지 않는다. 원문에서 칸 바로 뒤의 설명을 본다.
	raw, err := os.ReadFile(filepath.Join(openapiDir(), "ops-metrics.yaml"))
	if err != nil {
		t.Fatal(err)
	}
	i := strings.Index(string(raw), "        quarantined_events_total:")
	if i < 0 || !strings.Contains(string(raw)[i:min(len(raw), i+400)], "처음 보는 로그 종류") {
		t.Error("quarantined_events_total의 뜻이 '처음 보는 로그 종류의 격리 보관'이 아니다 (S5)")
	}

	readme, err := os.ReadFile(filepath.Join(openapiDir(), "README.md"))
	if err != nil {
		t.Fatal(err)
	}
	for _, name := range []string{"`data.ingest.quarantine.used_bytes`", "`data.ingest.recv.p99_ms`", "`platform.db.status`", "`data.store.days_until_disk_full`"} {
		if !strings.Contains(string(readme), name) {
			t.Errorf("README §3 등록부에 %s가 없다", name)
		}
	}
}

// settingKey는 설명 안의 설정 키(`data.ingest.x`, `device.registry.x`, `platform.http.x`) 모양이다.
var settingKey = regexp.MustCompile("`((?:data|device|platform)\\.[a-z0-9_.]+)`")

// TestNoProductNameInSettingKeys는 S5 명세의 설정 키·문제 유형에 제품명이 없는지 본다 (ADR-0008, IC-N12).
func TestNoProductNameInSettingKeys(t *testing.T) {
	for _, name := range []string{"device-registry.yaml", "ingest-config.yaml", "ops-metrics.yaml", "ingest.yaml", "common.yaml"} {
		raw, err := os.ReadFile(filepath.Join(openapiDir(), name))
		if err != nil {
			t.Fatal(err)
		}
		for _, m := range settingKey.FindAllStringSubmatch(string(raw), -1) {
			if strings.Contains(m[1], "clips") {
				t.Errorf("%s: 설정 키 %s에 제품명이 있다", name, m[1])
			}
		}
		if strings.Contains(string(raw), "urn:problem:clips") {
			t.Errorf("%s: 문제 유형에 제품명이 있다", name)
		}
	}
}
