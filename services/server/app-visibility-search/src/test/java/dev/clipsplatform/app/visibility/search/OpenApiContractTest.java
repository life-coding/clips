package dev.clipsplatform.app.visibility.search;

// 실제 응답을 spec/openapi/의 원본 스키마와 대조한다 (H1 완료 기준).
//
// 이 테스트가 막는 것: 응답에 명세에 없는 멤버를 넣거나, 필수 멤버를 빠뜨리거나, 타입을 바꾸는 것.
// spec/을 고치지 않고 구현만 바꾸면 여기서 걸린다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.catalog.DisplayDictionaries;
import dev.clipsplatform.data.query.catalog.DisplayDictionary;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import dev.clipsplatform.data.schema.Modules;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class OpenApiContractTest {

    private final OpenApiSchema spec = new OpenApiSchema();
    private final QueryApi api = ApiFixture.api();

    @Test
    @DisplayName("검색 응답이 SearchResponse와 맞는다")
    void searchResponse() {
        JsonObject response = ApiFixture.post(api, "/api/v1/logs/search",
                "{\"dsl\":\"action = deny\",\"time_range\":" + ApiFixture.dayRange() + "}");
        assertConforms("SearchResponse", response);
    }

    @Test
    @DisplayName("투영과 정렬을 준 검색 응답도 맞는다")
    void searchResponseWithProjection() {
        JsonObject response = ApiFixture.post(api, "/api/v1/logs/search",
                "{\"dsl\":\"\",\"time_range\":" + ApiFixture.dayRange()
                        + ",\"sort\":[{\"field\":\"event_time\",\"order\":\"asc\"}]"
                        + ",\"fields\":[\"action\",\"src_ip\"],\"limit\":2}");
        assertConforms("SearchResponse", response);
    }

    @Test
    @DisplayName("통계 응답이 집계 종류마다 StatsResponse와 맞는다")
    void statsResponses() {
        List<String> aggregations = List.of(
                "{\"kind\":\"count\"}",
                "{\"kind\":\"distinct_count\",\"field\":\"src_ip\"}",
                "{\"kind\":\"top_n\",\"field\":\"action\",\"limit\":5}",
                "{\"kind\":\"time_series\",\"interval\":\"1h\",\"metrics\":[{\"op\":\"count\"}]}",
                "{\"kind\":\"group_by\",\"fields\":[\"action\",\"proto\"],"
                        + "\"metrics\":[{\"op\":\"sum\",\"field\":\"bytes\"}],\"limit\":10}");
        for (String aggregation : aggregations) {
            JsonObject response = ApiFixture.post(api, "/api/v1/stats/query",
                    "{\"time_range\":" + ApiFixture.dayRange() + ",\"aggregation\":" + aggregation + "}");
            assertConforms("StatsResponse", response);
        }
    }

    @Test
    @DisplayName("원천 entities 응답의 meta.covered(날 단위로 넓혀 읽은 구간)가 StatsResponse·SearchResponse와 맞는다")
    void coveredMeta() {
        String range = "{\"from\":\"2026-11-30T10:00:00Z\",\"to\":\"2026-11-30T11:00:00Z\"}";
        JsonObject stats = ApiFixture.post(api, "/api/v1/stats/query", "{\"ir\":{\"version\":\"v0\",\"source\":"
                + "\"entities\",\"time_range\":" + range + ",\"aggregation\":{\"kind\":\"count\"}}}");
        assertConforms("StatsResponse", stats);
        JsonObject covered = (JsonObject) ((JsonObject) stats.find("meta").orElseThrow()).find("covered").orElseThrow();
        assertEquals("2026-11-30T00:00:00Z", ((JsonString) covered.find("from").orElseThrow()).value());
        assertEquals("2026-12-01T00:00:00Z", ((JsonString) covered.find("to").orElseThrow()).value());
        JsonObject search = ApiFixture.post(api, "/api/v1/logs/search", "{\"ir\":{\"version\":\"v0\",\"source\":"
                + "\"entities\",\"time_range\":" + range + "}}");
        assertConforms("SearchResponse", search);
        // 레코드 질의는 요청 범위 그대로 읽어 covered가 없다.
        JsonObject records = ApiFixture.post(api, "/api/v1/stats/query", "{\"time_range\":" + range
                + ",\"aggregation\":{\"kind\":\"count\"}}");
        assertEquals(false, ((JsonObject) records.find("meta").orElseThrow()).find("covered").isPresent());
    }

    @Test
    @DisplayName("비교 응답이 CompareResponse와 맞는다 (성공·미등록 둘 다)")
    void compareResponses() {
        String body = "{\"kind\":\"search\",\"engines\":[\"" + ApiFixture.PRIMARY_ENGINE + "\",\""
                + ApiFixture.SECONDARY_ENGINE + "\"],\"request\":{\"dsl\":\"\",\"time_range\":"
                + ApiFixture.dayRange() + "}}";
        assertConforms("CompareResponse", ApiFixture.post(api, "/api/v1/query/compare", body));
        // 한쪽 엔진이 없을 때의 응답도 같은 스키마를 지켜야 한다.
        assertConforms("CompareResponse",
                ApiFixture.post(ApiFixture.apiWithOneEngine(), "/api/v1/query/compare", body));
    }

    @Test
    @DisplayName("필드 목록 응답이 FieldListResponse와 맞는다")
    void fieldListResponse() {
        ApiResponse response = api.handle(ApiRequest.get("/api/v1/logs/fields",
                Map.of("limit", List.of("3"))));
        assertConforms("FieldListResponse", ApiFixture.parse(response.body()));
        // 스키마 레지스트리 전체(별칭·다중 타입·장비 고유 필드 포함)도 같은 모양이어야 한다.
        ApiResponse all = api.handle(ApiRequest.get("/api/v1/logs/fields", Map.of("limit", List.of("1000"))));
        assertConforms("FieldListResponse", ApiFixture.parse(all.body()));
        // 범위 필터를 건 응답과 그 거절(400·422)도 명세를 지킨다.
        long moduleId = Modules.MODULES.get(0).id();
        ApiResponse scoped = api.handle(ApiRequest.get("/api/v1/logs/fields",
                Map.of("module_id", List.of(Long.toString(moduleId)), "limit", List.of("1000"))));
        assertConforms("FieldListResponse", ApiFixture.parse(scoped.body()));
        for (Map<String, List<String>> bad : List.of(
                Map.of("module_id", List.of("0")),
                Map.of("device_type", List.of(Long.toString(FieldScopes.unmappedDeviceType()))))) {
            ApiResponse rejected = api.handle(ApiRequest.get("/api/v1/logs/fields", bad));
            assertTrue(rejected.status() >= 400, "오류가 아니다: " + bad);
            assertProblemConforms(ApiFixture.parse(rejected.body()));
        }
    }

    @Test
    @DisplayName("사전 목록·사전 하나의 200·304·400·404가 명세와 맞는다 (H3)")
    void dictionaryResponses() {
        DisplayDictionaries content = DisplayDictionaries.load();
        ApiResponse list = CatalogApiTest.get(api, CatalogApiTest.DICTIONARIES, Map.of(), Optional.empty());
        assertEquals(200, list.status());
        assertConforms("DictionaryListResponse", ApiFixture.parse(list.body()));
        assertNotModifiedConforms(CatalogApiTest.get(api, CatalogApiTest.DICTIONARIES, Map.of(),
                Optional.of(list.headers().get("ETag"))));
        // 모든 사전(정수 키, module_id의 선택 필드 포함)이 Dictionary 모양이어야 한다.
        for (DisplayDictionary dictionary : content.all()) {
            String path = CatalogApiTest.DICTIONARIES + "/" + dictionary.name();
            ApiResponse one = CatalogApiTest.get(api, path, Map.of(), Optional.empty());
            assertEquals(200, one.status());
            assertConforms("Dictionary", ApiFixture.parse(one.body()));
            assertNotModifiedConforms(CatalogApiTest.get(api, path, Map.of(), Optional.of(one.headers().get("ETag"))));
        }
        for (String path : List.of("/no_such_dictionary", "/Bad-Name")) {
            ApiResponse rejected = CatalogApiTest.get(api, CatalogApiTest.DICTIONARIES + path, Map.of(), Optional.empty());
            assertTrue(rejected.status() == 400 || rejected.status() == 404, path);
            assertProblemConforms(ApiFixture.parse(rejected.body()));
        }
    }

    @Test
    @DisplayName("검색 프리셋의 200·304·400이 SearchPreset·Problem과 맞는다 (H3)")
    void presetResponses() {
        DisplayDictionaries content = DisplayDictionaries.load();
        JsonObject module = CatalogApiTest.categorizedModule(content);
        String moduleId = module.find("code").orElseThrow().toJson();
        String category = ((JsonString) module.find("category").orElseThrow()).value();
        String deviceType = Long.toString(CatalogApiTest.codes(content.find("device_type").orElseThrow()).get(0));
        List<Map<String, List<String>>> scopes = List.of(
                Map.of(),
                Map.of("module_id", List.of(moduleId)),
                Map.of("category", List.of(category)),
                Map.of("device_type", List.of(deviceType)),
                Map.of("category", List.of(category), "device_type", List.of(deviceType),
                        "module_id", List.of(moduleId)));
        for (Map<String, List<String>> scope : scopes) {
            ApiResponse response = CatalogApiTest.get(api, CatalogApiTest.PRESETS, scope, Optional.empty());
            assertEquals(200, response.status(), scope.toString());
            assertConforms("SearchPreset", ApiFixture.parse(response.body()));
            assertNotModifiedConforms(CatalogApiTest.get(api, CatalogApiTest.PRESETS, scope,
                    Optional.of(response.headers().get("ETag"))));
        }
        ApiResponse rejected = CatalogApiTest.get(api, CatalogApiTest.PRESETS,
                Map.of("category", List.of("no_such_category")), Optional.empty());
        assertEquals(400, rejected.status());
        assertProblemConforms(ApiFixture.parse(rejected.body()));
    }

    /** 명세 {@code NotModified}: 본문 없음, {@code ETag}·{@code X-Request-Id} 헤더. */
    private static void assertNotModifiedConforms(ApiResponse response) {
        assertEquals(304, response.status());
        assertEquals("", response.body());
        assertTrue(response.headers().containsKey("ETag"));
        assertTrue(response.headers().containsKey("X-Request-Id"));
    }

    @Test
    @DisplayName("오류 응답이 common.yaml의 Problem과 맞는다")
    void problemResponses() {
        // 유형별로 모양이 달라지지 않는지 본다. errors[]가 있는 것과 없는 것을 함께 본다.
        List<String> badBodies = List.of(
                "{}",
                "{\"dsl\":\"action = deny\"}",
                "{\"dsl\":\"action = deny AND\",\"time_range\":" + ApiFixture.dayRange() + "}",
                "{\"dsl\":\"no_such_field = 1\",\"time_range\":" + ApiFixture.dayRange() + "}",
                "{\"ir\":{},\"dsl\":\"\",\"time_range\":" + ApiFixture.dayRange() + "}");
        for (String body : badBodies) {
            ApiResponse response = api.handle(ApiRequest.post("/api/v1/logs/search", body));
            assertTrue(response.status() >= 400, "오류가 아니다: " + body);
            assertEquals(ApiResponse.PROBLEM_JSON, response.contentType());
            assertProblemConforms(ApiFixture.parse(response.body()));
        }
    }

    @Test
    @DisplayName("본문 상한 초과(413)가 Problem과 맞고, 명세의 PayloadTooLarge 예와 같은 type·status다 (S4)")
    void payloadTooLarge() {
        // 바인딩을 거치지 않는 호출자에게도 같은 413이다(JsonRequests의 두 번째 선).
        ApiResponse response = api.handle(ApiRequest.post("/api/v1/logs/search",
                "{\"dsl\":\"" + "a".repeat(JsonRequests.MAX_BODY_LENGTH) + "\"}"));
        assertEquals(413, response.status());
        JsonObject body = ApiFixture.parse(response.body());
        assertProblemConforms(body);
        assertEquals("urn:problem:common.payload-too-large", JsonAt.text(body, "/type"));
        assertEquals(413, JsonAt.number(body, "/status"));
    }

    @Test
    @DisplayName("응답의 status와 Problem.status가 같다")
    void problemStatusMatchesResponse() {
        ApiResponse response = api.handle(ApiRequest.post("/api/v1/logs/search", "{}"));
        assertEquals(response.status(), JsonAt.number(ApiFixture.parse(response.body()), "/status"));
    }

    @Test
    @DisplayName("대조기 자체가 어긋남을 실제로 잡는다 (통과만 하는 테스트가 아니다)")
    void checkerDetectsViolations() {
        // 명세에 없는 멤버
        assertFalse(spec.violations("SearchResponse",
                ApiFixture.parse("{\"meta\":{},\"rows\":[],\"page\":{},\"extra\":1}")).isEmpty());
        // 필수 멤버 누락
        assertFalse(spec.violations("SearchResponse", ApiFixture.parse("{\"rows\":[]}")).isEmpty());
        // 타입 불일치
        assertFalse(spec.violations("SearchResponse",
                ApiFixture.parse("{\"meta\":{},\"rows\":{},\"page\":{}}")).isEmpty());
        // 열거에 없는 값
        assertFalse(spec.violationsInCommon("TimeRange",
                ApiFixture.parse("{\"field\":\"made_up\",\"from\":\"x\",\"to\":\"y\"}")).isEmpty());
        // null은 허용되지 않는 자리에 null
        assertFalse(spec.violations("StatsColumn",
                ApiFixture.parse("{\"name\":null,\"role\":\"metric\"}")).isEmpty());
        // 맞는 것은 통과한다
        assertTrue(spec.violations("StatsColumn",
                ApiFixture.parse("{\"name\":\"count\",\"role\":\"metric\"}")).isEmpty());
    }

    private void assertConforms(String schemaName, Json value) {
        List<String> violations = spec.violations(schemaName, value);
        assertTrue(violations.isEmpty(),
                schemaName + "이(가) 명세와 다르다: " + violations + "\n응답: " + value.toJson());
    }

    /** {@code Problem}은 common.yaml에 있다. data-query.yaml의 이름 공간에는 없다. */
    private void assertProblemConforms(Json value) {
        List<String> violations = spec.violationsInCommon("Problem", value);
        assertTrue(violations.isEmpty(), "Problem이 명세와 다르다: " + violations + "\n응답: " + value.toJson());
    }
}
