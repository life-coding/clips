package verify

// S33 계약 검사: 장비의 로그 유형 목록(docs/spec/ingest-config.md v3 §4.11~§4.19).
//
// 왜 테스트로 못 박나: 이 판은 구현(D9·H40·J47)이 따라오기 전에 새 칸을 **선택 칸**으로 더한다. 두 가지가 깨지기 쉽다.
//   - 새 칸이 실수로 required가 되면 지금 server·ingest·목 서버가 모두 계약을 어긴다(구현 전 판에서 CI가 깨진다).
//   - 상한(IC-N17)·고르기 키(§4.12)가 칸에서 빠지면 server가 강제할 근거가 사라진다.
// 구현이 끝나 옛 칸을 지울 때 이 시험의 "이관 중" 부분을 함께 고친다.

import (
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/pb33f/libopenapi/datamodel/high/base"
)

func s33schema(t *testing.T, file, name string) *base.Schema {
	t.Helper()
	doc := buildDoc(t, file)
	if doc == nil {
		t.Fatalf("%s: 모델을 만들 수 없다", file)
	}
	p := doc.Model.Components.Schemas.GetOrZero(name)
	if p == nil || p.Schema() == nil {
		t.Fatalf("%s#%s가 없다", file, name)
	}
	return p.Schema()
}

// TestS33NewFieldsAreOptional은 새 칸이 있고 아직 required가 아닌지 본다(구현 전 판).
func TestS33NewFieldsAreOptional(t *testing.T) {
	cases := []struct {
		file, schema string
		fields       []string
	}{
		{"device-registry.yaml", "DeviceSpec", []string{"log_type_ids", "use_device_type_log_types"}},
		{"device-registry.yaml", "Device", []string{"log_type_ids", "use_device_type_log_types", "effective_log_types", "log_kinds"}},
		{"device-registry.yaml", "DeviceTypeSpec", []string{"log_type_ids"}},
		{"device-registry.yaml", "DeviceType", []string{"log_types", "log_kinds"}},
		{"device-registry.yaml", "DeviceReceiveStatus", []string{"parse_failed_total", "parse_partial_total"}},
		{"log-onboarding.yaml", "ActivationRequest", []string{"attach"}},
		{"log-onboarding.yaml", "LogType", []string{"attachments", "kinds"}},
		{"log-onboarding.yaml", "MappingDocument", []string{"selection"}},
		{"ingest-config.yaml", "SnapshotDevice", []string{"log_type_ids"}},
		{"ops-metrics.yaml", "DeviceCounter", []string{"parse_failed_total", "parse_partial_total"}},
	}
	for _, c := range cases {
		s := s33schema(t, c.file, c.schema)
		for _, f := range c.fields {
			if s.Properties == nil || s.Properties.GetOrZero(f) == nil {
				t.Errorf("%s#%s.%s가 없다 (S33)", c.file, c.schema, f)
				continue
			}
			if contains(s.Required, f) {
				t.Errorf("%s#%s.%s가 required다 — 구현(D9·H40) 전에는 선택 칸이어야 한다", c.file, c.schema, f)
			}
		}
	}
}

