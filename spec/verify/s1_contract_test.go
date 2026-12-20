package verify

import (
	"testing"

	"github.com/pb33f/libopenapi"
	v3 "github.com/pb33f/libopenapi/datamodel/high/v3"
)

// TestDictionaryContract는 사전 API가 화면이 기대는 최소 모양을 지키는지 본다 (작업 S1).
//
// 화면(J2)은 사전을 한 번 받아 두고 304로 재검증한다. ETag·304가 빠지면 화면이
// 화면 전환마다 사전 전체(module_id는 수백 항목)를 다시 받는다.
func TestDictionaryContract(t *testing.T) {
	model := buildDoc(t, "data-query.yaml")
	if model == nil {
		return
	}
	schemas := model.Model.Components.Schemas

	entry := schemas.GetOrZero("DictionaryEntry")
	if entry == nil {
		t.Fatal("DictionaryEntry 스키마가 없다")
	}
	// 필수는 code·label뿐이어야 한다. 사전마다 다른 정보는 선택 필드로 둔다.
	if got := entry.Schema().Required; len(got) != 2 || !contains(got, "code") || !contains(got, "label") {
		t.Errorf("DictionaryEntry.required가 %v다. [code label]이어야 한다", got)
	}
	// module_id 사전이 범위 트리를 그리는 데 쓰는 선택 필드.
	for _, f := range []string{"display_name", "category", "device_types", "source_key"} {
		if !hasProperty(entry, f) {
			t.Errorf("DictionaryEntry에 %s가 없다", f)
		}
	}

	dict := schemas.GetOrZero("Dictionary")
	if dict == nil {
		t.Fatal("Dictionary 스키마가 없다")
	}
	if !contains(dict.Schema().Required, "version") {
		t.Error("Dictionary.version이 required가 아니다. 화면이 사전 버전을 알 수 없다")
	}

	for _, path := range []string{"/api/v1/dictionaries", "/api/v1/dictionaries/{name}", "/api/v1/logs/presets"} {
		get := getOp(t, model, path)
		if get == nil {
			continue
		}
		ok := get.Responses.Codes.GetOrZero("200")
		if ok == nil || ok.Headers.GetOrZero("ETag") == nil {
			t.Errorf("GET %s의 200에 ETag 헤더가 없다", path)
		}
		if get.Responses.Codes.GetOrZero("304") == nil {
			t.Errorf("GET %s에 304가 없다", path)
		}
	}
}

// TestSearchPresetContract는 프리셋이 검색 화면 §3.3·§3.6·§3.7의 세 항목을 모두 주는지 본다.
func TestSearchPresetContract(t *testing.T) {
	model := buildDoc(t, "data-query.yaml")
	if model == nil {
		return
	}
	preset := model.Model.Components.Schemas.GetOrZero("SearchPreset")
	if preset == nil {
		t.Fatal("SearchPreset 스키마가 없다")
	}
	for _, f := range []string{"default_columns", "popular_fields", "histogram_split", "sources", "scope"} {
		if !contains(preset.Schema().Required, f) {
			t.Errorf("SearchPreset.%s가 required가 아니다", f)
		}
	}
}

// TestIngestContract는 HTTP 수집 API가 역압·상한·부분 실패를 표현하는지 본다 (작업 S1).
//
// 이 셋이 빠지면 송신자는 "다시 보낼지"를 정할 수 없고, 결국 무한 재시도(메모리 폭주)나
// 조용한 유실 중 하나가 된다.
func TestIngestContract(t *testing.T) {
	model := buildDoc(t, "ingest.yaml")
	if model == nil {
		return
	}
	schemas := model.Model.Components.Schemas

	line := schemas.GetOrZero("IngestLine")
	if line == nil {
		t.Fatal("IngestLine 스키마가 없다")
	}
	if got := line.Schema().Required; len(got) != 1 || got[0] != "raw" {
		t.Errorf("IngestLine.required가 %v다. [raw]만이어야 한다", got)
	}
	// 장비·테넌트는 본문으로 받지 않는다(위조 가능). 스키마에 자리가 생기면 안 된다.
	for _, f := range []string{"tenant_id", "site_id", "device_id", "device_type"} {
		if hasProperty(line, f) {
			t.Errorf("IngestLine에 %s가 있다. 장비·테넌트는 본문으로 받지 않는다", f)
		}
	}

	result := schemas.GetOrZero("IngestResult")
	if result == nil {
		t.Fatal("IngestResult 스키마가 없다")
	}
	for _, f := range []string{"accepted", "rejected", "rejections", "unprocessed_from_line"} {
		if !hasProperty(result, f) {
			t.Errorf("IngestResult에 %s가 없다", f)
		}
	}

	post := postOp(t, model, "/api/v1/ingest/raw")
	if post == nil {
		return
	}
	for _, code := range []string{"200", "413", "415", "429", "503"} {
		if post.Responses.Codes.GetOrZero(code) == nil {
			t.Errorf("POST /api/v1/ingest/raw에 %s 응답이 없다", code)
		}
	}
	for _, code := range []string{"429", "503"} {
		r := post.Responses.Codes.GetOrZero(code)
		if r != nil && r.Headers.GetOrZero("Retry-After") == nil {
			t.Errorf("POST /api/v1/ingest/raw의 %s에 Retry-After가 없다", code)
		}
	}
	// 수집 경로는 단계 2에도 유지한다. poc 태그를 달면 외부 송신자 문서에서 빠진다.
	if contains(post.Tags, "poc") {
		t.Error("POST /api/v1/ingest/raw에 poc 태그가 있다")
	}
}

// libopenapiModel은 buildDoc이 돌려주는 모델 타입의 줄임이다.
type libopenapiModel = libopenapi.DocumentModel[v3.Document]

func getOp(t *testing.T, model *libopenapiModel, path string) *v3.Operation {
	t.Helper()
	item := model.Model.Paths.PathItems.GetOrZero(path)
	if item == nil || item.Get == nil {
		t.Errorf("GET %s가 없다", path)
		return nil
	}
	return item.Get
}

func postOp(t *testing.T, model *libopenapiModel, path string) *v3.Operation {
	t.Helper()
	item := model.Model.Paths.PathItems.GetOrZero(path)
	if item == nil || item.Post == nil {
		t.Errorf("POST %s가 없다", path)
		return nil
	}
	return item.Post
}
