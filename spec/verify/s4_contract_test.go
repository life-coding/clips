package verify

import (
	"os"
	"path/filepath"
	"strings"
	"testing"

	v3 "github.com/pb33f/libopenapi/datamodel/high/v3"
)

// TestPayloadTooLargeContract는 본문을 받는 질의 API가 413을 선언하는지 본다 (작업 S4).
//
// 413이 빠지면 구현이 크기 초과를 400으로 내고(H4 초기 구현), 클라이언트는 "모양이 틀렸다"와
// "너무 크다"를 구분하지 못해 고칠 곳을 잘못 찾는다.
func TestPayloadTooLargeContract(t *testing.T) {
	common := buildDoc(t, "common.yaml")
	if common == nil {
		return
	}
	if common.Model.Components.Responses.GetOrZero("PayloadTooLarge") == nil {
		t.Error("common.yaml에 PayloadTooLarge 응답이 없다")
	}
	if !strings.Contains(common.Model.Info.Description, "urn:problem:common.payload-too-large") {
		t.Error("common.yaml 문제 유형 등록부에 common.payload-too-large가 없다")
	}

	model := buildDoc(t, "data-query.yaml")
	if model == nil {
		return
	}
	for _, path := range []string{"/api/v1/logs/search", "/api/v1/stats/query", "/api/v1/query/compare"} {
		if post := postOp(t, model, path); post != nil && post.Responses.Codes.GetOrZero("413") == nil {
			t.Errorf("POST %s에 413 응답이 없다", path)
		}
	}
}

// TestOpsMetricsProcessDistinction은 같은 역할의 프로세스 둘(ingest-go·ingest-java)이 낸 행을
// 합친 스냅샷에서 가를 수 있는지 본다 (작업 S4). 칸이 없으면 두 Journal의 소비자 lag가 한 행처럼 보인다.
func TestOpsMetricsProcessDistinction(t *testing.T) {
	model := buildDoc(t, "ops-metrics.yaml")
	if model == nil {
		return
	}
	schemas := model.Model.Components.Schemas
	for _, name := range []string{"ConsumerLag", "JournalStream", "ListenerCounters", "StageMetrics", "Listener"} {
		s := schemas.GetOrZero(name)
		if s == nil {
			t.Errorf("%s 스키마가 없다", name)
			continue
		}
		for _, f := range []string{"process", "instance"} {
			if !hasProperty(s, f) {
				t.Errorf("%s에 %s가 없다", name, f)
			}
			// 추가만 허용한다: 새 칸은 선택이어야 옛 프로세스의 응답이 계속 통과한다.
			if contains(s.Schema().Required, f) {
				t.Errorf("%s.%s가 required다. S4 칸은 선택이어야 한다", name, f)
			}
		}
	}

	// 끊긴 검색 스트림 지표의 자리 (H4 남은 문제).
	for _, name := range []string{"QueryMetrics", "QueryEngineMetrics"} {
		if !hasProperty(schemas.GetOrZero(name), "stream_aborted_total") {
			t.Errorf("%s에 stream_aborted_total이 없다", name)
		}
	}
	if !hasProperty(schemas.GetOrZero("ProcessMetrics"), "query") {
		t.Error("ProcessMetrics에 query가 없다")
	}

	// 등록부(README §3)에 지표 이름이 있어야 이름과 JSON 자리가 함께 정해진다.
	readme, err := os.ReadFile(filepath.Join(openapiDir(), "README.md"))
	if err != nil {
		t.Fatalf("README.md를 읽을 수 없다: %v", err)
	}
	if !strings.Contains(string(readme), "`data.query.stream.aborted_total`") {
		t.Error("README §3 등록부에 data.query.stream.aborted_total이 없다")
	}
}

// TestIngestListenerManagementContract는 server가 위임할 ingest 내부 리스너 API가 있는지 본다 (작업 S4).
func TestIngestListenerManagementContract(t *testing.T) {
	model := buildDoc(t, "ops-metrics.yaml")
	if model == nil {
		return
	}
	paths := model.Model.Paths.PathItems
	list := paths.GetOrZero("/internal/listeners")
	one := paths.GetOrZero("/internal/listeners/{listenerId}")
	if list == nil || one == nil {
		t.Fatal("/internal/listeners 또는 /internal/listeners/{listenerId}가 없다")
	}
	ops := map[string]*v3.Operation{
		"GET /internal/listeners":                 list.Get,
		"POST /internal/listeners":                list.Post,
		"GET /internal/listeners/{listenerId}":    one.Get,
		"DELETE /internal/listeners/{listenerId}": one.Delete,
	}
	for name, op := range ops {
		if op == nil {
			t.Errorf("%s가 없다", name)
			continue
		}
		if !contains(op.Tags, "internal") {
			t.Errorf("%s에 internal 태그가 없다 (외부 노출 금지, ADR-0008)", name)
		}
		if len(op.Servers) == 0 || !strings.Contains(op.Servers[0].URL, "127.0.0.1") {
			t.Errorf("%s의 server가 루프백이 아니다", name)
		}
	}
	if list.Post != nil {
		for _, code := range []string{"201", "400", "409", "422"} {
			if list.Post.Responses.Codes.GetOrZero(code) == nil {
				t.Errorf("POST /internal/listeners에 %s 응답이 없다", code)
			}
		}
	}
	if one.Delete != nil && one.Delete.Responses.Codes.GetOrZero("204") == nil {
		t.Error("DELETE /internal/listeners/{listenerId}에 204가 없다 (멱등)")
	}

	// H6: 기동 직후 첫 수집 전에는 단건 조회도 503이다. 404로 답하면 있는 리스너를 없다고 말한다.
	pub := paths.GetOrZero("/api/v1/ops/listeners/{listenerId}")
	if pub == nil || pub.Get == nil {
		t.Fatal("GET /api/v1/ops/listeners/{listenerId}가 없다")
	}
	if pub.Get.Responses.Codes.GetOrZero("503") == nil {
		t.Error("GET /api/v1/ops/listeners/{listenerId}에 503 응답이 없다")
	}
}
