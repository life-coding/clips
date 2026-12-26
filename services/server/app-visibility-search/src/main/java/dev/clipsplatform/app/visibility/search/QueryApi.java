package dev.clipsplatform.app.visibility.search;

// 검색·통계 API의 입구. 경로와 응답 형식은 spec/openapi/data-query.yaml 그대로다.
//
// HTTP 프레임워크를 쓰지 않는 이유: 이 모듈은 요청·응답 값만 다루고, 실제 서버 바인딩은 조립
// 모듈(server/bootstrap)이 한다. 그래서 테스트가 네트워크 없이 전 경로를 돌린다 (AGENTS.md §6).

import dev.clipsplatform.data.query.ExecutionOptions;
import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryCaller;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.QueryEngineRegistry;
import dev.clipsplatform.data.query.QueryExecutor;
import dev.clipsplatform.data.query.SearchExecution;
import dev.clipsplatform.data.query.catalog.DisplayDictionaries;
import dev.clipsplatform.data.query.catalog.SearchPresets;
import dev.clipsplatform.data.query.content.ContentBoards;
import dev.clipsplatform.data.query.content.ContentPack;
import dev.clipsplatform.data.query.content.RegisteredDeviceTypes;
import dev.clipsplatform.data.query.dsl.DslParser;
import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.presence.DeviceTypePresence;
import dev.clipsplatform.data.query.suggest.ValueSuggestions;
import dev.clipsplatform.platform.job.JobActor;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Map;
import java.util.Optional;

