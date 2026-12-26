package verify

// FX11 계약 검사: 원본 보관 기간 설정(spec/openapi/system.yaml §7, mvp-goals ST-G3).
// 기계가 지킬 수 있는 결정만 본다 — 보기는 view, 바꾸기·미리 보기는 최상위 관리자만(줄이면 로그가 지워진다), 줄이기 확인 칸이 있다,
// 실제 보관 일수 칸이 있다, 보관 기간보다 일찍 지운 날을 세는 지표와 판정이 있다, 문제 유형이 등록부에 있다.

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestFX11RetentionRoutesClassified(t *testing.T) {
	want := map[string]string{
		"GET /api/v1/system/retention":          "view",
		"PUT /api/v1/system/retention":          "account",
		"POST /api/v1/system/retention/preview": "account",
	}
	for _, op := range s28UserOperations(t) {
		where := op.method + " " + op.path
		class, ok := want[where]
		if !ok {
			continue
		}
		delete(want, where)
		if op.file != "system.yaml" {
			t.Errorf("%s: %s에 있다 — system.yaml이어야 한다", where, op.file)
		}
		if op.class != class {
			t.Errorf("%s: 분류가 %s다 — %s여야 한다", where, op.class, class)
		}
	}
	for where := range want {
		t.Errorf("%s가 없다", where)
	}
}

func TestFX11RetentionSchemas(t *testing.T) {
	doc := s19doc(t, "system.yaml")
	schemas := doc.Components.Schemas
	for _, field := range []string{"group", "table", "retention_days", "default_days", "oldest_day", "retained_days"} {
		if !hasProperty(schemas.GetOrZero("LogRetention"), field) {
			t.Errorf("LogRetention에 %s가 없다", field)
		}
	}
	for _, field := range []string{"logs", "confirm_delete"} {
		if !hasProperty(schemas.GetOrZero("RetentionUpdate"), field) {
			t.Errorf("RetentionUpdate에 %s가 없다", field)
		}
	}
	for _, field := range []string{"keep_from_day", "delete_days", "delete_bytes", "delete_rows"} {
		if !hasProperty(schemas.GetOrZero("RetentionChange"), field) {
			t.Errorf("RetentionChange에 %s가 없다", field)
		}
	}
	days := schemas.GetOrZero("RetentionDays").Schema()
	if days.Minimum == nil || *days.Minimum != 1 || days.Maximum == nil || *days.Maximum != 3650 {
		t.Error("RetentionDays는 1~3650이다(system.yaml §7)")
	}
	// 롤업 보관은 보기만 한다 — 바꾸는 본문에 롤업 칸이 없다.
	if hasProperty(schemas.GetOrZero("RetentionUpdate"), "rollups") {
		t.Error("RetentionUpdate에 rollups가 있다 — 롤업 보관은 보기만 한다(system.yaml §7)")
	}
}

func TestFX11EarlyDeleteSignalAndProblems(t *testing.T) {
	ops := s19doc(t, "ops-metrics.yaml")
	if !hasProperty(ops.Components.Schemas.GetOrZero("IoMetrics"), "store_retention_early_deleted_days_total") {
		t.Error("IoMetrics에 store_retention_early_deleted_days_total이 없다")
	}
	readme, err := os.ReadFile(filepath.Join(openapiDir(), "..", "content", "README.md"))
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(string(readme), "| `store.retention_early_delete` |") {
		t.Error("spec/content/README.md 장애 판정 표에 store.retention_early_delete가 없다")
	}
	common, err := os.ReadFile(filepath.Join(openapiDir(), "common.yaml"))
	if err != nil {
		t.Fatal(err)
	}
	system, err := os.ReadFile(filepath.Join(openapiDir(), "system.yaml"))
	if err != nil {
		t.Fatal(err)
	}
	for _, typ := range []string{"data.retention.confirm-required", "data.retention.rejected"} {
		if !strings.Contains(string(common), "`urn:problem:"+typ+"`") {
			t.Errorf("common.yaml 등록부에 urn:problem:%s가 없다", typ)
		}
		if !strings.Contains(string(system), typ) {
			t.Errorf("system.yaml이 %s를 쓰지 않는다", typ)
		}
	}
}
