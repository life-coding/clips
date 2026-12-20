package verify

// S19 계약 검사: 권한 표기(ADR-0003), site_id 제약(ADR-0002), 작업·감사 계약(ADR-0007·0006).
//
// 왜 테스트로 못 박나: 이 셋은 "적어 두면 나중에 지킨다"가 아니라 **지금 어긋나 있던 것**이다.
//   - data-query.yaml의 x-permission이 0개였다 — 검색·통계가 ADR-0003의 대표 예시인데 표기가 없었다.
//   - device-registry.yaml이 site_id 검증을 약속하는데 검증이 없었다(어떤 uint32든 받았다).
//   - 확정 명세(SS-D17)가 비동기 내보내기를 요구하는데 계약에 작업 경로가 없었다.
// 다시 빠지면 테스트가 잡는다.

import (
	"strings"
	"testing"

	v3 "github.com/pb33f/libopenapi/datamodel/high/v3"
)

// s19doc은 명세 하나를 OpenAPI 3 모델의 문서로 돌려준다(openapi_test.go의 buildDoc을 쓴다).
func s19doc(t *testing.T, name string) *v3.Document {
	t.Helper()
	model := buildDoc(t, name)
	if model == nil {
		t.Fatalf("%s: 모델을 만들 수 없다", name)
	}
	return &model.Model
}

// 모든 연산에 x-permission이 있어야 하는 파일. /internal/*(프로세스 간)과 측정 도구는 뺀다.
var s19PermissionRequired = []string{
	"data-query.yaml",
	"audit.yaml",
}

func TestS19EveryOperationDeclaresPermission(t *testing.T) {
	for _, file := range s19PermissionRequired {
		doc := s19doc(t, file)
		if doc.Paths == nil {
			t.Fatalf("%s: paths가 없다", file)
		}
		for pair := doc.Paths.PathItems.First(); pair != nil; pair = pair.Next() {
			path, item := pair.Key(), pair.Value()
			for opPair := item.GetOperations().First(); opPair != nil; opPair = opPair.Next() {
				method, op := opPair.Key(), opPair.Value()
				perm, ok := op.Extensions.Get("x-permission")
				if !ok {
					t.Errorf("%s %s %s: x-permission이 없다 (ADR-0003)", file, strings.ToUpper(method), path)
					continue
				}
				var value string
				if err := perm.Decode(&value); err != nil {
					t.Errorf("%s %s %s: x-permission을 읽을 수 없다: %v", file, strings.ToUpper(method), path, err)
					continue
				}
				// ADR-0003 §1: <도메인>:<리소스>:<동작>
				if parts := strings.Split(value, ":"); len(parts) != 3 {
					t.Errorf("%s %s %s: x-permission %q가 <도메인>:<리소스>:<동작> 형식이 아니다", file, strings.ToUpper(method), path, value)
				} else {
					for i, part := range parts {
						if part == "" {
							t.Errorf("%s %s %s: x-permission %q의 %d번째 조각이 비었다", file, strings.ToUpper(method), path, value, i+1)
						}
					}
				}
			}
		}
	}
}

// 검색·통계·내보내기가 쓰는 권한을 못 박는다. 조회와 반출을 가르는 것이 요점이다(SS-N7).
func TestS19SearchAndExportPermissions(t *testing.T) {
	doc := s19doc(t, "data-query.yaml")
	want := map[string]map[string]string{
		"/api/v1/logs/search":                  {"post": "logs:event:read"},
		"/api/v1/stats/query":                  {"post": "logs:event:read"},
		"/api/v1/logs/export":                  {"post": "logs:event:export"},
		"/api/v1/logs/export/{jobId}/download": {"get": "logs:event:export"},
	}
	for path, methods := range want {
		item, ok := doc.Paths.PathItems.Get(path)
		if !ok {
			t.Errorf("data-query.yaml: 경로 %s가 없다", path)
			continue
		}
		for method, wantPerm := range methods {
			op := s19operation(item, method)
			if op == nil {
				t.Errorf("data-query.yaml %s: %s 연산이 없다", path, method)
				continue
			}
			ext, ok := op.Extensions.Get("x-permission")
			if !ok {
				t.Errorf("data-query.yaml %s %s: x-permission이 없다", strings.ToUpper(method), path)
				continue
			}
			var got string
			_ = ext.Decode(&got)
			if got != wantPerm {
				t.Errorf("data-query.yaml %s %s: x-permission %q, 기대 %q", strings.ToUpper(method), path, got, wantPerm)
			}
		}
	}
}

func s19operation(item *v3.PathItem, method string) *v3.Operation {
	switch method {
	case "get":
		return item.Get
	case "post":
		return item.Post
	case "delete":
		return item.Delete
	default:
		return nil
	}
}

// 읽기 권한으로 내보낼 수 없어야 한다 — 조회와 반출은 다른 통제다(ADR-0003 §1, SS-N7).
func TestS19ExportPermissionDiffersFromRead(t *testing.T) {
	doc := s19doc(t, "data-query.yaml")
	read := s19permissionOf(t, doc, "/api/v1/logs/search", "post")
	export := s19permissionOf(t, doc, "/api/v1/logs/export", "post")
	if read == export {
		t.Errorf("검색과 내보내기가 같은 권한 %q을 쓴다. 읽을 수 있다고 반출할 수 있는 것은 아니다", read)
	}
}

