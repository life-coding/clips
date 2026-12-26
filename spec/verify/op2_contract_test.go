package verify

// OP2 계약 검사: 시스템 정보·설정 백업·복원(spec/openapi/system.yaml, docs/spec/operations.md 확정 v1 §4.6·§4.8).
// 기계가 지킬 수 있는 결정만 본다 — 백업 경로는 최상위 관리자만, 백업 암호는 쓰기 전용·12~128자, 시스템 시간대 칸이 있다,
// 감사 기록은 범위에 없다(OP-Q10), 문제 유형이 등록부에 있다.

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// 백업은 모든 계정의 비밀번호 해시와 채널·전송 비밀 값을 담는다 — 목록까지 account(최상위 관리자)다(system.yaml §6).
func TestOP2BackupRoutesAreAccountOnly(t *testing.T) {
	var seen int
	for _, op := range s28UserOperations(t) {
		if op.file != "system.yaml" {
			continue
		}
		seen++
		where := op.method + " " + op.path
		if strings.HasPrefix(op.path, "/api/v1/system/backups") || op.path == "/api/v1/system/restore" {
			if op.class != "account" {
				t.Errorf("%s: 분류가 %s다 — 백업·복원은 account만", where, op.class)
			}
			continue
		}
		if where == "GET /api/v1/system/info" && op.class != "view" {
			t.Errorf("%s: 분류가 %s다 — 시스템 정보는 view", where, op.class)
		}
	}
	// 8 = 정보 1 + 백업·복원 7. 원본 보관 기간 3개(FX11)는 fx11_contract_test.go가 분류를 본다.
	if seen != 11 {
		t.Errorf("system.yaml 사용자 연산이 %d개다(11개를 기대)", seen)
	}
}

func TestOP2BackupPasswordIsWriteOnly(t *testing.T) {
	doc := s19doc(t, "system.yaml")
	pw := doc.Components.Schemas.GetOrZero("BackupPassword").Schema()
	if pw.WriteOnly == nil || !*pw.WriteOnly {
		t.Error("BackupPassword는 writeOnly다(응답에 나오지 않는다)")
	}
	if pw.MinLength == nil || *pw.MinLength != 12 || pw.MaxLength == nil || *pw.MaxLength != 128 {
		t.Error("BackupPassword는 12~128자다(operations.md §4.6.3, 키 유도 비용 폭탄 방지)")
	}
	// 응답 스키마에 암호 칸이 없다.
	for _, name := range []string{"Backup", "BackupListResponse", "RestoreReport", "SystemInfo"} {
		schema := doc.Components.Schemas.GetOrZero(name).Schema()
		for _, bad := range []string{"password", "secret", "key"} {
			if schema.Properties.GetOrZero(bad) != nil {
				t.Errorf("%s.%s가 있다 — 응답에 비밀을 싣지 않는다", name, bad)
			}
		}
	}
}

// J40이 요청한 시스템 시간대 칸(report.md RP-N9)과 operations.md §4.8의 운영 정보 칸.
func TestOP2SystemInfoFields(t *testing.T) {
	doc := s19doc(t, "system.yaml")
	info := doc.Components.Schemas.GetOrZero("SystemInfo").Schema()
	for _, field := range []string{"version", "profile", "journal_mode", "time_zone", "server_time", "last_backup", "last_upgrade"} {
		if info.Properties.GetOrZero(field) == nil {
			t.Errorf("SystemInfo.%s가 없다", field)
		}
	}
	zone := doc.Components.Schemas.GetOrZero("SystemTimeZone").Schema()
	for _, field := range []string{"id", "utc_offset"} {
		if zone.Properties.GetOrZero(field) == nil {
			t.Errorf("SystemTimeZone.%s가 없다", field)
		}
	}
	outcome := doc.Components.Schemas.GetOrZero("UpgradeResult").Schema().Properties.GetOrZero("outcome").Schema()
	var values []string
	for _, v := range outcome.Enum {
		values = append(values, v.Value)
	}
	if strings.Join(values, ",") != "succeeded,rolled_back,failed" {
		t.Errorf("UpgradeResult.outcome = %v", values)
	}
}

// 감사 기록은 백업·복원 범위가 아니다(OP-Q10 ①). 계약 문구가 그 결정을 적고 있어야 한다.
func TestOP2AuditExcludedAndProblemsRegistered(t *testing.T) {
	raw, err := os.ReadFile(filepath.Join(openapiDir(), "system.yaml"))
	if err != nil {
		t.Fatal(err)
	}
	text := string(raw)
	for _, want := range []string{"감사 기록(OP-Q10)", "OP-Q7", "AES-256-GCM", "600,000회"} {
		if !strings.Contains(text, want) {
			t.Errorf("system.yaml에 %q가 없다", want)
		}
	}
	common, err := os.ReadFile(filepath.Join(openapiDir(), "common.yaml"))
	if err != nil {
		t.Fatal(err)
	}
	for _, typ := range []string{"platform.backup.password-policy", "platform.backup.invalid-file",
		"platform.backup.wrong-password-or-corrupt", "platform.backup.incompatible"} {
		if !strings.Contains(string(common), "`urn:problem:"+typ+"`") {
			t.Errorf("common.yaml 등록부에 urn:problem:%s가 없다", typ)
		}
		if !strings.Contains(text, typ) {
			t.Errorf("system.yaml이 %s를 쓰지 않는다", typ)
		}
	}
}
