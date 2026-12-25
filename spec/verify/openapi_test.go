package verify

import (
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/pb33f/libopenapi"
	"github.com/pb33f/libopenapi/datamodel"
	"github.com/pb33f/libopenapi/datamodel/high/base"
	v3 "github.com/pb33f/libopenapi/datamodel/high/v3"
)

// spec/openapi의 명세 파일. common.yaml은 path가 없는 공통 조각 모음이다.
var openapiFiles = []string{
	"common.yaml",
	"data-query.yaml",
	"ops-metrics.yaml",
	"ingest.yaml",
	// S2: 저장소 프로세스의 내부 조회 API (원격 QueryEngine)
	"remote-query.yaml",
	// J5: 로그 유형 등록(수신 설정) API 초안
	"log-onboarding.yaml",
	// B3: 부하 생성 도구 단독 실행 API 초안
	"loadgen.yaml",
	// S5: 장비 대장, 수신 설정 스냅샷·리비전·격리 보관 (docs/spec/ingest-config.md §4.8)
	"device-registry.yaml",
	"ingest-config.yaml",
	// S6: 보안 콘텐츠 화면·위젯 정의 (docs/spec/security-content.md §4.6)
	"content.yaml",
	// S19: 작업 실행(ADR-0007)과 감사로그(ADR-0006) — platform 계층 계약
	"jobs.yaml",
	"audit.yaml",
	// S24: 알람(docs/spec/alerting.md 확정 v2)과 로그 전송(docs/spec/forwarding.md 확정 v1)
	"alerting.yaml",
	"forwarding.yaml",
	// S28: 사용자·세션·보안 정책 (docs/spec/access.md 확정 v1)
	"access.yaml",
	// H38: 보고서 생성·이력·받기·예약 (docs/spec/report.md 확정 v1 §4.8)
	"reports.yaml",
	// OP2: 시스템 정보·설정 백업·복원 (docs/spec/operations.md 확정 v1 §4.6·§4.8, 작업 후보 T3)
	"system.yaml",
}

