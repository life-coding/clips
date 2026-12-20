package verify

import (
	"strings"
	"testing"

	v3 "github.com/pb33f/libopenapi/datamodel/high/v3"
)

// S2: 원격 QueryEngine 프로토콜(spec/openapi/remote-query.yaml)의 최소 모양.
//
// 이 API는 테넌트를 본문으로 받아 믿는다. 그래서 "컨텍스트가 빠지면 거절", "내부 전용",
// "검색은 스트림", "원격 실행 시간과 왕복 시간 분리"가 어긋나면 각각 테넌트 격리 붕괴,
// 외부 노출, server 힙 폭주, 비교 리포트 왜곡이 된다. 하나라도 빠지면 실패시킨다.

const remoteQueryFile = "remote-query.yaml"

// TestRemoteQueryContextIsRequired는 ExecutionContext의 모든 항목이 필수이고,
// 세 요청 모두 ir과 context를 필수로 받는지 본다 (query-engine.md §9.1).
func TestRemoteQueryContextIsRequired(t *testing.T) {
	model := buildDoc(t, remoteQueryFile)
	if model == nil {
		return
	}
	schemas := model.Model.Components.Schemas

	ctx := schemas.GetOrZero("ExecutionContext")
	if ctx == nil {
		t.Fatal("ExecutionContext 스키마가 없다")
	}
	for _, f := range []string{
		"tenant_id", "site_ids", "max_rows", "max_scanned_rows", "max_bytes", "timeout_ms",
	} {
		if !hasProperty(ctx, f) {
			t.Errorf("ExecutionContext에 %s가 없다", f)
		}
		// 생략을 기본값(tenant_id = 0, site_ids = 전체)으로 채우면 격리가 조용히 깨진다.
		if !contains(ctx.Schema().Required, f) {
			t.Errorf("ExecutionContext.%s가 required가 아니다", f)
		}
	}

	for _, name := range []string{"RemoteSearchRequest", "RemoteAggregateRequest", "RemoteCountRequest"} {
		s := schemas.GetOrZero(name)
		if s == nil {
			t.Errorf("%s 스키마가 없다", name)
			continue
		}
		for _, f := range []string{"ir", "context"} {
			if !contains(s.Schema().Required, f) {
				t.Errorf("%s.%s가 required가 아니다", name, f)
			}
		}
	}

	// requestId는 헤더로 가고, 원격 쪽이 만들어 채우지 않으므로 필수다.
	for _, p := range []string{"/internal/query/search", "/internal/query/aggregate", "/internal/query/count"} {
		op := postOp(t, model, p)
		if op == nil {
			continue
		}
		found := false
		for _, param := range op.Parameters {
			if param.Name == "X-Request-Id" && param.In == "header" {
				found = true
				if param.Required == nil || !*param.Required {
					t.Errorf("POST %s의 X-Request-Id가 필수가 아니다", p)
				}
			}
		}
		if !found {
			t.Errorf("POST %s에 X-Request-Id 헤더가 없다", p)
		}
	}
}

// TestRemoteQuerySearchStreams는 검색 응답이 NDJSON 스트림이고, 줄 종류에 정상 끝(end)과
// 실패 끝(error)이 따로 있는지 본다. 끝 줄이 없으면 잘린 스트림을 성공으로 오인한다 (S.4).
func TestRemoteQuerySearchStreams(t *testing.T) {
	model := buildDoc(t, remoteQueryFile)
	if model == nil {
		return
	}

	op := postOp(t, model, "/internal/query/search")
	if op == nil {
		return
	}
	ok := op.Responses.Codes.GetOrZero("200")
	if ok == nil {
		t.Fatal("POST /internal/query/search에 200 응답이 없다")
	}
	if ok.Content.GetOrZero("application/x-ndjson") == nil {
		t.Error("POST /internal/query/search의 200이 application/x-ndjson이 아니다. 결과를 JSON 하나로 모으면 §4를 어긴다")
	}
	if ok.Content.GetOrZero("application/json") != nil {
		t.Error("POST /internal/query/search의 200에 application/json이 있다. 검색 결과는 스트림으로만 보낸다")
	}

	schemas := model.Model.Components.Schemas
	line := schemas.GetOrZero("SearchStreamLine")
	if line == nil {
		t.Fatal("SearchStreamLine 스키마가 없다")
	}
	var kinds []string
	for _, branch := range line.Schema().OneOf {
		kinds = append(kinds, branch.Schema().Required...)
	}
	for _, want := range []string{"types", "row", "end", "error"} {
		if !contains(kinds, want) {
			t.Errorf("SearchStreamLine에 %q 줄이 없다", want)
		}
	}

	end := schemas.GetOrZero("SearchEnd")
	if end == nil {
		t.Fatal("SearchEnd 스키마가 없다")
	}
	for _, f := range []string{"took_ms", "scanned_rows", "returned_rows", "truncated", "next_cursor", "warnings"} {
		if !contains(end.Schema().Required, f) {
			t.Errorf("SearchEnd.%s가 required가 아니다", f)
		}
	}
	// 모르는 값은 null이고 0이 아니다 (§3.9).
	if s := end.Schema().Properties.GetOrZero("scanned_rows"); s == nil || !contains(s.Schema().Type, "null") {
		t.Error("SearchEnd.scanned_rows가 null을 허용하지 않는다")
	}
}