func s19permissionOf(t *testing.T, doc *v3.Document, path, method string) string {
	t.Helper()
	item, ok := doc.Paths.PathItems.Get(path)
	if !ok {
		t.Fatalf("경로 %s가 없다", path)
	}
	op := s19operation(item, method)
	if op == nil {
		t.Fatalf("%s %s 연산이 없다", method, path)
	}
	ext, ok := op.Extensions.Get("x-permission")
	if !ok {
		t.Fatalf("%s %s: x-permission이 없다", method, path)
	}
	var value string
	_ = ext.Decode(&value)
	return value
}

// 작업 상태는 ADR-0007 §결정 1 그대로여야 한다. partially_succeeded가 빠지면 SS-D16(1 GiB에서 끊김)을 표현할 수 없다.
func TestS19JobStatesMatchAdr0007(t *testing.T) {
	doc := s19doc(t, "jobs.yaml")
	schema, ok := doc.Components.Schemas.Get("JobState")
	if !ok {
		t.Fatal("jobs.yaml: JobState 스키마가 없다")
	}
	got := map[string]bool{}
	for _, e := range schema.Schema().Enum {
		got[strings.Trim(e.Value, `"`)] = true
	}
	// "cancelled"(영국식)는 ADR-0007 §결정 1이 정한 **계약 값**이라 철자를 바꿀 수 없다.
	// 바꾸면 jobs.yaml·DB 제약·Java enum과 어긋난다.
	//nolint:misspell // 계약 값이다
	for _, want := range []string{"pending", "running", "succeeded", "partially_succeeded", "failed", "cancelled"} {
		if !got[want] {
			t.Errorf("jobs.yaml JobState에 %q가 없다 (ADR-0007 §결정 1)", want)
		}
	}
}

// 내보내기 결과는 끊김과 이어받기를 담아야 한다(SS-D16), 만료 시각도(SS-D18).
func TestS19ExportResultCarriesTruncationAndExpiry(t *testing.T) {
	doc := s19doc(t, "jobs.yaml")
	schema, ok := doc.Components.Schemas.Get("ExportJobResult")
	if !ok {
		t.Fatal("jobs.yaml: ExportJobResult 스키마가 없다")
	}
	props := schema.Schema().Properties
	for _, want := range []string{"bytes", "truncated", "resume_from", "download_expires_at", "range_clamped"} {
		if _, ok := props.Get(want); !ok {
			t.Errorf("jobs.yaml ExportJobResult에 %q가 없다", want)
		}
	}
	required := map[string]bool{}
	for _, r := range schema.Schema().Required {
		required[r] = true
	}
	for _, want := range []string{"bytes", "truncated", "download_expires_at"} {
		if !required[want] {
			t.Errorf("jobs.yaml ExportJobResult: %q가 required가 아니다", want)
		}
	}
}

// 감사 이벤트의 동작은 권한 문자열과 같은 형식이어야 한다 — 그래야 권한과 감사가 어긋날 수 없다(ADR-0006 §결정 1).
func TestS19AuditEventShape(t *testing.T) {
	doc := s19doc(t, "audit.yaml")
	schema, ok := doc.Components.Schemas.Get("AuditEvent")
	if !ok {
		t.Fatal("audit.yaml: AuditEvent 스키마가 없다")
	}
	props := schema.Schema().Properties
	for _, want := range []string{"id", "occurred_at", "actor", "action", "target", "scope", "outcome", "change", "request_id", "job_id"} {
		if _, found := props.Get(want); !found {
			t.Errorf("audit.yaml AuditEvent에 %q가 없다 (ADR-0006 §결정 1)", want)
		}
	}

	// 거부(denied)를 실패(failure)와 가른다 — 권한이 없어 막힌 것과 하다가 실패한 것은 보안상 뜻이 다르다.
	outcome, ok := doc.Components.Schemas.Get("AuditOutcome")
	if !ok {
		t.Fatal("audit.yaml: AuditOutcome 스키마가 없다")
	}
	got := map[string]bool{}
	for _, e := range outcome.Schema().Enum {
		got[strings.Trim(e.Value, `"`)] = true
	}
	for _, want := range []string{"success", "failure", "denied"} {
		if !got[want] {
			t.Errorf("audit.yaml AuditOutcome에 %q가 없다", want)
		}
	}
}

// 감사로그에는 고치는 경로가 없어야 한다(ADR-0006 §결정 4). 빠뜨린 것이 아니라 결정이다.
func TestS19AuditHasNoMutationPaths(t *testing.T) {
	doc := s19doc(t, "audit.yaml")
	for pair := doc.Paths.PathItems.First(); pair != nil; pair = pair.Next() {
		path, item := pair.Key(), pair.Value()
		if item.Put != nil || item.Patch != nil || item.Delete != nil {
			t.Errorf("audit.yaml %s: 감사로그는 추가만 가능하다 — PUT·PATCH·DELETE를 두지 않는다", path)
		}
	}
}

// site_id 제약이 계약 설명에 남아 있어야 한다. 구현(H27)이 이것을 근거로 0만 받는다.
func TestS19SiteIdRestrictedToZero(t *testing.T) {
	doc := s19doc(t, "device-registry.yaml")
	schema, ok := doc.Components.Schemas.Get("SiteId")
	if !ok {
		t.Fatal("device-registry.yaml: SiteId 스키마가 없다")
	}
	description := schema.Schema().Description
	if !strings.Contains(description, "`0`만") {
		t.Errorf("device-registry.yaml SiteId: 온프레미스에서 0만 받는다는 제약이 설명에 없다.\n설명: %s", description)
	}
	if !strings.Contains(description, "unknown-reference") {
		t.Error("device-registry.yaml SiteId: 어긋날 때의 오류 코드가 설명에 없다")
	}
}
