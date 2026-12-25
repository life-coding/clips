package dev.clipsplatform.app.visibility.search;

// /api/v1/logs/saved-searches — 저장된 검색 목록·만들기·고치기·지우기 (작업 J42, spec/openapi/data-query.yaml).
//
// 권한 규칙(계약 createSavedSearch): 경로 분류는 view라 읽기 관리자도 들어온다. 공유(shared)는 여기서 주체의 change를 본다.
// 고치기·지우기는 주인만 — 남의 공유는 403, 남의 개인·없는 ID는 404(있는지조차 알리지 않는다).

import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryCaller;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.dsl.DslParser;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNull;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.saved.SavedSearch;
import dev.clipsplatform.data.query.saved.SavedSearchActor;
import dev.clipsplatform.data.query.saved.SavedSearchStorageException;
import dev.clipsplatform.data.query.saved.SavedSearchStore;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 저장된 검색 엔드포인트. 불변이고 저장소가 스레드 안전하므로 스레드 안전하다.
 */
public final class SavedSearchEndpoints {

    /** 목록·만들기. */
    public static final String PATH = "/api/v1/logs/saved-searches";

    private static final String PREFIX = PATH + "/";

    private static final Set<String> MEMBERS = Set.of("name", "visibility", "dsl", "time", "columns", "view_state");

    /** data-query.yaml {@code SavedSearchInput} 상한. */
    private static final int MAX_NAME = 128;
    private static final int MAX_DSL = 8192;
    private static final int MAX_COLUMNS = 64;
    private static final int MAX_VIEW_STATE = 16_384;
    private static final int MIN_RELATIVE = 60;
    private static final int MAX_RELATIVE = 34_560_000;

    /** {@code SavedSearchId} — 서버가 만드는 소문자 UUID. */
    private static final Pattern ID = Pattern.compile("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$");

    /** common.yaml {@code FieldName}. */
    private static final Pattern FIELD_NAME = Pattern.compile("^[A-Za-z_][A-Za-z0-9_.-]{0,127}$");

    private final SavedSearchStore store;
    private final DslParser parser;
    private final Clock clock;

    /**
     * @param store 저장소
     * @param parser 검색과 같은 파서 — 저장할 때 DSL을 해석해 본다(계약)
     * @param clock 만든·고친 시각
     */
    @SuppressFBWarnings(value = "EI_EXPOSE_REP2", justification = "공유 저장소(스레드 안전)를 그대로 쓴다 — 복사할 대상이 아니다")
    public SavedSearchEndpoints(SavedSearchStore store, DslParser parser, Clock clock) {
        this.store = store;
        this.parser = parser;
        this.clock = clock;
    }

    /** 이 경로가 저장된 검색인가. */
    public static boolean handles(String path) {
        return PATH.equals(path) || path.startsWith(PREFIX);
    }

    /**
     * 요청 하나. 예외를 밖으로 내지 않는다 — 모든 실패는 RFC 9457 본문이다.
     *
     * @param caller 테넌트·요청 ID(세션의 주체에서)
     * @param actor 부른 사람(세션의 주체에서)
     */
    ApiResponse handle(ApiRequest request, QueryCaller caller, SavedSearchActor actor) {
        try {
            return route(request, caller, actor);
        } catch (QueryException e) {
            return ApiResponse.problem(Problems.of(e, caller.requestId()));
        } catch (SavedSearchStorageException e) {
            // 원인(SQL·접속 정보)을 응답에 담지 않는다(coding-rules §3.4). 호출자는 request_id로 서버 로그를 찾는다.
            System.getLogger(SavedSearchEndpoints.class.getName()).log(System.Logger.Level.WARNING,
                    "저장된 검색 저장소 실패: request_id={0}, 원인={1}", caller.requestId(),
                    e.getCause() == null ? "-" : e.getCause().getClass().getName());
            return problem(ProblemTypes.SERVICE_UNAVAILABLE, "저장된 검색 저장소를 쓸 수 없다", caller);
        }
    }

    private ApiResponse route(ApiRequest request, QueryCaller caller, SavedSearchActor actor) throws QueryException {
        String path = request.path();
        String method = request.method();
        if (PATH.equals(path)) {
            if ("GET".equals(method)) {
                return list(caller, actor);
            }
            if ("POST".equals(method)) {
                return create(request, caller, actor);
            }
            return problem(ProblemTypes.NOT_FOUND, "그런 엔드포인트가 없다", caller);
        }
        String id = path.substring(PREFIX.length());
        if (!ID.matcher(id).matches()) {
            return problem(ProblemTypes.NOT_FOUND, "저장된 검색이 없다", caller);
        }
        UUID uuid = UUID.fromString(id);
        if ("PUT".equals(method)) {
            return update(uuid, request, caller, actor);
        }
        if ("DELETE".equals(method)) {
            return delete(uuid, caller, actor);
        }
        return problem(ProblemTypes.NOT_FOUND, "그런 엔드포인트가 없다", caller);
    }