// TestRemoteQueryMeasurementsSplit는 원격 실행 시간이 응답마다 있고, 그것을 받을 자리
// (data-query 응답 meta.store_took_ms)가 **선택 필드**로 있는지 본다.
// 필수로 두면 기존 계약에 필수 필드를 더하는 것이 된다.
func TestRemoteQueryMeasurementsSplit(t *testing.T) {
	model := buildDoc(t, remoteQueryFile)
	if model == nil {
		return
	}
	schemas := model.Model.Components.Schemas
	for _, name := range []string{"SearchEnd", "RemoteAggregateResponse", "RemoteCountResponse"} {
		s := schemas.GetOrZero(name)
		if s == nil {
			t.Errorf("%s 스키마가 없다", name)
			continue
		}
		if !contains(s.Schema().Required, "took_ms") {
			t.Errorf("%s.took_ms가 required가 아니다", name)
		}
	}

	dq := buildDoc(t, "data-query.yaml")
	if dq == nil {
		return
	}
	for _, name := range []string{"ExecutionMetaBase", "CompareEngineResult"} {
		s := dq.Model.Components.Schemas.GetOrZero(name)
		if s == nil {
			t.Errorf("data-query.yaml에 %s가 없다", name)
			continue
		}
		if !hasProperty(s, "store_took_ms") {
			t.Errorf("data-query.yaml %s에 store_took_ms가 없다", name)
		}
		if contains(s.Schema().Required, "store_took_ms") {
			t.Errorf("data-query.yaml %s.store_took_ms가 required다. 기존 계약에 필수 필드를 더하면 안 된다", name)
		}
	}
}

// TestRemoteQueryIsInternalOnly는 경로가 모두 /internal/ 아래이고, 저장소 이름에 묶이지 않고,
// 기본 서버가 루프백인지 본다. 외부에 열리면 테넌트 위조가 된다.
func TestRemoteQueryIsInternalOnly(t *testing.T) {
	model := buildDoc(t, remoteQueryFile)
	if model == nil || model.Model.Paths == nil {
		return
	}
	for p, item := range model.Model.Paths.PathItems.FromOldest() {
		if !strings.HasPrefix(p, "/internal/") {
			t.Errorf("경로 %s가 /internal/ 아래가 아니다 (ADR-0008)", p)
		}
		// 원격 QueryEngine 프로토콜은 저장소 중립이다. 이름이 경로에 들어가면 재사용할 수 없다.
		for _, store := range []string{"lucene", "clickhouse"} {
			if strings.Contains(strings.ToLower(p), store) {
				t.Errorf("경로 %s에 저장소 이름 %q가 들어 있다", p, store)
			}
		}
		for _, op := range []*struct {
			name string
			tags []string
		}{
			{"GET", tagsOf(item.Get)},
			{"POST", tagsOf(item.Post)},
		} {
			if op.tags == nil {
				continue
			}
			if !contains(op.tags, "internal") {
				t.Errorf("%s %s에 internal 태그가 없다", op.name, p)
			}
		}
	}

	if len(model.Model.Servers) == 0 {
		t.Fatal("servers가 없다. v0 기본(루프백)을 적어야 한다")
	}
	if u := model.Model.Servers[0].URL; !strings.Contains(u, "127.0.0.1") {
		t.Errorf("첫 server가 %q다. v0 기본은 루프백 바인딩이다", u)
	}
}

// tagsOf는 연산의 태그를 돌려준다. 연산이 없으면 nil이다.
func tagsOf(op *v3.Operation) []string {
	if op == nil {
		return nil
	}
	return op.Tags
}