/**
 * 검색·통계 API.
 *
 * <p>엔드포인트 아홉 개를 처리한다 (spec/openapi/data-query.yaml):
 * <ul>
 *   <li>{@code POST /api/v1/logs/search} — 로그 검색 (S1)</li>
 *   <li>{@code POST /api/v1/stats/query} — 통계 집계 (S2)</li>
 *   <li>{@code POST /api/v1/query/compare} — 저장소 비교 (PoC 전용)</li>
 *   <li>{@code POST /api/v1/query/parse} — 필터 DSL → IR 필터 노드 (FC1, 실행하지 않는다). 맨 값 해석 {@code bare_values} (J42)</li>
 *   <li>{@code POST /api/v1/logs/suggest} — 검색창 값 자동완성 (J42, 비용 상한 2초·500만 행·24시간)</li>
 *   <li>{@code POST /api/v1/logs/export/estimate} — 내보내기 크기 어림 (J42)</li>
 *   <li>{@code GET /api/v1/logs/fields} — 검색에 쓸 수 있는 필드 목록</li>
 *   <li>{@code GET /api/v1/logs/presets} — 범위별 검색 프리셋 (H3)</li>
 *   <li>{@code GET /api/v1/dictionaries}, {@code GET /api/v1/dictionaries/{name}} — 코드값 사전 (H3)</li>
 *   <li>{@code GET /api/v1/logs/device-types} — 범위 안에 로그가 있는 장비 유형 (H8)</li>
 *   <li>{@code GET /api/v1/content/boards}, {@code GET /api/v1/content/boards/{boardId}} — 보안 콘텐츠 화면
 *       (H14, spec/openapi/content.yaml)</li>
 *   <li>{@code GET /api/v1/content/entities} — 개체 사전(H16, spec/openapi/content.yaml)</li>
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
    private static final String PARSE_PATH = "/api/v1/query/parse";
    private static final String FIELDS_PATH = "/api/v1/logs/fields";
    private static final String PRESETS_PATH = "/api/v1/logs/presets";
    private static final String DICTIONARIES_PATH = "/api/v1/dictionaries";
    private static final String DICTIONARY_PREFIX = DICTIONARIES_PATH + "/";
    private static final String DEVICE_TYPES_PATH = "/api/v1/logs/device-types";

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
    private final CatalogEndpoints catalog;
    private final DeviceTypesEndpoint deviceTypes;
    private final ContentEndpoints content;
    private final DslParse dslParse;
    private final SuggestEndpoint suggest;
    private final DslParser parser;

    /** 저장된 검색(J42). <b>빈 값일 수 있다</b> — PostgreSQL이 없으면 저장소가 없고 503을 준다(내보내기와 같다). */
    private final java.util.concurrent.atomic.AtomicReference<SavedSearchEndpoints> saved =
            new java.util.concurrent.atomic.AtomicReference<>();

    /**
     * 내보내기·작업 엔드포인트. <b>빈 값일 수 있다</b> — PostgreSQL이 설정되지 않으면 작업 저장소가 없다.
     * 그때는 503을 준다(수신 설정 API가 같은 상황에서 쓰는 방식과 같다).
     */
    private final java.util.concurrent.atomic.AtomicReference<ExportEndpoints> export =
            new java.util.concurrent.atomic.AtomicReference<>();

    /**
     * 사전·프리셋을 {@code :schema:model}의 생성물에서 읽어 조립한다. 생성물은 프로세스에서 한 번만 읽는다.
     *
     * @param executor 질의를 실행하는 유일한 경로. 테넌트·상한이 여기서 주입된다
     * @param fields 필드 이름과 타입의 출처 (A 흐름이 소유). DSL 파서와 필드 목록이 함께 쓴다
     * @param identity 인증 주체 → 테넌트·사이트. v0는 {@link RequestIdentity#development()}
     * @throws IllegalStateException 사전·프리셋 생성물이 없거나 모양이 다르거나, {@code fields}와 스키마 버전이 다르다
     */
    public QueryApi(QueryExecutor executor, FieldRegistry fields, RequestIdentity identity) {
        this(executor, fields, identity, DisplayDictionaries.load(),
                SearchPresets.load(DisplayDictionaries.load(), fields));
    }

    /**
     * @param executor 질의를 실행하는 유일한 경로. 테넌트·상한이 여기서 주입된다
     * @param fields 필드 이름과 타입의 출처 (A 흐름이 소유). DSL 파서와 필드 목록이 함께 쓴다
     * @param identity 인증 주체 → 테넌트·사이트. v0는 {@link RequestIdentity#development()}
     * @param dictionaries 표시용 코드값 사전 (A3 생성물)
     * @param presets 검색 프리셋 (A3 생성물). {@code fields}로 거른 것이어야 한다
     */
    public QueryApi(QueryExecutor executor, FieldRegistry fields, RequestIdentity identity,
            DisplayDictionaries dictionaries, SearchPresets presets) {
        this(executor, fields, identity, dictionaries, presets, defaultContent(executor, fields, dictionaries));
    }

    /**
     * @param executor 질의를 실행하는 유일한 경로. 테넌트·상한이 여기서 주입된다
     * @param fields 필드 이름과 타입의 출처 (A 흐름이 소유). DSL 파서와 필드 목록이 함께 쓴다
     * @param identity 인증 주체 → 테넌트·사이트. v0는 {@link RequestIdentity#development()}
     * @param dictionaries 표시용 코드값 사전 (A3 생성물)
     * @param presets 검색 프리셋 (A3 생성물). {@code fields}로 거른 것이어야 한다
     * @param contentBoards 콘텐츠 화면(H14). 장비 대장·저장 카테고리를 아는 조립(bootstrap)이 만든다
     */
    public QueryApi(QueryExecutor executor, FieldRegistry fields, RequestIdentity identity,
            DisplayDictionaries dictionaries, SearchPresets presets, ContentBoards contentBoards) {
        this.executor = executor;
        this.identity = identity;
        DslParser parser = new DslParser(fields, executor.limits());
        this.parser = parser;
        this.searchRequests = new SearchRequests(parser);
        this.dslParse = new DslParse(parser);
        this.suggest = new SuggestEndpoint(parser, new ValueSuggestions(executor.registry(), fields, executor.limits(),
                dictionaries, ValueSuggestions.MAX_TIMEOUT));
        this.statsRequests = new StatsRequests(parser);
        this.compare = new Compare(executor, searchRequests, statsRequests);
        this.fieldList = new FieldList(fields);
        this.catalog = new CatalogEndpoints(dictionaries, presets);
        this.deviceTypes = new DeviceTypesEndpoint(new DeviceTypePresence(executor, dictionaries));
        this.content = new ContentEndpoints(contentBoards);
    }

    /**
     * 자료 기준 시각(통계 meta {@code data_as_of}, H39 PA-5). 응답마다 부른다 — 이미 모아 둔 값을 옮기기만 해야 한다. 기본은
     * "모른다"(운영 수집기가 없는 구성·시험).
     */
    private final java.util.concurrent.atomic.AtomicReference<java.util.function.Supplier<Optional<java.time.Instant>>>
            dataAsOf = new java.util.concurrent.atomic.AtomicReference<>(Optional::empty);

    /**
     * 자료 기준 시각 공급자를 꽂는다. 조립(bootstrap)이 운영 수집기(store 소비자 지연)를 연 뒤 한 번 부른다 — 수집기는 이 API보다
     * 늦게 서므로 생성자로 받지 않는다.
     *
     * @param supplier 지금 시각 − store 소비자 지연. 모르면 빈 값. 여러 요청 스레드가 함께 부른다 — 스레드 안전해야 한다
     */
    public void useDataFreshness(java.util.function.Supplier<Optional<java.time.Instant>> supplier) {
        dataAsOf.set(java.util.Objects.requireNonNull(supplier, "supplier"));
    }

    /**
     * 내보내기·작업 엔드포인트를 꽂는다. 조립(bootstrap)이 PostgreSQL을 확인한 뒤 한 번 부른다.
     *
     * <p>왜 생성자가 아닌가: 작업 저장소는 PostgreSQL이 있어야 만들 수 있고, 그 판단은 조립이 한다.
     * 생성자로 받으면 이 클래스를 쓰는 모든 자리가 PostgreSQL을 알아야 한다.
     *
     * @throws IllegalStateException 두 번 꽂으려 할 때. 조용히 덮어쓰면 어느 쪽이 도는지 알 수 없다
     */
    public void useExport(ExportEndpoints endpoints) {
        if (!export.compareAndSet(null, java.util.Objects.requireNonNull(endpoints, "endpoints"))) {
            throw new IllegalStateException("내보내기 엔드포인트가 이미 꽂혀 있다");
        }
    }

    /**
     * 저장된 검색 저장소를 꽂는다(J42). 조립(bootstrap)이 PostgreSQL을 확인한 뒤 한 번 부른다. 해석은 검색과 같은 파서다.
     *
     * @throws IllegalStateException 두 번 꽂으려 할 때
     */
    public void useSavedSearches(dev.clipsplatform.data.query.saved.SavedSearchStore store, java.time.Clock clock) {
        if (!saved.compareAndSet(null, new SavedSearchEndpoints(store, parser, clock))) {
            throw new IllegalStateException("저장된 검색 저장소가 이미 꽂혀 있다");
        }
    }

    /** 이 경로가 저장된 검색인가 — 바인딩이 주체를 붙여 {@link #savedSearches}로 넘긴다. */
    public static boolean handlesSavedSearches(String path) {
        return SavedSearchEndpoints.handles(path);
    }

    /**
     * 저장된 검색 요청(J42). 주인·공유 판단에 사람이 필요해 {@link #handle}과 따로 둔다 — 테넌트는 여전히 {@link RequestIdentity}에서만 온다.
     * 예외를 밖으로 내지 않는다.
     *
     * @param actor 세션의 주체에서 만든 사람(바인딩이 만든다, 본문에서 받지 않는다)
     */
    public ApiResponse savedSearches(ApiRequest request,
            dev.clipsplatform.data.query.saved.SavedSearchActor actor) {
        String requestId = RequestIds.of(request);
        SavedSearchEndpoints endpoints = saved.get();
        if (endpoints == null) {
            return ApiResponse.problem(Problems.of(ProblemTypes.SERVICE_UNAVAILABLE,
                    "저장된 검색을 쓸 수 없다 — 메타데이터 저장소(PostgreSQL)가 설정되지 않았다", requestId));
        }
        try {
            return endpoints.handle(request, identity.callerOf(request, requestId), actor);
        } catch (RuntimeException e) {
            // 예상하지 못한 실패다. 원인을 응답에 담지 않는다(handle과 같다).
            return ApiResponse.problem(unexpected(requestId));
        }
    }

    /** 이 경로가 내보내기·작업인가 — 바인딩이 주체를 붙여 {@link #jobs}로 넘긴다. */
    public static boolean handlesJobs(String path) {
        return ExportEndpoints.handles(path);
    }

    /**
     * 내보내기·작업 요청(SS-R17, jobs.yaml). 작업은 만든 사람에게만 보이므로 사람이 필요해 {@link #handle}과 따로 둔다 —
     * 테넌트는 여전히 {@link RequestIdentity}에서만 온다. 예외를 밖으로 내지 않는다.
     *
     * @param requester 세션의 주체에서 만든 요청자(바인딩이 만든다, 본문에서 받지 않는다)
     */
    public ApiResponse jobs(ApiRequest request, JobActor requester) {
        String requestId = RequestIds.of(request);
        if (export.get() == null) {
            // PostgreSQL이 없어 작업 저장소를 못 만들었다. 수신 설정 API와 같은 방식으로 알린다.
            return ApiResponse.problem(Problems.of(ProblemTypes.SERVICE_UNAVAILABLE,
                    "내보내기를 쓸 수 없다 — 메타데이터 저장소(PostgreSQL)가 설정되지 않았다", requestId));
        }
        try {
            return jobRoute(request, identity.callerOf(request, requestId), requester)
                    .orElseGet(() -> ApiResponse.problem(Problems.of(ProblemTypes.NOT_FOUND, "그런 엔드포인트가 없다",
                            requestId)));
        } catch (RuntimeException e) {
            // 예상하지 못한 실패다. 원인을 응답에 담지 않는다(handle과 같다).
            return ApiResponse.problem(unexpected(requestId));
        }
    }

    private Optional<ApiResponse> jobRoute(ApiRequest request, QueryCaller caller,
            JobActor requester) {
        String path = request.path();
        ExportEndpoints endpoints = exportEndpoints();
        ApiResponse noId = ApiResponse.problem(Problems.of(ProblemTypes.NOT_FOUND, "작업 ID가 없다", caller.requestId()));
        switch (request.method()) {
            case "POST":
                if (ExportEndpoints.EXPORT_PATH.equals(path)) {
                    return Optional.of(endpoints.create(request, caller, requester));
                }
                if (ExportEndpoints.ESTIMATE_PATH.equals(path)) {
                    return Optional.of(endpoints.estimate(request, caller));
                }
                return Optional.empty();
            case "GET":
                if (ExportEndpoints.JOBS_PATH.equals(path)) {
                    return Optional.of(endpoints.list(request, caller, requester));
                }
                if (ExportEndpoints.isDownload(path)) {
                    return Optional.of(ExportEndpoints.jobIdOf(path)
                            .map(id -> endpoints.download(id, caller, requester)).orElse(noId));
                }
                if (path.startsWith(ExportEndpoints.JOB_PREFIX)) {
                    return Optional.of(ExportEndpoints.jobIdOf(path)
                            .map(id -> endpoints.job(id, caller, requester)).orElse(noId));
                }
                return Optional.empty();
            case "DELETE":
                // 작업 취소(ADR-0007 §결정 4). DELETE를 쓰는 유일한 자리다.
                if (path.startsWith(ExportEndpoints.JOB_PREFIX)) {
                    return Optional.of(ExportEndpoints.jobIdOf(path)
                            .map(id -> endpoints.cancel(id, caller, requester)).orElse(noId));
                }
                return Optional.empty();
            default:
                return Optional.empty();
        }
    }

    private ExportEndpoints exportEndpoints() {
        ExportEndpoints endpoints = export.get();
        if (endpoints == null) {
            throw new IllegalStateException("내보내기 엔드포인트가 없다 — route가 먼저 걸렀어야 한다");
        }
        return endpoints;
    }

    /**
     * 장비 대장·저장 카테고리를 모를 때의 콘텐츠 화면: 모든 화면이 enabled이고 {@code store.category.*}를 막지 않는다.
     * 기본 엔진의 capability로 IR 지표 지원을 본다(화면은 엔진을 고르지 않고 stats/query를 부른다).
     */
    private static ContentBoards defaultContent(QueryExecutor executor, FieldRegistry fields,
            DisplayDictionaries dictionaries) {
        QueryEngineRegistry registry = executor.registry();
        return new ContentBoards(ContentPack.load(), dictionaries, fields,
                registry.capabilities(registry.defaultEngineName()).orElseThrow(), Optional.empty(),
                RegisteredDeviceTypes.UNKNOWN);
    }

    /**
     * 요청 하나를 처리하고 응답을 값으로 돌려준다. 본문을 모두 메모리에 모은다.
     *
     * <p>{@link #handle(ApiRequest, ResponseSink)} 위에 버퍼를 얹은 것이다. 테스트와, 결과가 작다고 아는
     * 호출자가 쓴다. <b>HTTP 바인딩은 이 메서드가 아니라 스트리밍 입구를 쓴다</b> — 검색 결과를 힙에 모으지
     * 않기 위해서다 (spec/interfaces/query-engine.md §4.1).
     *
     * <p><b>예외를 밖으로 내지 않는다.</b> 모든 실패는 RFC 9457 본문을 가진 응답이 된다. 오류
     * 본문에는 스택 트레이스와 내부 경로를 담지 않는다 (docs/coding-rules.md §3.4).
     *
     * @param request 들어온 요청
     * @return 돌려줄 응답. 성공·오류 모두 {@code X-Request-Id}를 담는다
     */
    public ApiResponse handle(ApiRequest request) {
        BufferedSink sink = new BufferedSink();
        try {
            handle(request, sink);
            return sink.response();
        } catch (ResponseAbortedException e) {
            // 버퍼에 썼으므로 아직 아무것도 나가지 않았다. 스트리밍이었다면 연결을 끊었을 실패를
            // 원래의 오류 본문으로 되돌린다. 버퍼 출력은 실패하지 않으므로 원인은 질의 실패나 예상 밖 실패다.
            Problem problem = e.getCause() instanceof QueryException query
                    ? Problems.of(query, e.requestId())
                    : unexpected(e.requestId());
            return ApiResponse.problem(problem);
        }
    }

    /**
     * 요청 하나를 처리하고 응답을 {@code sink}로 흘려보낸다. HTTP 바인딩(server/bootstrap)이 쓰는 입구다.
     *
     * <p>응답을 언제 확정하는가:
     * <ul>
     *   <li>검색은 <b>첫 행을 쓰기 직전</b>에 상태 200과 헤더를 확정하고, 그 뒤 행은 엔진이 넘기는 대로
     *       {@code sink}의 출력에 쓴다. 행을 모으지 않는다. 행이 하나도 없으면 실행이 끝난 뒤 확정한다.</li>
     *   <li>통계·비교·필드 목록·사전·프리셋·장비 유형은 상한 안의 표 하나라 다 만든 뒤 한 번에 보낸다.</li>
     * </ul>
     *
     * <p>확정 <b>전</b>의 실패는 RFC 9457 오류 본문으로 {@code sink}에 나간다(예외가 아니다). 확정 <b>뒤</b>의
     * 실패는 {@link ResponseAbortedException}이다. 그때 호출자는 응답을 정상 종료하지 말고 연결을 끊어야
     * 한다 — 클라이언트가 잘린 JSON을 완결된 응답으로 받지 않게 하기 위해서다 (H4 결정 2).
     *
     * <p>스레드 안전하다. {@code sink}는 이 호출 하나만 쓴다.
     *
     * @param request 들어온 요청
     * @param sink 응답을 받을 곳. {@link ResponseSink#start}는 최대 한 번 불린다
     * @throws ResponseAbortedException 응답을 확정한 뒤 실패했거나 출력 자체가 실패했다
     */
    public void handle(ApiRequest request, ResponseSink sink) throws ResponseAbortedException {
        String requestId = RequestIds.of(request);
        StreamingResponse response = new StreamingResponse(sink, requestId);
        try {
            route(request, requestId, response);
        } catch (QueryException e) {
            response.fail(Problems.of(e, requestId), e);
        } catch (IOException | UncheckedIOException e) {
            throw response.outputFailed(e);
        } catch (RuntimeException e) {
            // 예상하지 못한 실패다. 원인을 응답에 담지 않는다. 호출자는 request_id로 서버 로그를 찾는다.
            response.fail(unexpected(requestId), e);
        }
    }

    /**
     * 요청 본문을 읽기도 전에 거절할 때 쓰는 오류 응답. 바인딩이 본문 크기 상한·문자 인코딩을 검사하고
     * 이 API에 넘기지 못하는 요청(문자 인코딩, 질의 문자열)에 쓴다. 상태·제목은 문제 유형 등록부를 따른다
     * ({@code common.bad-request}). 본문 크기 초과는 {@link #payloadTooLarge}다.
     *
     * @param request 헤더만 채운 요청. 요청 추적 ID를 여기서 정한다
     * @param detail 고정 문장. 외부 입력을 넣지 않는다
     */
    public ApiResponse badRequest(ApiRequest request, String detail) {
        return ApiResponse.problem(Problems.of(ProblemTypes.BAD_REQUEST, detail, RequestIds.of(request)));
    }

    /**
     * 본문이 크기 상한을 넘었을 때의 오류 응답: {@code 413 common.payload-too-large} (common.yaml §7).
     *
     * <p>{@code 400}과 나누는 이유: 클라이언트가 할 일이 다르다("고쳐라"와 "줄여라"). 본문을 끝까지 읽지 않고 거절하는
     * 일은 바인딩이 한다(Content-Length로 미리, 아니면 상한 + 1바이트에서).
     *
     * @param request 헤더만 채운 요청
     * @param limitBytes 넘은 상한(바이트). {@code detail}에 적는다
     */
    public ApiResponse payloadTooLarge(ApiRequest request, int limitBytes) {
        return ApiResponse.problem(Problems.of(ProblemTypes.PAYLOAD_TOO_LARGE,
                "본문이 상한 " + limitBytes + "바이트를 넘었다", RequestIds.of(request)));
    }

    private static Problem unexpected(String requestId) {
        return Problems.of(ProblemTypes.INTERNAL_ERROR, "요청을 처리할 수 없다", requestId);
    }

    private void route(ApiRequest request, String requestId, StreamingResponse response)
            throws QueryException, IOException {
        QueryCaller caller = identity.callerOf(request, requestId);
        if (SavedSearchEndpoints.handles(request.path()) || ExportEndpoints.handles(request.path())) {
            // 사람이 필요한 경로다. 바인딩은 savedSearches(request, actor)·jobs(request, requester)로 넘긴다 — 여기 오면 사람 없이
            // 들어온 것이라 받지 않는다(작업 주인을 가를 수 없다).
            response.complete(ApiResponse.problem(Problems.of(ProblemTypes.NOT_FOUND,
                    "그런 엔드포인트가 없다", requestId)));
            return;
        }
        if ("POST".equals(request.method())) {
            switch (request.path()) {
                case SEARCH_PATH:
                    search(request, caller, response);
                    return;
                case STATS_PATH:
                    response.complete(stats(request, caller));
                    return;
                case COMPARE_PATH:
                    response.complete(compare(request, caller));
                    return;
                case SuggestEndpoint.PATH:
                    response.complete(suggest.handle(request, caller));
                    return;
                case PARSE_PATH:
                    response.complete(ApiResponse.json(dslParse.write(JsonRequests.body(request.body())),
                            caller.requestId()));
                    return;
                default:
                    break;
            }
        } else if ("GET".equals(request.method())) {
            Optional<ApiResponse> found = get(request, caller);
            if (found.isPresent()) {
                response.complete(found.get());
                return;
            }
        }
        // 405를 쓰지 않는 이유: 문제 유형 등록부(spec/openapi/common.yaml §1)에 그 유형이 없다.
        response.complete(ApiResponse.problem(
                Problems.of(ProblemTypes.NOT_FOUND, "그런 엔드포인트가 없다", requestId)));
    }

    /** GET 엔드포인트. 경로가 GET 엔드포인트가 아니면 빈 값. */
    private Optional<ApiResponse> get(ApiRequest request, QueryCaller caller) throws QueryException {
        String path = request.path();
        String requestId = caller.requestId();
        switch (path) {
            case DEVICE_TYPES_PATH:
                return Optional.of(deviceTypes.handle(request, caller));
            case FIELDS_PATH:
                return Optional.of(fields(request, requestId));
            case PRESETS_PATH:
                return Optional.of(catalog.preset(request, requestId));
            case DICTIONARIES_PATH:
                return Optional.of(catalog.list(request, requestId));
            case ContentEndpoints.BOARDS_PATH:
                return Optional.of(content.list(request, caller));
            case ContentEndpoints.ENTITIES_PATH:
                return Optional.of(content.entities(request, caller));
            default:
                break;
        }
        if (path.startsWith(ContentEndpoints.BOARD_PREFIX)) {
            // ID 검증(ContentId 규칙)은 ContentEndpoints가 한다. '/'가 더 든 경로도 거기서 400이 된다.
            return Optional.of(content.board(request, path.substring(ContentEndpoints.BOARD_PREFIX.length()), caller));
        }
        if (path.startsWith(DICTIONARY_PREFIX)) {
            // 이름 검증(DictionaryName 규칙)은 CatalogEndpoints가 한다. '/'가 더 든 경로도 거기서 400이 된다.
            return Optional.of(catalog.dictionary(request, path.substring(DICTIONARY_PREFIX.length()), requestId));
        }
        return Optional.empty();
    }

    private void search(ApiRequest request, QueryCaller caller, StreamingResponse response) throws QueryException {
        SearchRequests.ParsedSearch parsed = searchRequests.read(JsonRequests.body(request.body()));
        // 행은 엔진에서 나오는 대로 출력으로 흘러간다. 중간에 리스트로 모으지 않는다.
        // 첫 행 직전에 응답을 확정한다 — 그 전의 실패는 아직 오류 본문으로 바꿀 수 있다.
        // 끊긴 스트림을 엔진별로 세기 위해 기록한다. 등록되지 않은 이름이면 아래 실행이 첫 바이트 전에 거절한다.
        response.engine(parsed.engine().orElseGet(executor.registry()::defaultEngineName));
        SearchResponseWriter writer = new SearchResponseWriter(response.streamJson(), response::commit);
        SearchExecution execution =
                executor.search(parsed.query(), caller, ExecutionOptions.ofEngine(parsed.engine()), writer);
        writer.finish(execution, caller.requestId());
        // 행이 없었으면 아직 확정 전이다. 모아 둔 본문 전체를 이제 보낸다.
        response.commit();
    }

    private ApiResponse stats(ApiRequest request, QueryCaller caller) throws QueryException {
        StatsRequests.ParsedStats parsed = statsRequests.read(JsonRequests.body(request.body()));
        StringBuilder out = new StringBuilder(RESPONSE_BUFFER_HINT);
        StatsResponseWriter.write(out,
                executor.aggregate(parsed.query(), caller, ExecutionOptions.ofEngine(parsed.engine())),
                caller.requestId(), dataAsOf.get().get());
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

    /**
     * 응답을 메모리에 받는 출력. {@link #handle(ApiRequest)} 전용이다.
     *
     * <p>자기 자신을 출력으로 돌려준다. 내부 버퍼를 그대로 내주면 응답이 끝난 뒤에도 바깥에서 고칠 수 있다.
     */
    private static final class BufferedSink implements ResponseSink, Appendable {

        private final StringBuilder body = new StringBuilder(RESPONSE_BUFFER_HINT);
        private int status;
        private String contentType = ApiResponse.JSON;
        private Map<String, String> headers = Map.of();
        /** 파일 본문. 버퍼로 읽어 들이지 않고 경로만 넘긴다 — 받는 쪽(테스트)이 바이트를 직접 본다. */
        private Optional<ApiResponse.FileBody> file = Optional.empty();

        @Override
        public void sendFile(int status, String contentType, Map<String, String> headers, java.nio.file.Path path,
                long length) {
            this.status = status;
            this.contentType = contentType;
            this.headers = Map.copyOf(headers);
            this.file = Optional.of(new ApiResponse.FileBody(path, length));
        }

        @Override
        public Appendable start(int status, String contentType, Map<String, String> headers) {
            this.status = status;
            this.contentType = contentType;
            this.headers = Map.copyOf(headers);
            return this;
        }

        @Override
        public Appendable append(CharSequence text) {
            body.append(text);
            return this;
        }

        @Override
        public Appendable append(CharSequence text, int start, int end) {
            body.append(text, start, end);
            return this;
        }

        @Override
        public Appendable append(char c) {
            body.append(c);
            return this;
        }

        ApiResponse response() {
            return new ApiResponse(status, contentType, headers, body.toString(), file);
        }
    }
}