// TestS33Limits는 목록 상한(IC-N17)이 스키마 숫자로 있는지 본다.
func TestS33Limits(t *testing.T) {
	cases := []struct {
		file, schema, field string
		want                int64
	}{
		{"device-registry.yaml", "DeviceSpec", "log_type_ids", 8},
		{"device-registry.yaml", "Device", "effective_log_types", 32},
		{"device-registry.yaml", "DeviceTypeLogTypes", "log_type_ids", 32},
		{"ingest-config.yaml", "SnapshotDevice", "log_type_ids", 32},
		{"log-onboarding.yaml", "SelectionKey", "when", 4},
	}
	for _, c := range cases {
		s := s33schema(t, c.file, c.schema)
		p := s.Properties.GetOrZero(c.field)
		if p == nil || p.Schema() == nil || p.Schema().MaxItems == nil {
			t.Errorf("%s#%s.%s에 maxItems가 없다", c.file, c.schema, c.field)
			continue
		}
		if got := *p.Schema().MaxItems; got != c.want {
			t.Errorf("%s#%s.%s maxItems = %d, 원하는 값 %d (IC-N17)", c.file, c.schema, c.field, got, c.want)
		}
	}
	// 줄 모양 조건은 §4.3.1과 같은 상한이다: 바이트 1~32, within 1~1024.
	sc := s33schema(t, "log-onboarding.yaml", "ShapeCondition")
	for _, f := range []string{"starts_with", "contains"} {
		p := sc.Properties.GetOrZero(f).Schema()
		if p.MaxLength == nil || *p.MaxLength != 32 {
			t.Errorf("ShapeCondition.%s maxLength가 32가 아니다", f)
		}
	}
	if w := sc.Properties.GetOrZero("within").Schema(); w.Maximum == nil || *w.Maximum != 1024 {
		t.Error("ShapeCondition.within 최대가 1024가 아니다")
	}
}

// TestS33AttachAndListPaths는 붙이기·장비 유형 목록 경로와 후보 장비 거르기가 있는지 본다.
func TestS33AttachAndListPaths(t *testing.T) {
	reg := buildDoc(t, "device-registry.yaml")
	item := reg.Model.Paths.PathItems.GetOrZero("/api/v1/device-types/{code}/log-types")
	if item == nil || item.Put == nil {
		t.Fatal("PUT /api/v1/device-types/{code}/log-types가 없다 (§4.19)")
	}
	if perm, ok := item.Put.Extensions.Get("x-permission"); !ok || !strings.Contains(perm.Value, "ingest:config:write") {
		t.Error("장비 유형 목록 편집의 x-permission이 ingest:config:write가 아니다 (§4.18)")
	}
	att := s33schema(t, "log-onboarding.yaml", "LogTypeAttach")
	scope := att.Properties.GetOrZero("scope").Schema()
	var got []string
	for _, e := range scope.Enum {
		got = append(got, e.Value)
	}
	for _, want := range []string{"device_type", "device", "none"} {
		if !contains(got, want) {
			t.Errorf("LogTypeAttach.scope에 %s가 없다 (IC-R25)", want)
		}
	}
	onb := buildDoc(t, "log-onboarding.yaml")
	list := onb.Model.Paths.PathItems.GetOrZero("/api/v1/ingest/candidates").Get
	found := false
	for _, p := range list.Parameters {
		if p.Name == "device_id" && p.In == "query" {
			found = true
		}
	}
	if !found {
		t.Error("listCandidates에 device_id 거르기가 없다 (IC-R28)")
	}
}

// TestS33ProblemTypesAreRegistered는 S33 계약이 쓰는 문제 유형이 common.yaml 등록부(info.description §1)에 있는지 본다.
// 등록부에 없으면 클라이언트가 type으로 가르는 분기(겹침 이유 보이기)의 근거가 없다 — S33 판이 빠뜨렸던 것(H40 남은 문제 1).
func TestS33ProblemTypesAreRegistered(t *testing.T) {
	common, err := os.ReadFile(filepath.Join(openapiDir(), "common.yaml"))
	if err != nil {
		t.Fatal(err)
	}
	for _, file := range []string{"device-registry.yaml", "log-onboarding.yaml", "ingest-config.yaml"} {
		raw, err := os.ReadFile(filepath.Join(openapiDir(), file))
		if err != nil {
			t.Fatal(err)
		}
		if !strings.Contains(string(raw), "data.ingest.selection-conflict") {
			t.Errorf("%s가 data.ingest.selection-conflict를 쓰지 않는다(S33 계약)", file)
		}
	}
	if !strings.Contains(string(common), "| `urn:problem:data.ingest.selection-conflict` | 409 |") {
		t.Error("common.yaml 등록부에 urn:problem:data.ingest.selection-conflict(409)가 없다")
	}
}
