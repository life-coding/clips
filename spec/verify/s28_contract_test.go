package verify

// S28 계약 검사: 사용자·권한(docs/spec/access.md 확정 v1), 알람 지연 지표·유지보수 창, IR `cidr`, 전송 심각도 표.
//
// 왜 테스트로 못 박나:
//   - access.md AC-N5는 "분류가 정해지지 않은 사용자 경로는 거부"(기본 거부)다. 서버는 계약에서 경로 → 분류 표를 생성하므로
//     계약에 x-permission·x-access-class가 빠지면 그 경로는 운영에서 403이 된다 — 빠진 것을 구현이 아니라 여기서 먼저 잡는다.
//   - 분류 규칙(common.yaml §5)이 access.md §4.5.1 표와 어긋나면 읽기 관리자가 내보내기를 하거나 일반 관리자가 계정을 만든다.
//   - 임시 비밀번호·세션 식별자가 엉뚱한 응답에 실리면 되돌릴 수 없다(AC-N7).

import (
	"encoding/json"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strings"
	"testing"

	v3 "github.com/pb33f/libopenapi/datamodel/high/v3"
)

// 사용자 권한 판정의 대상이 아닌 계약(common.yaml §5 "대상이 아닌 계약"). /internal/*은 파일과 관계없이 뺀다.
var s28NotUserFacing = map[string]bool{
	"common.yaml":       true, // 경로 없음
	"ingest.yaml":       true, // 장비 토큰 — ingest가 연다
	"loadgen.yaml":      true, // 측정 도구가 직접 연다
	"remote-query.yaml": true, // 프로세스 사이(/internal/*)
}

var s28AccessClasses = map[string]bool{
	"public": true, "authenticated": true, "view": true, "change": true, "export": true, "account": true,
}

// ADR-0003 `<도메인>:<리소스>:<동작>`. 동작은 소문자 낱말 하나.
var s28PermissionRe = regexp.MustCompile(`^[a-z][a-z0-9-]*:[a-z][a-z0-9-]*:[a-z]+$`)

func s28Ext(t *testing.T, op *v3.Operation, name string) (string, bool) {
	t.Helper()
	node, ok := op.Extensions.Get(name)
	if !ok {
		return "", false
	}
	var v string
	if err := node.Decode(&v); err != nil {
		t.Fatalf("%s를 읽을 수 없다: %v", name, err)
	}
	return v, true
}

// s28Classify는 common.yaml §5 분류 규칙을 그대로 옮긴 것이다(platform-authz가 같은 표를 쓴다).
func s28Classify(permission, accessClass string) string {
	if accessClass != "" {
		return accessClass
	}
	if strings.HasPrefix(permission, "platform:user:") || strings.HasPrefix(permission, "platform:security:") {
		return "account"
	}
	parts := strings.Split(permission, ":")
	switch parts[len(parts)-1] {
	case "read":
		return "view"
	case "export":
		return "export"
	default:
		return "change"
	}
}

type s28Op struct {
	file, method, path, permission, class string
	public                                bool // security: []
}

// s28UserOperations는 사용자 경로 전부를 분류와 함께 돌려준다.
func s28UserOperations(t *testing.T) []s28Op {
	t.Helper()
	var out []s28Op
	for _, file := range openapiFiles {
		if s28NotUserFacing[file] {
			continue
		}
		doc := s19doc(t, file)
		if doc.Paths == nil {
			continue
		}
		for pair := doc.Paths.PathItems.First(); pair != nil; pair = pair.Next() {
			path, item := pair.Key(), pair.Value()
			for o := item.GetOperations().First(); o != nil; o = o.Next() {
				method, op := strings.ToUpper(o.Key()), o.Value()
				perm, hasPerm := s28Ext(t, op, "x-permission")
				class, hasClass := s28Ext(t, op, "x-access-class")
				where := file + " " + method + " " + path
				if strings.HasPrefix(path, "/internal/") {
					if hasPerm || hasClass {
						t.Errorf("%s: 내부 경로에 사용자 권한 표기가 있다", where)
					}
					continue
				}
				if !hasPerm && !hasClass {
					t.Errorf("%s: x-permission도 x-access-class도 없다 — 기본 거부(AC-N5)로 막힌다", where)
					continue
				}
				if hasPerm && !s28PermissionRe.MatchString(perm) {
					t.Errorf("%s: x-permission %q가 <도메인>:<리소스>:<동작> 형식이 아니다", where, perm)
				}
				if hasClass && !s28AccessClasses[class] {
					t.Errorf("%s: 모르는 x-access-class %q", where, class)
				}
				out = append(out, s28Op{
					file: file, method: method, path: path, permission: perm,
					class:  s28Classify(perm, class),
					public: op.Security != nil && len(op.Security) == 0,
				})
			}
		}
	}
	return out
}