    private ApiResponse list(QueryCaller caller, SavedSearchActor actor) {
        List<Json> items = new ArrayList<>();
        for (SavedSearch search : store.visibleTo(caller.tenantId(), actor.userId())) {
            items.add(json(search, actor));
        }
        return ApiResponse.json(JsonObject.builder().put("items", JsonArray.of(items)).build().toJson(),
                caller.requestId());
    }

    private ApiResponse create(ApiRequest request, QueryCaller caller, SavedSearchActor actor) throws QueryException {
        Input input = read(request.body());
        if (input.visibility() == SavedSearch.Visibility.SHARED && !actor.canShare()) {
            return problem(ProblemTypes.FORBIDDEN, "공유 검색은 변경 권한(일반 관리자 이상)이 있어야 만든다. 개인 검색으로 저장한다", caller);
        }
        Instant now = clock.instant();
        SavedSearch search = new SavedSearch(UUID.randomUUID(), caller.tenantId(), actor.userId(), displayName(actor),
                input.name(), input.visibility(), input.dsl(), input.time(), input.columns(), input.viewState(), now, now);
        try {
            store.insert(search);
        } catch (SavedSearchStore.LimitExceededException e) {
            return problem(ProblemTypes.SAVED_SEARCH_LIMIT, e.getMessage(), caller);
        }
        return new ApiResponse(201, ApiResponse.JSON, Map.of("X-Request-Id", caller.requestId()),
                json(search, actor).toJson());
    }

    private ApiResponse update(UUID id, ApiRequest request, QueryCaller caller, SavedSearchActor actor)
            throws QueryException {
        Optional<SavedSearch> found = owned(id, caller, actor);
        if (found.isEmpty()) {
            return denial(id, caller);
        }
        Input input = read(request.body());
        if (input.visibility() == SavedSearch.Visibility.SHARED && !actor.canShare()) {
            return problem(ProblemTypes.FORBIDDEN, "공유 검색은 변경 권한(일반 관리자 이상)이 있어야 만든다", caller);
        }
        SavedSearch before = found.get();
        SavedSearch after = new SavedSearch(before.id(), before.tenantId(), before.ownerUserId(),
                before.ownerDisplayName(), input.name(), input.visibility(), input.dsl(), input.time(), input.columns(),
                input.viewState(), before.createdAt(), clock.instant());
        try {
            if (!store.update(after)) {
                return problem(ProblemTypes.NOT_FOUND, "저장된 검색이 없다", caller);
            }
        } catch (SavedSearchStore.LimitExceededException e) {
            return problem(ProblemTypes.SAVED_SEARCH_LIMIT, e.getMessage(), caller);
        }
        return ApiResponse.json(json(after, actor).toJson(), caller.requestId());
    }

    private ApiResponse delete(UUID id, QueryCaller caller, SavedSearchActor actor) {
        if (owned(id, caller, actor).isEmpty()) {
            return denial(id, caller);
        }
        if (!store.delete(caller.tenantId(), id)) {
            return problem(ProblemTypes.NOT_FOUND, "저장된 검색이 없다", caller);
        }
        return new ApiResponse(204, ApiResponse.JSON, Map.of("X-Request-Id", caller.requestId()), "");
    }

    /** 주인인 것만. */
    private Optional<SavedSearch> owned(UUID id, QueryCaller caller, SavedSearchActor actor) {
        return store.find(caller.tenantId(), id).filter(search -> search.ownerUserId().equals(actor.userId()));
    }

    /** 주인이 아닐 때: 남의 공유는 403, 남의 개인·없음은 404(있는지 알리지 않는다). */
    private ApiResponse denial(UUID id, QueryCaller caller) {
        boolean sharedByOther = store.find(caller.tenantId(), id)
                .map(search -> search.visibility() == SavedSearch.Visibility.SHARED).orElse(false);
        return sharedByOther
                ? problem(ProblemTypes.FORBIDDEN, "남이 공유한 검색은 만든 사람만 고치거나 지운다", caller)
                : problem(ProblemTypes.NOT_FOUND, "저장된 검색이 없다", caller);
    }

    private record Input(String name, SavedSearch.Visibility visibility, String dsl, SavedSearch.Time time,
            Optional<List<String>> columns, Optional<String> viewState) {
    }