// F4가 빠뜨리면 안 되는 엔드포인트. 작업 문서 §3, §3-1의 목록이다.
var requiredPaths = map[string][]string{
	"data-query.yaml": {
		"/api/v1/logs/search",
		"/api/v1/stats/query",
		"/api/v1/query/compare",
		"/api/v1/logs/fields",
		// S1: 검색 화면의 사전·프리셋 (docs/ui/search.md §4.2 G2·G3)
		"/api/v1/logs/presets",
		"/api/v1/dictionaries",
		"/api/v1/dictionaries/{name}",
		// S19: 원본 내보내기 (SS-R17, SS-D17 — 언제나 작업이다)
		"/api/v1/logs/export",
		"/api/v1/logs/export/{jobId}/download",
	},
	"jobs.yaml": {
		"/api/v1/jobs",
		"/api/v1/jobs/{jobId}",
	},
	"audit.yaml": {
		"/api/v1/audit-events",
		// S28: 감사 CSV·무결성 검사 (access.md §4.5.1)
		"/api/v1/audit-events/exports",
		"/api/v1/audit-events/exports/{jobId}/download",
		"/api/v1/audit-events/verifications",
	},
	// S28: access.md §4.5.1
	"access.yaml": {
		"/api/v1/session",
		"/api/v1/session/password",
		"/api/v1/users",
		"/api/v1/users/{userId}",
		"/api/v1/users/{userId}/password-reset",
		"/api/v1/users/{userId}/unlock",
		"/api/v1/users/{userId}/sessions",
		"/api/v1/users/{userId}/kiosk-sessions",
		"/api/v1/settings/security",
	},
	// H38: docs/spec/report.md §4.8 (사용자 템플릿 경로는 다음 판)
	"reports.yaml": {
		"/api/v1/reports/runs",
		"/api/v1/reports/runs/{runId}",
		"/api/v1/reports/runs/{runId}/files/{format}",
		"/api/v1/reports/runs/{runId}/retry",
		"/api/v1/reports/runs/{runId}/deliveries",
		"/api/v1/reports/schedules",
		"/api/v1/reports/schedules/{scheduleId}",
		"/api/v1/reports/schedules/{scheduleId}/test",
		"/api/v1/reports/schedule-tests",
	},
	// OP2: operations.md §5 T3(백업 API)·T12(시스템 정보)
	"system.yaml": {
		"/api/v1/system/info",
		"/api/v1/system/backups",
		"/api/v1/system/backups/uploads",
		"/api/v1/system/backups/{backupId}",
		"/api/v1/system/backups/{backupId}/file",
		"/api/v1/system/restore",
	},
	"ingest.yaml": {
		"/api/v1/ingest/raw",
	},
	"remote-query.yaml": {
		"/internal/query/search",
		"/internal/query/aggregate",
		"/internal/query/count",
		"/internal/query/engine",
	},
	"log-onboarding.yaml": {
		"/api/v1/ingest/candidates",
		"/api/v1/ingest/unmatched/stream",
		"/api/v1/ingest/suggestion",
		"/api/v1/ingest/ocsf/classes",
		"/api/v1/ingest/log-types",
		"/api/v1/ingest/log-types/{logTypeId}/draft",
		"/api/v1/ingest/log-types/{logTypeId}/versions",
		"/api/v1/ingest/mapping-preview",
		"/api/v1/ingest/log-types/{logTypeId}/activations",
		// S5: 격리 보관 원본·재처리 (docs/spec/ingest-config.md §4.10)
		"/api/v1/ingest/candidates/{candidateId}/quarantine",
		"/api/v1/ingest/candidates/{candidateId}/reprocess",
	},
	"device-registry.yaml": {
		"/api/v1/devices",
		"/api/v1/devices/{deviceId}",
		"/api/v1/devices/{deviceId}/tokens",
		"/api/v1/devices/{deviceId}/tokens/{tokenId}",
		"/api/v1/devices/unregistered",
		"/api/v1/devices/status",
		"/api/v1/device-types",
		"/api/v1/device-types/{code}",
	},
	"ingest-config.yaml": {
		"/internal/config/snapshot",
		"/internal/config/applied",
		"/api/v1/ingest/config/revision",
		"/internal/quarantine",
		"/internal/quarantine/reprocess",
	},
	"loadgen.yaml": {
		"/api/v1/loadgen/info",
		"/api/v1/loadgen/catalog",
		"/api/v1/loadgen/targets",
		"/api/v1/loadgen/templates",
		"/api/v1/loadgen/templates/preview",
		"/api/v1/loadgen/scenarios",
		"/api/v1/loadgen/scenarios/validate",
		"/api/v1/loadgen/runs",
		"/api/v1/loadgen/runs/current",
		"/api/v1/loadgen/runs/{runId}/report",
		"/api/v1/loadgen/runs/{runId}/verify",
	},
	// S24: alerting.md §4.9, forwarding.md §4.13
	"alerting.yaml": {
		"/api/v1/alerts",
		"/api/v1/alerts/{alertId}",
		"/api/v1/alerts/{alertId}/ack",
		"/api/v1/alerts/{alertId}/assign",
		"/api/v1/alerts/{alertId}/resolve",
		"/api/v1/alerts/{alertId}/reopen",
		"/api/v1/alerts/{alertId}/memos",
		"/api/v1/alert-rules",
		"/api/v1/alert-rules/{ruleId}",
		"/api/v1/alert-rules/{ruleId}/override",
		"/api/v1/alert-rules/preview",
		"/api/v1/notification-channels",
		"/api/v1/notification-channels/{channelId}",
		"/api/v1/notification-channels/{channelId}/test",
		// S28: 유지보수 창 (AL-R4)
		"/api/v1/maintenance-windows",
		"/api/v1/maintenance-windows/{windowId}",
		"/internal/alerting/rules/snapshot",
		"/internal/alerting/firings",
		"/internal/alerting/state",
	},
	"forwarding.yaml": {
		"/api/v1/forwarding/rules",
		"/api/v1/forwarding/rules/{ruleId}",
		"/api/v1/forwarding/rules/{ruleId}/enable",
		"/api/v1/forwarding/rules/{ruleId}/disable",
		"/api/v1/forwarding/preview",
		"/api/v1/forwarding/test",
		"/api/v1/forwarding/status",
		"/internal/forwarding/snapshot",
		"/internal/forwarding/applied",
		"/internal/forwarding/preview",
		"/internal/forwarding/test",
	},
	"content.yaml": {
		"/api/v1/content/boards",
		"/api/v1/content/boards/{boardId}",
	},
	"ops-metrics.yaml": {
		"/internal/metrics",
		"/api/v1/ops/pipeline",
		"/api/v1/ops/pipeline/stream",
		"/api/v1/ops/listeners",
		"/api/v1/ops/listeners/{listenerId}",
		"/api/v1/ops/listeners/{listenerId}/test-logs",
		"/api/v1/ops/loadgen",
	},
}