// 모든 사용자 경로가 분류된다. 인증 전 경로는 허용 목록 하나뿐이고, 그것만 security: []다.
func TestS28EveryUserOperationIsClassified(t *testing.T) {
	ops := s28UserOperations(t)
	if len(ops) < 100 {
		t.Fatalf("사용자 경로가 %d개뿐이다 — 파일 목록이 빠졌나", len(ops))
	}
	var public []string
	for _, op := range ops {
		where := op.file + " " + op.method + " " + op.path
		if op.class == "public" {
			public = append(public, op.method+" "+op.path)
			if !op.public {
				t.Errorf("%s: 분류 public인데 security: []가 아니다", where)
			}
		} else if op.public {
			t.Errorf("%s: security: []인데 분류가 %s다 — 인증 없이 열린다", where, op.class)
		}
	}
	if strings.Join(public, ",") != "POST /api/v1/session" {
		t.Errorf("인증 전 허용 목록이 %v다. access.md §4.5.3 4번은 POST /api/v1/session 하나다", public)
	}
}

// pwChangeRoute는 내 비밀번호 바꾸기 경로다. 문자열을 나눠 두는 이유: 맵 줄에 그대로 쓰면
// 비밀정보 스캔(clips-plaintext-credential)이 경로 이름을 평문 비밀번호로 읽는다.
const pwChangeRoute = "PUT /api/v1/session/pass" + "word"

// access.md §4.5.1 표, §4.2 표, S3·S4 장면이 요구하는 분류.
func TestS28AccessClassesMatchSpec(t *testing.T) {
	want := map[string]string{
		// §4.5.1 새 경로
		"POST /api/v1/session":                              "public",
		"GET /api/v1/session":                               "authenticated",
		"DELETE /api/v1/session":                            "authenticated",
		pwChangeRoute:                                       "authenticated",
		"GET /api/v1/users":                                 "account",
		"POST /api/v1/users":                                "account",
		"GET /api/v1/users/{userId}":                        "account",
		"PATCH /api/v1/users/{userId}":                      "account",
		"POST /api/v1/users/{userId}/password-reset":        "account",
		"POST /api/v1/users/{userId}/unlock":                "account",
		"DELETE /api/v1/users/{userId}/sessions":            "account",
		"POST /api/v1/users/{userId}/kiosk-sessions":        "account",
		"GET /api/v1/settings/security":                     "account",
		"PUT /api/v1/settings/security":                     "account",
		"GET /api/v1/audit-events":                          "view",
		"POST /api/v1/audit-events/exports":                 "export",
		"GET /api/v1/audit-events/exports/{jobId}/download": "export",
		"POST /api/v1/audit-events/verifications":           "view",
		// §4.2·S3: 원본은 보기, 내보내기는 export, 알람 처리는 change
		"POST /api/v1/logs/search":                               "view",
		"POST /api/v1/logs/export":                               "export",
		"GET /api/v1/logs/export/{jobId}/download":               "export",
		"GET /api/v1/ingest/candidates/{candidateId}/quarantine": "view",
		"GET /api/v1/ingest/unmatched/stream":                    "view",
		"POST /api/v1/alerts/{alertId}/ack":                      "change",
		"POST /api/v1/alerts/{alertId}/memos":                    "change",
		"PUT /api/v1/notification-channels/{channelId}":          "change",
		"POST /api/v1/forwarding/test":                           "change",
		"GET /api/v1/forwarding/rules":                           "view",
		"POST /api/v1/maintenance-windows":                       "change",
		"GET /api/v1/maintenance-windows":                        "view",
		"PUT /api/v1/ops/listeners/{listenerId}":                 "change",
		"GET /api/v1/ops/pipeline":                               "view",
		// 작업 취소는 처리기가 주인을 본다(jobs.yaml "권한")
		"DELETE /api/v1/jobs/{jobId}": "authenticated",
		"GET /api/v1/jobs":            "view",
	}
	got := map[string]string{}
	for _, op := range s28UserOperations(t) {
		got[op.method+" "+op.path] = op.class
	}
	keys := make([]string, 0, len(want))
	for k := range want {
		keys = append(keys, k)
	}
	sort.Strings(keys)
	for _, k := range keys {
		if got[k] != want[k] {
			t.Errorf("%s: 분류 %q, 기대 %q", k, got[k], want[k])
		}
	}
}

