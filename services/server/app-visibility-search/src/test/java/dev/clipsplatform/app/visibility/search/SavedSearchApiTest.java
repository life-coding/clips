package dev.clipsplatform.app.visibility.search;

// 저장된 검색 API (J42, data-query.yaml createSavedSearch 등): 권한(읽기 관리자는 개인 검색만), 주인 규칙(남의 공유 403·남의 개인 404),
// 목록(내 것 + 공유), 저장 때 DSL 해석, 상한, 계약 모양. 저장소는 메모리 구현이다 — SQL은 JdbcSavedSearchStoreIT(data-query)가 본다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.saved.SavedSearch;
import dev.clipsplatform.data.query.saved.SavedSearchActor;
import dev.clipsplatform.data.query.saved.SavedSearchStore;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class SavedSearchApiTest {

    private static final String PATH = SavedSearchEndpoints.PATH;
    private static final SavedSearchActor ADMIN = new SavedSearchActor("u-admin", "관리자", true);
    private static final SavedSearchActor OTHER_ADMIN = new SavedSearchActor("u-other", "다른 관리자", true);
    private static final SavedSearchActor READONLY = new SavedSearchActor("u-read", "읽기 관리자", false);

    private final MemoryStore store = new MemoryStore();
    private final QueryApi api = api(store);
    private final OpenApiSchema spec = new OpenApiSchema();

    private static QueryApi api(SavedSearchStore store) {
        QueryApi api = ApiFixture.api();
        api.useSavedSearches(store, Clock.fixed(Instant.parse("2026-12-25T00:00:00Z"), ZoneOffset.UTC));
        return api;
    }

    private static String input(String name, String visibility, String dsl) {
        return "{\"name\":" + Json.of(name).toJson() + ",\"visibility\":\"" + visibility + "\",\"dsl\":"
                + Json.of(dsl).toJson() + ",\"time\":{\"relative_seconds\":3600},\"columns\":[\"src_ip\",\"action\"]}";
    }

    private ApiResponse create(SavedSearchActor actor, String body) {
        return api.savedSearches(ApiRequest.post(PATH, body), actor);
    }

    private ApiResponse call(String method, String path, String body, SavedSearchActor actor) {
        return api.savedSearches(new ApiRequest(method, path, Map.of(), Map.of(), body), actor);
    }

    private String idOf(ApiResponse created) {
        return JsonAt.text(ApiFixture.parse(created.body()), "/id");
    }

    @Test
    @DisplayName("읽기 관리자도 개인 검색은 저장한다 — 201, 계약 모양")
    void readonlySavesPrivate() {
        ApiResponse response = create(READONLY, input("내 검색", "private", "10.1.2.3"));
        assertEquals(201, response.status(), response.body());
        JsonObject body = ApiFixture.parse(response.body());
        assertEquals(List.of(), spec.violations("SavedSearch", body));
        assertTrue(JsonAt.bool(body, "/mine"));
        assertEquals("u-read", JsonAt.text(body, "/owner/user_id"));
        assertEquals(3600, JsonAt.number(body, "/time/relative_seconds"));
    }

    @Test
    @DisplayName("읽기 관리자는 공유 검색을 만들 수 없다 — 403, 아무것도 저장하지 않는다")
    void readonlyCannotShare() {
        ApiResponse response = create(READONLY, input("공유", "shared", "action = deny"));
        assertEquals(403, response.status());
        assertEquals("urn:problem:common.forbidden", JsonAt.text(ApiFixture.parse(response.body()), "/type"));
        assertEquals(0, store.rows.size());
    }

    @Test
    @DisplayName("읽기 관리자는 자기 개인 검색을 공유로 바꿀 수도 없다")
    void readonlyCannotPromoteToShared() {
        String id = idOf(create(READONLY, input("내 검색", "private", "alice")));
        ApiResponse response = call("PUT", PATH + "/" + id, input("내 검색", "shared", "alice"), READONLY);
        assertEquals(403, response.status());
    }

    @Test
    @DisplayName("목록 = 내 것 전부 + 남의 공유. 남의 개인은 보이지 않는다")
    void listShowsMineAndShared() {
        create(ADMIN, input("관리자 개인", "private", "alice"));
        create(ADMIN, input("관리자 공유", "shared", "action = deny"));
        create(READONLY, input("읽기 개인", "private", "10.1.2.3"));
        JsonObject list = ApiFixture.parse(call("GET", PATH, "", READONLY).body());
        assertEquals(List.of(), spec.violations("SavedSearchList", list));
        List<String> names = new ArrayList<>();
        for (int i = 0; i < JsonAt.size(list, "/items"); i++) {
            names.add(JsonAt.text(list, "/items/" + i + "/name"));
        }
        assertEquals(List.of("관리자 공유", "읽기 개인"), names.stream().sorted().toList());
    }

    @Test
    @DisplayName("주인만 고치고 지운다: 남의 공유는 403, 남의 개인은 404(있는지 알리지 않는다)")
    void ownerRules() {
        String shared = idOf(create(ADMIN, input("공유", "shared", "alice")));
        String mine = idOf(create(ADMIN, input("개인", "private", "alice")));
        assertEquals(403, call("PUT", PATH + "/" + shared, input("x", "shared", "alice"), OTHER_ADMIN).status());
        assertEquals(403, call("DELETE", PATH + "/" + shared, "", OTHER_ADMIN).status());
        assertEquals(404, call("PUT", PATH + "/" + mine, input("x", "private", "alice"), OTHER_ADMIN).status());
        assertEquals(404, call("DELETE", PATH + "/" + mine, "", READONLY).status());
        assertEquals(404, call("DELETE", PATH + "/" + UUID.randomUUID(), "", ADMIN).status());
        assertEquals(404, call("DELETE", PATH + "/NOT-A-UUID", "", ADMIN).status());

        ApiResponse updated = call("PUT", PATH + "/" + mine, input("새 이름", "private", "bob"), ADMIN);
        assertEquals(200, updated.status(), updated.body());
        assertEquals("새 이름", JsonAt.text(ApiFixture.parse(updated.body()), "/name"));
        assertEquals(204, call("DELETE", PATH + "/" + mine, "", ADMIN).status());
        assertEquals(1, store.rows.size());
    }

    @Test
    @DisplayName("저장할 때 DSL을 검색과 같은 파서로 해석한다 — 틀리면 dsl-parse-error와 열")
    void dslIsParsedOnSave() {
        ApiResponse response = create(ADMIN, input("틀림", "private", "action = deny AND"));
        assertEquals(400, response.status());
        JsonObject problem = ApiFixture.parse(response.body());
        assertEquals("urn:problem:data.query.dsl-parse-error", JsonAt.text(problem, "/type"));
        assertTrue(JsonAt.number(problem, "/errors/0/column") > 0);
        assertEquals(400, create(ADMIN, input("숫자", "private", "445")).status(), "맨 숫자도 검색과 같게 거절");
    }

    @Test
    @DisplayName("본문 검사: 빈 이름·제어문자·모르는 칸·절대 기간 순서·열 이름 모양")
    void validatesInput() {
        assertEquals(400, create(ADMIN, input("   ", "private", "")).status());
        assertEquals(400, create(ADMIN, input("a\u0007b", "private", "")).status());
        assertEquals(400, create(ADMIN, "{\"name\":\"a\",\"visibility\":\"private\",\"dsl\":\"\","
                + "\"time\":{\"relative_seconds\":3600},\"owner\":\"x\"}").status(), "주인을 본문에서 받지 않는다");
        assertEquals(400, create(ADMIN, "{\"name\":\"a\",\"visibility\":\"private\",\"dsl\":\"\","
                + "\"time\":{\"from\":\"2026-12-02T00:00:00Z\",\"to\":\"2026-12-01T00:00:00Z\"}}").status());
        assertEquals(400, create(ADMIN, "{\"name\":\"a\",\"visibility\":\"private\",\"dsl\":\"\","
                + "\"time\":{\"relative_seconds\":3600},\"columns\":[\"a b\"]}").status());
        ApiResponse absolute = create(ADMIN, "{\"name\":\"a\",\"visibility\":\"private\",\"dsl\":\"\","
                + "\"time\":{\"from\":\"2026-12-01T00:00:00+09:00\",\"to\":\"2026-12-02T00:00:00Z\"},\"view_state\":\"v1\"}");
        assertEquals(201, absolute.status(), absolute.body());
        JsonObject body = ApiFixture.parse(absolute.body());
        assertEquals("2026-11-30T15:00:00Z", JsonAt.text(body, "/time/from"));
        assertTrue(JsonAt.isNull(body, "/columns"));
        assertEquals(List.of(), spec.violations("SavedSearch", body));
    }

    @Test
    @DisplayName("상한을 넘으면 422 saved-search-limit")
    void limit() {
        store.limitReached = true;
        ApiResponse response = create(ADMIN, input("a", "private", ""));
        assertEquals(422, response.status());
        assertEquals("urn:problem:data.query.saved-search-limit", JsonAt.text(ApiFixture.parse(response.body()), "/type"));
    }

    @Test
    @DisplayName("저장소를 꽂지 않으면 503, 사람 없이 handle로 들어오면 404")
    void unavailableWithoutStore() {
        QueryApi bare = ApiFixture.api();
        assertEquals(503, bare.savedSearches(ApiRequest.get(PATH, Map.of()), ADMIN).status());
        assertEquals(404, api.handle(ApiRequest.get(PATH, Map.of())).status());
    }

    /** 테넌트·순서·상한을 흉내 내는 메모리 저장소. */
    private static final class MemoryStore implements SavedSearchStore {

        private final Map<UUID, SavedSearch> rows = new LinkedHashMap<>();
        private boolean limitReached;

        @Override
        public synchronized List<SavedSearch> visibleTo(long tenantId, String userId) {
            return rows.values().stream()
                    .filter(s -> s.tenantId() == tenantId)
                    .filter(s -> s.ownerUserId().equals(userId) || s.visibility() == SavedSearch.Visibility.SHARED)
                    .sorted(Comparator.comparing(SavedSearch::updatedAt).reversed())
                    .toList();
        }

        @Override
        public synchronized Optional<SavedSearch> find(long tenantId, UUID id) {
            return Optional.ofNullable(rows.get(id)).filter(s -> s.tenantId() == tenantId);
        }

        @Override
        public synchronized void insert(SavedSearch search) throws LimitExceededException {
            if (limitReached) {
                throw new LimitExceededException("저장된 검색은 사람마다 100개까지다");
            }
            rows.put(search.id(), search);
        }

        @Override
        public synchronized boolean update(SavedSearch search) {
            return rows.replace(search.id(), search) != null;
        }

        @Override
        public synchronized boolean delete(long tenantId, UUID id) {
            return find(tenantId, id).isPresent() && rows.remove(id) != null;
        }
    }

    @Test
    @DisplayName("공유 검색의 mine은 주인에게만 참")
    void mineFlag() {
        create(ADMIN, input("공유", "shared", "alice"));
        JsonObject list = ApiFixture.parse(call("GET", PATH, "", READONLY).body());
        assertFalse(JsonAt.bool(list, "/items/0/mine"));
        assertEquals("관리자", JsonAt.text(list, "/items/0/owner/display_name"));
    }
}
