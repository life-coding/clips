package dev.clipsplatform.app.visibility.search;

// 검색·통계 API의 입구. 경로와 응답 형식은 spec/openapi/data-query.yaml 그대로다.
//
// HTTP 프레임워크를 쓰지 않는 이유: 이 모듈은 요청·응답 값만 다루고, 실제 서버 바인딩은 조립
// 모듈(server/bootstrap)이 한다. 그래서 테스트가 네트워크 없이 전 경로를 돌린다 (AGENTS.md §6).

import dev.clipsplatform.data.query.ExecutionOptions;
import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryCaller;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.QueryExecutor;
import dev.clipsplatform.data.query.SearchExecution;
import dev.clipsplatform.data.query.dsl.DslParser;
import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.data.query.json.JsonObject;

/**
 * 검색·통계 API.
 *
 * <p>엔드포인트 네 개를 처리한다 (spec/openapi/data-query.yaml):
 * <ul>
 *   <li>{@code POST /api/v1/logs/search} — 로그 검색 (S1)</li>
 *   <li>{@code POST /api/v1/stats/query} — 통계 집계 (S2)</li>
 *   <li>{@code POST /api/v1/query/compare} — 저장소 비교 (PoC 전용)</li>
 *   <li>{@code GET /api/v1/logs/fields} — 검색에 쓸 수 있는 필드 목록</li>
 * </ul>
 *
 * <p><b>테넌트는 {@link RequestIdentity}에서만 온다.</b> 질의(IR)에는 테넌트를 담을 수 없고
 * (ADR-0002) {@code QueryExecutor}가 유일한 주입 지점이다. 이 클래스는 그 둘을 잇기만 한다.
 *
 * <p>불변이고 구성요소가 모두 스레드 안전하므로 이 클래스도 스레드 안전하다.
 */
public final class QueryApi {

    /** 경로. 버전은 URL의 메이저 버전뿐이다 (ADR-0008). */
    private static final String SEARCH_PATH = "/api/v1/logs/search";
    private static final String STATS_PATH = "/api/v1/stats/query";
    private static final String COMPARE_PATH = "/api/v1/query/compare";
    private static final String FIELDS_PATH = "/api/v1/logs/fields";

    /**
     * 응답 본문 버퍼의 처음 크기. 측정값이 아니라 재할당을 줄이는 어림값이다. 검색 한 페이지
     * (기본 limit 100행)가 대개 이 안에 들어간다.
     */
    private static final int RESPONSE_BUFFER_HINT = 16 * 1024;

    private final QueryExecutor executor;
    private final RequestIdentity identity;
    private final SearchRequests searchRequests;
    private final StatsRequests statsRequests;
    private final Compare compare;
    private final FieldList fieldList;

    /**
     * @param executor 질의를 실행하는 유일한 경로. 테넌트·상한이 여기서 주입된다
     * @param fields 필드 이름과 타입의 출처 (A 흐름이 소유). DSL 파서와 필드 목록이 함께 쓴다
     * @param identity 인증 주체 → 테넌트·사이트. v0는 {@link RequestIdentity#development()}
     */
    public QueryApi(QueryExecutor executor, FieldRegistry fields, RequestIdentity identity) {
        this.executor = executor;
        this.identity = identity;
        DslParser parser = new DslParser(fields, executor.limits());
        this.searchRequests = new SearchRequests(parser);
        this.statsRequests = new StatsRequests(parser);
        this.compare = new Compare(executor, searchRequests, statsRequests);
        this.fieldList = new FieldList(fields);
    }

    /**
     * 요청 하나를 처리한다.
     *
     * <p><b>예외를 밖으로 내지 않는다.</b> 모든 실패는 RFC 9457 본문을 가진 응답이 된다. 오류
     * 본문에는 스택 트레이스와 내부 경로를 담지 않는다 (docs/coding-rules.md §3.4).
     *
     * @param request 들어온 요청
     * @return 돌려줄 응답. 성공·오류 모두 {@code X-Request-Id}를 담는다
     */
    public ApiResponse handle(ApiRequest request) {
        String requestId = RequestIds.of(request);
        try {
            return route(request, requestId);
        } catch (QueryException e) {
            return ApiResponse.problem(Problems.of(e, requestId));
        } catch (RuntimeException e) {
            // 예상하지 못한 실패다. 원인을 응답에 담지 않는다. 호출자는 request_id로 서버 로그를 찾는다.
            return ApiResponse.problem(Problems.of(ProblemTypes.INTERNAL_ERROR,
                    "요청을 처리할 수 없다", requestId));
        }
    }

    private ApiResponse route(ApiRequest request, String requestId) throws QueryException {
        QueryCaller caller = identity.callerOf(request, requestId);
        if ("POST".equals(request.method())) {
            switch (request.path()) {
                case SEARCH_PATH:
                    return search(request, caller);
                case STATS_PATH:
                    return stats(request, caller);
                case COMPARE_PATH:
                    return compare(request, caller);
                default:
                    break;
            }
        } else if ("GET".equals(request.method()) && FIELDS_PATH.equals(request.path())) {
            return fields(request, requestId);
        }
        // 405를 쓰지 않는 이유: 문제 유형 등록부(spec/openapi/common.yaml §1)에 그 유형이 없다.
        return ApiResponse.problem(Problems.of(ProblemTypes.NOT_FOUND, "그런 엔드포인트가 없다", requestId));
    }

    private ApiResponse search(ApiRequest request, QueryCaller caller) throws QueryException {
        SearchRequests.ParsedSearch parsed = searchRequests.read(JsonRequests.body(request.body()));
        StringBuilder out = new StringBuilder(RESPONSE_BUFFER_HINT);
        // 행은 엔진에서 나오는 대로 out으로 흘러간다. 중간에 리스트로 모으지 않는다.
        SearchResponseWriter writer = new SearchResponseWriter(out);
        SearchExecution execution =
                executor.search(parsed.query(), caller, ExecutionOptions.ofEngine(parsed.engine()), writer);
        writer.finish(execution, caller.requestId());
        return ApiResponse.json(out.toString(), caller.requestId());
    }

    private ApiResponse stats(ApiRequest request, QueryCaller caller) throws QueryException {
        StatsRequests.ParsedStats parsed = statsRequests.read(JsonRequests.body(request.body()));
        StringBuilder out = new StringBuilder(RESPONSE_BUFFER_HINT);
        StatsResponseWriter.write(out,
                executor.aggregate(parsed.query(), caller, ExecutionOptions.ofEngine(parsed.engine())),
                caller.requestId());
        return ApiResponse.json(out.toString(), caller.requestId());
    }

    private ApiResponse compare(ApiRequest request, QueryCaller caller) throws QueryException {
        JsonObject body = JsonRequests.body(request.body());
        StringBuilder out = new StringBuilder(RESPONSE_BUFFER_HINT);
        compare.write(out, body, caller);
        return ApiResponse.json(out.toString(), caller.requestId());
    }

    private ApiResponse fields(ApiRequest request, String requestId) throws QueryException {
        StringBuilder out = new StringBuilder(RESPONSE_BUFFER_HINT);
        fieldList.write(out, request);
        return ApiResponse.json(out.toString(), requestId);
    }
}