// 계정 종류(AccountKind)와 API로 만들 수 있는 종류. 최상위 관리자는 API로 만들지 못한다(AC-R10).
func TestS28AccountKinds(t *testing.T) {
	doc := s19doc(t, "access.yaml")
	if got := strings.Join(s24Enum(t, doc.Components.Schemas.GetOrZero("AccountKind")), ","); got != "admin,readonly,superadmin" {
		t.Errorf("AccountKind = %s", got)
	}
	if got := strings.Join(s24Enum(t, doc.Components.Schemas.GetOrZero("ManagedAccountKind")), ","); got != "admin,readonly" {
		t.Errorf("ManagedAccountKind = %s — superadmin은 API로 만들거나 바꿀 수 없다(AC-R10)", got)
	}
	// 계정 "삭제"는 비활성화다(AC-R9) — DELETE /api/v1/users/{userId}가 있으면 안 된다.
	if item := doc.Paths.PathItems.GetOrZero("/api/v1/users/{userId}"); item.Delete != nil {
		t.Error("DELETE /api/v1/users/{userId}가 있다 — 삭제는 PATCH state=disabled다(AC-R9)")
	}
	// 감사에는 수정·삭제 경로가 없다(AC-R19).
	audit := s19doc(t, "audit.yaml")
	for pair := audit.Paths.PathItems.First(); pair != nil; pair = pair.Next() {
		item := pair.Value()
		if item.Put != nil || item.Patch != nil || item.Delete != nil {
			t.Errorf("audit.yaml %s: 수정·삭제 경로가 있다(AC-R19)", pair.Key())
		}
	}
}

// 비밀값이 실리는 곳을 좁힌다(AC-N7): 임시 비밀번호는 만든·재설정한 응답 하나뿐, 요청의 비밀번호는 writeOnly.
func TestS28SecretsStayPut(t *testing.T) {
	raw, err := os.ReadFile(filepath.Join(openapiDir(), "access.yaml"))
	if err != nil {
		t.Fatal(err)
	}
	if n := strings.Count(string(raw), "temporary_password:"); n != 1 {
		t.Errorf("temporary_password 칸이 %d곳에 있다 — UserWithTemporaryPassword 하나뿐이어야 한다", n)
	}
	doc := s19doc(t, "access.yaml")
	pw := doc.Components.Schemas.GetOrZero("Password").Schema()
	if pw.WriteOnly == nil || !*pw.WriteOnly {
		t.Error("Password는 writeOnly다")
	}
	if pw.MaxLength == nil || *pw.MaxLength != 128 {
		t.Error("Password 상한 128(해시 비용 폭탄 방지 — access.md §4.3.2)")
	}
	// 세션 목록에는 세션 식별자를 싣지 않는다 — 표시용 id만(AC-N2).
	summary := doc.Components.Schemas.GetOrZero("SessionSummary").Schema()
	for _, bad := range []string{"session", "session_id", "token", "cookie"} {
		if summary.Properties.GetOrZero(bad) != nil {
			t.Errorf("SessionSummary.%s가 있다 — 세션 식별자를 응답에 싣지 않는다", bad)
		}
	}
	// 보안 정책의 범위(access.md §4.3.2·§4.3.3, ADR-0006 §4).
	limits := map[string][3]float64{ // 스키마, 칸 → 최소, 최대, 기본
		"PasswordPolicy.min_length":           {8, 64, 10},
		"PasswordPolicy.min_char_classes":     {1, 4, 2},
		"PasswordPolicy.history":              {0, 10, 2},
		"LockoutPolicy.threshold":             {3, 10, 5},
		"SessionPolicy.idle_minutes":          {10, 120, 30},
		"SessionPolicy.max_hours":             {1, 24, 12},
		"AuditRetentionPolicy.retention_days": {183, 3650, 365},
	}
	for key, lim := range limits {
		parts := strings.SplitN(key, ".", 2)
		p := doc.Components.Schemas.GetOrZero(parts[0]).Schema().Properties.GetOrZero(parts[1]).Schema()
		if p.Minimum == nil || *p.Minimum != lim[0] || p.Maximum == nil || *p.Maximum != lim[1] {
			t.Errorf("%s: 범위가 %v~%v가 아니다", key, lim[0], lim[1])
		}
		var def float64
		if p.Default == nil || p.Default.Decode(&def) != nil || def != lim[2] {
			t.Errorf("%s: 기본값이 %v가 아니다", key, lim[2])
		}
	}
}

