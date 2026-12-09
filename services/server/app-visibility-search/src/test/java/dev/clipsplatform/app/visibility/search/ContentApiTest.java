package dev.clipsplatform.app.visibility.search;

// GET /api/v1/content/boards{,/{boardId}}가 spec/openapi/content.yaml대로 동작하는지 본다 (H14).
// 펼치기 규칙의 경우별 검증은 data-query의 ContentBoardsTest가 한다. 여기서는 HTTP 모양과 응답 스키마를 본다.
// 화면·장비 이름을 테스트에 적지 않고 콘텐츠 팩에서 고른다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.QueryEngineRegistry;
import dev.clipsplatform.data.query.QueryExecutor;
import dev.clipsplatform.data.query.QueryLimits;
import dev.clipsplatform.data.query.catalog.DisplayDictionaries;
import dev.clipsplatform.data.query.catalog.SearchPresets;
import dev.clipsplatform.data.query.content.ContentBoards;
import dev.clipsplatform.data.query.content.ContentPack;
import dev.clipsplatform.data.query.content.RegisteredDeviceTypes;
import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ContentApiTest {

    private static final String BOARDS = "/api/v1/content/boards";
    private static final String BAD_REQUEST = "urn:problem:common.bad-request";
    private static final String NOT_FOUND = "urn:problem:common.not-found";

    private final QueryApi api = ApiFixture.api();
    private final OpenApiSchema schema = new OpenApiSchema();
    private final ContentPack pack = ContentPack.load();

    private ApiResponse get(QueryApi target, String path, Map<String, List<String>> parameters,
            Optional<String> ifNoneMatch) {
        return CatalogApiTest.get(target, path, parameters, ifNoneMatch);
    }

    @Test
    @DisplayName("목록: 200, ETag, BoardListResponse 모양, 화면 전부(메뉴 없는 화면 포함)")
    void list() {
        ApiResponse response = get(api, BOARDS, Map.of(), Optional.empty());
        assertEquals(200, response.status(), response.body());
        assertTrue(response.headers().containsKey(EntityTags.ETAG_HEADER));
        JsonObject body = ApiFixture.parse(response.body());
        assertEquals(List.of(), schema.violationsInContent("BoardListResponse", body));
        assertEquals(pack.packVersion(), JsonAt.text(body, "/pack_version"));
        assertEquals(pack.boards().size(), ((JsonArray) body.find("items").orElseThrow()).size());
    }

    @Test
    @DisplayName("목록 menu 인자: 그 구역의 메뉴 화면만. 목록 밖 값은 400")
    void listMenu() {
        for (String section : ContentBoards.MENU_SECTIONS) {
            ApiResponse response = get(api, BOARDS, Map.of("menu", List.of(section)), Optional.empty());
            assertEquals(200, response.status());
            for (Json item : ((JsonArray) ApiFixture.parse(response.body()).find("items").orElseThrow()).items()) {
                assertEquals(section, JsonAt.text(item, "/menu/section"));
            }
        }
        ApiResponse bad = get(api, BOARDS, Map.of("menu", List.of("<script>")), Optional.empty());
        assertEquals(400, bad.status());
        assertEquals(BAD_REQUEST, JsonAt.text(ApiFixture.parse(bad.body()), "/type"));
    }

    @Test
    @DisplayName("화면 하나: 모든 화면이 200이고 Board 모양이다. 위젯 원천은 IR 틀(기간 없음)이다")
    void everyBoardMatchesSchema() {
        for (String id : pack.boards().keySet()) {
            ApiResponse response = get(api, BOARDS + "/" + id, Map.of(), Optional.empty());
            assertEquals(200, response.status(), id + ": " + response.body());
            JsonObject body = ApiFixture.parse(response.body());
            assertEquals(List.of(), schema.violationsInContent("Board", body), id);
            assertFalse(response.body().contains("const_ref"), id);
            assertFalse(response.body().contains("time_range"), id + ": 기간은 화면이 더한다");
        }
    }

    @Test
    @DisplayName("If-None-Match가 ETag와 같으면 304, 화면마다 ETag가 다르다")
    void conditionalRequests() {
        String first = pack.boards().keySet().iterator().next();
        ApiResponse response = get(api, BOARDS + "/" + first, Map.of(), Optional.empty());
        String etag = response.headers().get(EntityTags.ETAG_HEADER);
        ApiResponse again = get(api, BOARDS + "/" + first, Map.of(), Optional.of(etag));
        assertEquals(304, again.status());
        assertEquals("", again.body());
        String list = get(api, BOARDS, Map.of(), Optional.empty()).headers().get(EntityTags.ETAG_HEADER);
        assertNotEquals(etag, list);
        assertEquals(200, get(api, BOARDS + "/" + first, Map.of(), Optional.of("\"other\"")).status());
    }

    @Test
    @DisplayName("잘못된 ID는 400, 없는 화면은 404")
    void badAndUnknownIds() {
        for (String id : List.of("..", "UPPER.case", "a/b.c", "x".repeat(200))) {
            ApiResponse response = get(api, BOARDS + "/" + id, Map.of(), Optional.empty());
            assertEquals(400, response.status(), id);
            assertEquals(BAD_REQUEST, JsonAt.text(ApiFixture.parse(response.body()), "/type"));
        }
        ApiResponse missing = get(api, BOARDS + "/no.such_board", Map.of(), Optional.empty());
        assertEquals(404, missing.status());
        assertEquals(NOT_FOUND, JsonAt.text(ApiFixture.parse(missing.body()), "/type"));
    }

    @Test
    @DisplayName("SC-D4: 등록 장비가 없는 테넌트에서는 장비 유형이 있는 화면이 흐리고, 장비를 등록하면 ETag가 바뀐다")
    void disabledWithoutDevices() {
        QueryApi empty = apiWith(tenant -> Optional.of(Set.of()));
        ApiResponse emptyList = get(empty, BOARDS, Map.of(), Optional.empty());
        int disabled = 0;
        long anyCode = -1;
        for (Json item : ((JsonArray) ApiFixture.parse(emptyList.body()).find("items").orElseThrow()).items()) {
            JsonArray types = (JsonArray) ((JsonObject) item).find("device_types").orElseThrow();
            boolean enabled = JsonAt.bool(item, "/enabled");
            assertEquals(types.size() == 0, enabled, JsonAt.text(item, "/id"));
            if (!enabled) {
                disabled++;
                assertEquals("no_registered_device", JsonAt.text(item, "/disabled_reason"));
                anyCode = JsonAt.number(types.get(0), "/code");
            }
        }
        assertTrue(disabled > 0, "장비 유형이 있는 화면이 콘텐츠에 있어야 한다");
        long code = anyCode;
        QueryApi registered = apiWith(tenant -> Optional.of(Set.of(code)));
        ApiResponse registeredList = get(registered, BOARDS, Map.of(), Optional.empty());
        assertNotEquals(emptyList.headers().get(EntityTags.ETAG_HEADER),
                registeredList.headers().get(EntityTags.ETAG_HEADER));
        assertTrue(registeredList.body().contains("\"enabled\":true"));
    }

    private static QueryApi apiWith(RegisteredDeviceTypes registered) {
        InMemoryQueryEngine engine = new InMemoryQueryEngine(ApiFixture.PRIMARY_ENGINE, ApiFixture.records());
        FieldRegistry fields = SchemaFieldRegistry.load();
        DisplayDictionaries dictionaries = DisplayDictionaries.load();
        QueryExecutor executor = new QueryExecutor(new QueryEngineRegistry(List.of(engine)), fields,
                QueryLimits.defaults());
        return new QueryApi(executor, fields, RequestIdentity.development(), dictionaries,
                SearchPresets.load(dictionaries, fields), new ContentBoards(ContentPack.load(), dictionaries, fields,
                        engine.capabilities(), Optional.empty(), registered));
    }
}
