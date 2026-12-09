package dev.clipsplatform.app.visibility.search;

// GET /api/v1/content/boards{,/{boardId}}·/entities가 spec/openapi/content.yaml대로 동작하는지 본다 (H14, H16).
// 옛 모양 = 실제 콘텐츠 팩, 새 모양(S11-IA 보기·누르기·개체 사전) = spec/content/examples를 묶은 팩.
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
import dev.clipsplatform.data.query.json.JsonWriter;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ContentApiTest {

    private static final String BOARDS = "/api/v1/content/boards";
    private static final String ENTITIES = "/api/v1/content/entities";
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
            // 상수는 질의·드릴다운에서 풀린다. 위젯 interaction의 타일 conditions만 이름(const_ref)을 남긴다(content.yaml).
            for (Json widget : ((JsonObject) body.find("widgets").orElseThrow()).members().values()) {
                for (String part : List.of("source", "viz", "drilldown")) {
                    assertFalse(write(((JsonObject) widget).find(part).orElseThrow()).contains("const_ref"),
                            id + " " + part);
                }
            }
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

    @Test
    @DisplayName("S11-IA 새 모양(예제 팩): 모든 화면이 Board 모양(views·filter_fields·interaction 포함)이고 tabs·selector·drawer가 있다")
    void newShapeBoardsMatchSchema() {
        ContentPack examples = examplePack();
        QueryApi api = apiWith(examples, RegisteredDeviceTypes.UNKNOWN);
        Set<String> presentations = new java.util.HashSet<>();
        for (String id : examples.boards().keySet()) {
            ApiResponse response = get(api, BOARDS + "/" + id, Map.of(), Optional.empty());
            assertEquals(200, response.status(), id + ": " + response.body());
            JsonObject body = ApiFixture.parse(response.body());
            assertEquals(List.of(), schema.violationsInContent("Board", body), id);
            presentations.add(JsonAt.text(body, "/presentation"));
            assertTrue(body.has("filter_fields"), id);
        }
        assertEquals(Set.of("page", "tabs", "selector", "drawer"), presentations);
        JsonObject list = ApiFixture.parse(get(api, BOARDS, Map.of(), Optional.empty()).body());
        assertEquals(List.of(), schema.violationsInContent("BoardListResponse", list));
    }

    @Test
    @DisplayName("개체 사전: 200, ETag·304, EntityListResponse 모양. 옛 팩(entities 없음)은 빈 목록")
    void entities() {
        QueryApi api = apiWith(examplePack(), RegisteredDeviceTypes.UNKNOWN);
        ApiResponse response = get(api, ENTITIES, Map.of(), Optional.empty());
        assertEquals(200, response.status(), response.body());
        JsonObject body = ApiFixture.parse(response.body());
        assertEquals(List.of(), schema.violationsInContent("EntityListResponse", body));
        assertEquals("ip", JsonAt.text(body, "/items/0/kind"));
        String etag = response.headers().get(EntityTags.ETAG_HEADER);
        assertEquals(304, get(api, ENTITIES, Map.of(), Optional.of(etag)).status());
        JsonObject legacy = ApiFixture.parse(get(this.api, ENTITIES, Map.of(), Optional.empty()).body());
        assertEquals(List.of(), schema.violationsInContent("EntityListResponse", legacy));
        assertEquals(pack.packVersion(), JsonAt.text(legacy, "/pack_version"));
    }

    /** spec/content/examples를 묶음 모양으로(data-query ExampleContentPack과 같은 일 — 테스트 소스셋이 달라 둘이다). */
    private static ContentPack examplePack() {
        java.nio.file.Path root = java.nio.file.Path.of(System.getProperty("spec.dir")).resolve("content/examples");
        JsonObject constants = readJson(root.resolve("constants.json"));
        JsonObject pack = JsonObject.builder().put("schema_version", 1).put("pack_version", "sha256:examples")
                .put("constants", constants.find("constants").orElseThrow())
                .put("entities", constants.find("entities").orElseThrow())
                .put("widgets", byId(root.resolve("widgets"))).put("boards", byId(root.resolve("boards"))).build();
        StringBuilder out = new StringBuilder();
        pack.writeTo(new JsonWriter(out));
        return ContentPack.of(out.toString());
    }

    private static JsonObject byId(java.nio.file.Path dir) {
        JsonObject.Builder out = JsonObject.builder();
        try (java.util.stream.Stream<java.nio.file.Path> files = java.nio.file.Files.list(dir)) {
            for (java.nio.file.Path file : files.sorted().toList()) {
                JsonObject item = readJson(file);
                out.put(JsonAt.text(item, "/id"), item);
            }
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        return out.build();
    }

    private static JsonObject readJson(java.nio.file.Path file) {
        try {
            return ApiFixture.parse(java.nio.file.Files.readString(file, java.nio.charset.StandardCharsets.UTF_8));
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static String write(Json json) {
        StringBuilder out = new StringBuilder();
        json.writeTo(new JsonWriter(out));
        return out.toString();
    }

    private static QueryApi apiWith(RegisteredDeviceTypes registered) {
        return apiWith(ContentPack.load(), registered);
    }

    private static QueryApi apiWith(ContentPack contentPack, RegisteredDeviceTypes registered) {
        InMemoryQueryEngine engine = new InMemoryQueryEngine(ApiFixture.PRIMARY_ENGINE, ApiFixture.records());
        FieldRegistry fields = SchemaFieldRegistry.load();
        DisplayDictionaries dictionaries = DisplayDictionaries.load();
        QueryExecutor executor = new QueryExecutor(new QueryEngineRegistry(List.of(engine)), fields,
                QueryLimits.defaults());
        return new QueryApi(executor, fields, RequestIdentity.development(), dictionaries,
                SearchPresets.load(dictionaries, fields), new ContentBoards(contentPack, dictionaries, fields,
                        engine.capabilities(), Optional.empty(), registered));
    }
}