func openapiDir() string { return filepath.Join(specRoot(), "openapi") }

// buildDoc은 명세 하나를 읽어 OpenAPI 3 모델로 만든다.
//
// 파일 사이의 $ref(common.yaml#/...)를 풀기 위해 BasePath를 명세 디렉터리로 둔다.
// 원격 참조는 막는다: 단위 테스트는 네트워크에 의존하지 않는다 (AGENTS.md §6).
func buildDoc(t *testing.T, name string) *libopenapi.DocumentModel[v3.Document] {
	t.Helper()
	raw, err := os.ReadFile(filepath.Join(openapiDir(), name))
	if err != nil {
		t.Fatalf("%s: 읽을 수 없다: %v", name, err)
	}

	doc, err := libopenapi.NewDocumentWithConfiguration(raw, &datamodel.DocumentConfiguration{
		BasePath:              openapiDir(),
		AllowFileReferences:   true,
		AllowRemoteReferences: false,
	})
	if err != nil {
		t.Fatalf("%s: 파싱 실패: %v", name, err)
	}

	model, err := doc.BuildV3Model()
	if err != nil {
		// 해석되지 않은 $ref도 여기로 온다.
		t.Errorf("%s: 모델 생성 실패:\n%v", name, err)
		return nil
	}
	return model
}

// TestOpenAPIParses는 명세 세 개가 파싱되고 $ref가 모두 해석되는지 본다.
// BuildV3Model은 해석되지 않은 $ref를 오류로 돌려준다.
func TestOpenAPIParses(t *testing.T) {
	for _, name := range openapiFiles {
		t.Run(name, func(t *testing.T) {
			model := buildDoc(t, name)
			if model == nil {
				return
			}
			if got := model.Model.Version; !strings.HasPrefix(got, "3.1") {
				t.Errorf("openapi 버전이 %q다. 3.1을 쓴다", got)
			}
			if model.Model.Info == nil || model.Model.Info.Title == "" {
				t.Error("info.title이 없다")
			}
		})
	}
}

// TestOpenAPIRefsResolve는 해석되지 않은 참조가 남아 있지 않은지 직접 확인한다.
// Rolodex는 파일 사이의 참조를 모아 두고, 풀지 못한 것을 따로 보고한다.
func TestOpenAPIRefsResolve(t *testing.T) {
	for _, name := range openapiFiles {
		t.Run(name, func(t *testing.T) {
			raw, err := os.ReadFile(filepath.Join(openapiDir(), name))
			if err != nil {
				t.Fatal(err)
			}
			doc, err := libopenapi.NewDocumentWithConfiguration(raw, &datamodel.DocumentConfiguration{
				BasePath:              openapiDir(),
				AllowFileReferences:   true,
				AllowRemoteReferences: false,
			})
			if err != nil {
				t.Fatalf("파싱 실패: %v", err)
			}
			if _, err := doc.BuildV3Model(); err != nil {
				t.Errorf("모델 생성 오류:\n%v", err)
				return
			}
			if r := doc.GetRolodex(); r != nil {
				if errs := r.GetCaughtErrors(); len(errs) > 0 {
					for _, e := range errs {
						t.Errorf("참조 해석 오류: %v", e)
					}
				}
			}
		})
	}
}