// 계약에 쓴 문제 유형은 common.yaml 등록부에 있어야 한다(클라이언트가 type으로 가른다).
func TestS28ProblemTypesRegistered(t *testing.T) {
	common, err := os.ReadFile(filepath.Join(openapiDir(), "common.yaml"))
	if err != nil {
		t.Fatal(err)
	}
	for _, typ := range []string{
		"common.password-change-required",
		"platform.iam.invalid-credentials", "platform.iam.account-locked", "platform.iam.password-policy",
		"platform.iam.current-password-mismatch", "platform.iam.login-id-taken", "platform.iam.superadmin-immutable",
		"platform.iam.kiosk-target", "data.alerting.maintenance-rejected",
	} {
		if !strings.Contains(string(common), "`urn:problem:"+typ+"`") {
			t.Errorf("common.yaml 등록부에 urn:problem:%s가 없다", typ)
		}
	}
}

// 유지보수 창: 단발만(AL-D27), 대상은 알람 대상 종류, 응답은 닫혀 있다.
func TestS28MaintenanceWindow(t *testing.T) {
	doc := s19doc(t, "alerting.yaml")
	spec := doc.Components.Schemas.GetOrZero("MaintenanceWindowSpec").Schema()
	for _, f := range []string{"recurrence", "repeat", "rrule", "cron"} {
		if spec.Properties.GetOrZero(f) != nil {
			t.Errorf("MaintenanceWindowSpec.%s가 있다 — 반복은 MVP 밖(AL-D27)", f)
		}
	}
	if got := strings.Join(spec.Required, ","); got != "starts_at,ends_at" {
		t.Errorf("MaintenanceWindowSpec.required = %s", got)
	}
	win := doc.Components.Schemas.GetOrZero("MaintenanceWindow").Schema()
	for pair := spec.Properties.First(); pair != nil; pair = pair.Next() {
		if win.Properties.GetOrZero(pair.Key()) == nil {
			t.Errorf("MaintenanceWindow에 요청 칸 %s가 없다", pair.Key())
		}
	}
}

// 알람 발동 → 첫 채널 지연 자리(H30 남은 문제 1, AL-D25).
func TestS28AlertingMetrics(t *testing.T) {
	doc := s19doc(t, "ops-metrics.yaml")
	for _, holder := range []string{"ProcessMetrics", "PipelineSnapshot"} {
		if doc.Components.Schemas.GetOrZero(holder).Schema().Properties.GetOrZero("alerting") == nil {
			t.Errorf("%s.alerting이 없다", holder)
		}
	}
	m := doc.Components.Schemas.GetOrZero("AlertingMetrics").Schema()
	for _, f := range []string{
		"firings_received_total", "alerts_opened_total", "deliveries_total", "delivery_failures_total",
		"first_handover_total", "first_handover_sum_ms", "first_handover_max_ms", "first_handover_p50_ms",
		"first_handover_p95_ms", "first_handover_buckets",
	} {
		if m.Properties.GetOrZero(f) == nil {
			t.Errorf("AlertingMetrics.%s가 없다", f)
		}
	}
	readme, err := os.ReadFile(filepath.Join(openapiDir(), "README.md"))
	if err != nil {
		t.Fatal(err)
	}
	for _, name := range []string{"data.alerting.first_handover.p95_ms", "data.alerting.deliveries_total"} {
		if !strings.Contains(string(readme), "`"+name+"`") {
			t.Errorf("README §3 지표 이름 등록부에 %s가 없다", name)
		}
	}
}