    private Input read(String body) throws QueryException {
        JsonObject node = JsonRequests.body(body);
        JsonRequests.allowOnly(node, "", MEMBERS);
        String name = JsonRequests.string(JsonRequests.require(node, "name", ""), "/name").strip();
        if (name.isEmpty() || name.length() > MAX_NAME || name.chars().anyMatch(Character::isISOControl)) {
            throw JsonRequests.badRequest("/name", "이름은 제어문자 없이 1~" + MAX_NAME + "자다");
        }
        String visibilityText = JsonRequests.string(JsonRequests.require(node, "visibility", ""), "/visibility");
        SavedSearch.Visibility visibility = SavedSearch.Visibility.of(visibilityText)
                .orElseThrow(() -> JsonRequests.badRequest("/visibility", "visibility는 private 또는 shared다"));
        String dsl = JsonRequests.string(JsonRequests.require(node, "dsl", ""), "/dsl");
        if (dsl.length() > MAX_DSL) {
            throw JsonRequests.badRequest("/dsl", "dsl은 " + MAX_DSL + "자 이하다");
        }
        // 검색과 같은 파서로 해석해 본다 — 저장해 두고 열 때마다 오류가 나는 검색을 만들지 않는다.
        parser.parse(dsl);
        SavedSearch.Time time = time(JsonRequests.require(node, "time", ""));
        Optional<List<String>> columns = columns(node.find("columns"));
        Optional<String> viewState = viewState(node.find("view_state"));
        return new Input(name, visibility, dsl, time, columns, viewState);
    }

    private static SavedSearch.Time time(Json value) throws QueryException {
        if (!(value instanceof JsonObject object)) {
            throw JsonRequests.badRequest("/time", "time은 객체다");
        }
        if (object.has("relative_seconds")) {
            JsonRequests.allowOnly(object, "/time", Set.of("relative_seconds"));
            return SavedSearch.Time.relative(JsonRequests.integer(object.members().get("relative_seconds"),
                    "/time/relative_seconds", MIN_RELATIVE, MAX_RELATIVE));
        }
        JsonRequests.allowOnly(object, "/time", Set.of("from", "to"));
        Instant from = instant(JsonRequests.require(object, "from", "/time"), "/time/from");
        Instant to = instant(JsonRequests.require(object, "to", "/time"), "/time/to");
        if (!from.isBefore(to)) {
            throw JsonRequests.at(ProblemTypes.INVALID_TIME_RANGE, "/time/to", "to는 from보다 커야 한다");
        }
        return SavedSearch.Time.absolute(from, to);
    }

    private static Instant instant(Json value, String pointer) throws QueryException {
        try {
            return OffsetDateTime.parse(JsonRequests.string(value, pointer), DateTimeFormatter.ISO_OFFSET_DATE_TIME)
                    .toInstant();
        } catch (DateTimeParseException e) {
            throw JsonRequests.badRequest(pointer, "RFC 3339 시각이어야 한다");
        }
    }

    private static Optional<List<String>> columns(Optional<Json> value) throws QueryException {
        if (value.isEmpty() || value.get() instanceof JsonNull) {
            return Optional.empty();
        }
        List<String> names = JsonRequests.strings(value.get(), "/columns", 0, MAX_COLUMNS);
        for (int i = 0; i < names.size(); i++) {
            if (!FIELD_NAME.matcher(names.get(i)).matches()) {
                throw JsonRequests.badRequest("/columns/" + i, "필드 이름 모양이 아니다");
            }
        }
        return Optional.of(names);
    }

    private static Optional<String> viewState(Optional<Json> value) throws QueryException {
        if (value.isEmpty() || value.get() instanceof JsonNull) {
            return Optional.empty();
        }
        String text = JsonRequests.string(value.get(), "/view_state");
        if (text.length() > MAX_VIEW_STATE) {
            throw JsonRequests.badRequest("/view_state", "view_state는 " + MAX_VIEW_STATE + "자 이하다");
        }
        return Optional.of(text);
    }

    /** 표시 이름은 계약 상한(128자)으로 자른다 — 계정의 이름 상한과 같아 보통은 그대로다. */
    private static String displayName(SavedSearchActor actor) {
        String name = actor.displayName();
        return name.length() > MAX_NAME ? name.substring(0, MAX_NAME) : name;
    }

    private static JsonObject json(SavedSearch search, SavedSearchActor actor) {
        JsonObject.Builder time = JsonObject.builder();
        if (search.time().relativeSeconds().isPresent()) {
            time.put("relative_seconds", search.time().relativeSeconds().getAsInt());
        } else {
            time.put("from", search.time().from().orElseThrow().toString())
                    .put("to", search.time().to().orElseThrow().toString());
        }
        return JsonObject.builder()
                .put("id", search.id().toString())
                .put("name", search.name())
                .put("visibility", search.visibility().wire())
                .put("dsl", search.dsl())
                .put("time", time.build())
                .put("columns", search.columns().<Json>map(c -> JsonArray.of(c.stream().map(Json::of).toList()))
                        .orElseGet(Json::ofNull))
                .put("view_state", search.viewState().map(Json::of).orElseGet(Json::ofNull))
                .put("owner", JsonObject.builder().put("user_id", search.ownerUserId())
                        .put("display_name", search.ownerDisplayName()).build())
                .put("mine", search.ownerUserId().equals(actor.userId()))
                .put("created_at", search.createdAt().toString())
                .put("updated_at", search.updatedAt().toString())
                .build();
    }

    private static ApiResponse problem(String type, String detail, QueryCaller caller) {
        return ApiResponse.problem(Problems.of(type, detail, caller.requestId()));
    }
}