// TestOpenAPIHasRequiredPaths는 작업 문서가 요구한 엔드포인트가 모두 있는지 본다.
// 측정값 비교(J, I)가 이 경로들에 매여 있으므로 빠지면 안 된다.
func TestOpenAPIHasRequiredPaths(t *testing.T) {
	for name, want := range requiredPaths {
		t.Run(name, func(t *testing.T) {
			model := buildDoc(t, name)
			if model == nil {
				return
			}
			if model.Model.Paths == nil {
				t.Fatal("paths가 없다")
			}
			for _, p := range want {
				if model.Model.Paths.PathItems.GetOrZero(p) == nil {
					t.Errorf("경로 %s가 없다", p)
				}
			}
		})
	}
}

// TestSearchMetaHasMeasurements는 저장소 비교에 필요한 측정값이 응답 스키마에 있는지 본다.
// F4 작업 문서가 명시적으로 요구한 항목이다.
func TestSearchMetaHasMeasurements(t *testing.T) {
	model := buildDoc(t, "data-query.yaml")
	if model == nil {
		return
	}
	schemas := model.Model.Components.Schemas

	searchMeta := schemas.GetOrZero("SearchMeta")
	if searchMeta == nil {
		t.Fatal("SearchMeta 스키마가 없다")
	}
	for _, field := range []string{"engine", "took_ms", "scanned_rows", "returned_rows"} {
		if !hasProperty(searchMeta, field) {
			t.Errorf("SearchMeta에 %s가 없다", field)
		}
	}

	// 통계는 롤업 사용 여부가 더 필요하다.
	statsMeta := schemas.GetOrZero("StatsMeta")
	if statsMeta == nil {
		t.Fatal("StatsMeta 스키마가 없다")
	}
	for _, field := range []string{"engine", "took_ms", "from_rollup"} {
		if !hasProperty(statsMeta, field) {
			t.Errorf("StatsMeta에 %s가 없다", field)
		}
	}
}

// hasProperty는 스키마와 그 allOf 가지를 훑어 속성이 있는지 본다.
//
// 스키마를 `allOf`로 조합하면 속성이 가지에 흩어진다. 최상위 Properties만 보면
// 조합 방식을 바꿨을 때 "속성이 사라졌다"고 잘못 보고한다.
func hasProperty(proxy *base.SchemaProxy, name string) bool {
	if proxy == nil {
		return false
	}
	schema := proxy.Schema()
	if schema == nil {
		return false
	}
	if p := schema.Properties; p != nil && p.GetOrZero(name) != nil {
		return true
	}
	for _, sub := range schema.AllOf {
		if hasProperty(sub, name) {
			return true
		}
	}
	return false
}

// TestPipelineSnapshotDistinguishesMissingData는 "값 0"과 "수집 실패"가 구분되는지 본다.
// F4 작업 문서 §3-1의 요구다: 프로세스가 지표를 안 내려줄 때를 구분할 수 있어야 한다.
func TestPipelineSnapshotDistinguishesMissingData(t *testing.T) {
	model := buildDoc(t, "ops-metrics.yaml")
	if model == nil {
		return
	}
	schemas := model.Model.Components.Schemas

	// 1. 프로세스별 수집 상태가 스냅샷에 있고 필수다.
	snap := schemas.GetOrZero("PipelineSnapshot")
	if snap == nil {
		t.Fatal("PipelineSnapshot 스키마가 없다")
	}
	if snap.Schema().Properties.GetOrZero("processes") == nil {
		t.Error("PipelineSnapshot에 processes가 없다")
	}
	if !contains(snap.Schema().Required, "processes") {
		t.Error("PipelineSnapshot.processes가 required가 아니다")
	}

	// 2. 수집 상태에 '성공'이 아닌 값이 있다.
	status := schemas.GetOrZero("CollectStatus")
	if status == nil {
		t.Fatal("CollectStatus 스키마가 없다")
	}
	var values []string
	for _, v := range status.Schema().Enum {
		values = append(values, v.Value)
	}
	for _, want := range []string{"ok", "stale", "unreachable", "error"} {
		if !contains(values, want) {
			t.Errorf("CollectStatus에 %q가 없다", want)
		}
	}

	// 3. 숫자 지표 타입이 null을 허용한다 (0과 구분하기 위해).
	for _, name := range []string{"Count", "Bytes", "Rate", "Millis", "Ratio", "Flag"} {
		s := schemas.GetOrZero(name)
		if s == nil {
			t.Errorf("%s 스키마가 없다", name)
			continue
		}
		if !contains(s.Schema().Type, "null") {
			t.Errorf("%s가 null을 허용하지 않는다. 수집 실패를 0과 구분할 수 없다", name)
		}
	}

	// 4. 런타임상 해당 없음(Go의 JVM heap)을 수집 실패와 구분하는 수단이 있다.
	res := schemas.GetOrZero("ProcessResources")
	if res == nil {
		t.Fatal("ProcessResources 스키마가 없다")
	}
	if res.Schema().Properties.GetOrZero("runtime") == nil {
		t.Error("ProcessResources에 runtime이 없다. JVM 전용 지표의 '해당 없음'을 구분할 수 없다")
	}
}