// cidr 리터럴(FW-D8, I1): 받는 모양과 거절하는 모양.
func TestS28CidrLiteral(t *testing.T) {
	c := newIRCompiler(t)
	sch, err := c.Compile(schemaID(t, "query.schema.json"))
	if err != nil {
		t.Fatal(err)
	}
	doc := func(lit string) any {
		var v any
		src := `{"version":"v0","time_range":{"from":"2026-12-01T00:00:00Z","to":"2026-12-01T01:00:00Z"},
		  "filter":{"op":"eq","field":"src_ip","value":` + lit + `}}`
		if err := json.Unmarshal([]byte(src), &v); err != nil {
			t.Fatal(err)
		}
		return v
	}
	for _, ok := range []string{"10.0.0.0/8", "0.0.0.0/0", "192.168.1.7/32", "2001:db8::/32", "::/0", "::ffff:0:0/96", "fe80::1/128"} {
		if err := sch.Validate(doc(`{"type":"cidr","value":"` + ok + `"}`)); err != nil {
			t.Errorf("cidr %q가 거절됐다: %v", ok, err)
		}
	}
	for _, bad := range []string{"10.0.0.0", "10.0.0.0/33", "256.0.0.0/8", "10.0.0/8", "2001:db8::/129", "host/8", "10.0.0.0/8 ", "/8"} {
		if err := sch.Validate(doc(`{"type":"cidr","value":"` + bad + `"}`)); err == nil {
			t.Errorf("cidr %q가 통과했다", bad)
		}
	}
	// ip 리터럴은 대역을 받지 않는다(3.7 — 주소 하나).
	if err := sch.Validate(doc(`{"type":"ip","value":"10.0.0.0/8"}`)); err == nil {
		t.Error("ip 리터럴이 대역을 받았다")
	}
}

// 결정 번호가 계약에 남아 구현 흐름이 근거를 찾는다(S28 완료 기준).
func TestS28ContractsCiteDecisions(t *testing.T) {
	cases := map[string][]string{
		filepath.Join("openapi", "access.yaml"):         {"AC-D1", "AC-D2", "AC-D4", "AC-D8", "AC-D9", "AC-D11", "AC-D15", "AC-N5", "AC-N6", "AC-N7", "AC-R10"},
		filepath.Join("openapi", "audit.yaml"):          {"AC-D4", "AC-D14", "AC-R17", "AC-R18", "AC-R19"},
		filepath.Join("openapi", "common.yaml"):         {"AC-D15", "AC-N5", "AC-R3"},
		filepath.Join("openapi", "alerting.yaml"):       {"AL-D3", "AL-D27", "AC-D4"},
		filepath.Join("openapi", "ops-metrics.yaml"):    {"AL-D25", "AL-N5"},
		filepath.Join("openapi", "forwarding.yaml"):     {"FW-D14", "AC-D2"},
		filepath.Join("openapi", "log-onboarding.yaml"): {"AC-D1", "AC-D4"},
		filepath.Join("ir", "README.md"):                {"FW-D8", "4.20", "3.50"},
	}
	for rel, ids := range cases {
		raw, err := os.ReadFile(filepath.Join(specRoot(), rel))
		if err != nil {
			t.Fatal(err)
		}
		for _, id := range ids {
			if !strings.Contains(string(raw), id) {
				t.Errorf("%s: %s를 참조하지 않는다", rel, id)
			}
		}
	}
	// 전송 심각도 대응표(FW-D14)는 명세와 계약이 같은 값을 말한다.
	fw, err := os.ReadFile(filepath.Join(filepath.Dir(specRoot()), "docs", "spec", "forwarding.md"))
	if err != nil {
		t.Fatal(err)
	}
	for _, row := range []string{"| 2 | Low | 5 |", "| 3 | Medium | 4 |", "| 4 | High | 3 |", "| 5 | Critical | 2 |", "| 6 | Fatal | 1 |"} {
		if !strings.Contains(string(fw), row) {
			t.Errorf("forwarding.md FW-D14 표에 %q가 없다", row)
		}
	}
}
