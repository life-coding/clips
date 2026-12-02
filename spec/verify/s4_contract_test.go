package verify

import (
	"encoding/json"
	"os"
	"path/filepath"
	"regexp"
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
		for _, code := range []string{"201", "400", "409", "413", "422"} {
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

// TestListenerSpecCarriesDeviceType는 API로 여는 리스너가 파서를 고를 값을 받는지 본다 (D2 착수 중 발견, S4 보완).
//
// ingest는 리스너의 장비 종류로 파서를 고른다. 본문에 그 칸이 없으면 엔진에 장비별 기본값을 넣어야 해서
// 장비 중립성(ADR-0009)이 깨진다. 응답 `Listener`는 닫힌 잎이라 칸이 `ListenerSpec`(allOf 가지)에 있어야 돌려줄 수 있다.
func TestListenerSpecCarriesDeviceType(t *testing.T) {
	model := buildDoc(t, "ops-metrics.yaml")
	if model == nil {
		return
	}
	schemas := model.Model.Components.Schemas
	spec := schemas.GetOrZero("ListenerSpec")
	if spec == nil {
		t.Fatal("ListenerSpec 스키마가 없다")
	}
	for _, f := range []string{"device_type", "format_version"} {
		if !hasProperty(spec, f) {
			t.Errorf("ListenerSpec에 %s가 없다", f)
		}
		// 추가만 허용한다: S4 이전 본문도 스키마를 통과해야 한다. 없을 때의 거절은 ingest의 422다.
		if contains(spec.Schema().Required, f) {
			t.Errorf("ListenerSpec.%s가 required다. 선택이어야 한다", f)
		}
		if !hasProperty(schemas.GetOrZero("Listener"), f) {
			t.Errorf("Listener가 %s를 담을 수 없다 (allOf로 ListenerSpec을 써야 한다)", f)
		}
	}

	// 사전의 모든 이름이 칸의 패턴을 통과해야 한다. 아니면 그 장비 종류의 리스너는 API로 열 수 없다.
	dt := spec.Schema().Properties.GetOrZero("device_type")
	if dt == nil || dt.Schema() == nil || dt.Schema().Pattern == "" {
		t.Fatal("ListenerSpec.device_type에 pattern이 없다 (적대적 입력의 길이·문자를 묶는다)")
	}
	pat := regexp.MustCompile(dt.Schema().Pattern)
	data, err := os.ReadFile(filepath.Join(specRoot(), "..", "schema", "dictionaries", "device-type.json"))
	if err != nil {
		t.Fatalf("장비 종류 사전을 읽을 수 없다: %v", err)
	}
	var dict struct {
		DeviceTypes []struct {
			Name string `json:"name"`
		} `json:"device_types"`
	}
	if err := json.Unmarshal(data, &dict); err != nil {
		t.Fatalf("장비 종류 사전 해석: %v", err)
	}
	if len(dict.DeviceTypes) == 0 {
		t.Fatal("장비 종류 사전이 비었다")
	}
	for _, d := range dict.DeviceTypes {
		if !pat.MatchString(d.Name) {
			t.Errorf("사전 이름 %q가 device_type pattern %s를 통과하지 못한다", d.Name, pat)
		}
	}

	// 없거나 모르는 장비 종류의 응답이 정해져 있어야 D·E가 같은 코드를 낸다.
	post := model.Model.Paths.PathItems.GetOrZero("/internal/listeners")
	if post == nil || post.Post == nil || !strings.Contains(post.Post.Description, "`device_type`이 없다") {
		t.Error("POST /internal/listeners 설명에 device_type 없음·모름의 422 규칙이 없다")
	}
}