// TestOpsMetricsCoversStageAndLag는 처리율·적체 지표가 단계와 소비자를 덮는지 본다.
func TestOpsMetricsCoversStageAndLag(t *testing.T) {
	model := buildDoc(t, "ops-metrics.yaml")
	if model == nil {
		return
	}
	schemas := model.Model.Components.Schemas

	stage := schemas.GetOrZero("StageMetrics")
	if stage == nil {
		t.Fatal("StageMetrics 스키마가 없다")
	}
	stageEnum := stage.Schema().Properties.GetOrZero("stage")
	if stageEnum == nil {
		t.Fatal("StageMetrics.stage가 없다")
	}
	var stages []string
	for _, v := range stageEnum.Schema().Enum {
		stages = append(stages, v.Value)
	}
	for _, want := range []string{"recv", "parse", "journal_append", "store_insert"} {
		if !contains(stages, want) {
			t.Errorf("StageMetrics.stage에 %q가 없다", want)
		}
	}

	lag := schemas.GetOrZero("ConsumerLag")
	if lag == nil {
		t.Fatal("ConsumerLag 스키마가 없다")
	}
	for _, field := range []string{"lag_records", "lag_seconds"} {
		if lag.Schema().Properties.GetOrZero(field) == nil {
			t.Errorf("ConsumerLag에 %s가 없다. 적체를 레코드 수와 시간 둘 다로 봐야 한다", field)
		}
	}

	io := schemas.GetOrZero("IoMetrics")
	if io == nil {
		t.Fatal("IoMetrics 스키마가 없다")
	}
	for _, field := range []string{
		"journal_write_bytes_per_sec", "journal_write_iops",
		"tmpfs_used_ratio", "spill_active", "bytes_per_event",
	} {
		if io.Schema().Properties.GetOrZero(field) == nil {
			t.Errorf("IoMetrics에 %s가 없다", field)
		}
	}

	lat := schemas.GetOrZero("LatencyMetrics")
	if lat == nil {
		t.Fatal("LatencyMetrics 스키마가 없다")
	}
	for _, field := range []string{
		"recv_to_searchable_p50_ms", "recv_to_searchable_p95_ms", "event_loss_ratio",
	} {
		if lat.Schema().Properties.GetOrZero(field) == nil {
			t.Errorf("LatencyMetrics에 %s가 없다", field)
		}
	}
}

// TestNoProductNameInPaths는 API 경로에 제품명이 없는지 본다 (ADR-0008).
func TestNoProductNameInPaths(t *testing.T) {
	for _, name := range openapiFiles {
		model := buildDoc(t, name)
		if model == nil || model.Model.Paths == nil {
			continue
		}
		for p := range model.Model.Paths.PathItems.KeysFromOldest() {
			if strings.Contains(strings.ToLower(p), "clips") {
				t.Errorf("%s: 경로 %s에 제품명이 들어 있다 (ADR-0008)", name, p)
			}
		}
	}
}

func contains(haystack []string, needle string) bool {
	for _, h := range haystack {
		if h == needle {
			return true
		}
	}
	return false
}
