package dev.clipsplatform.app.visibility.search;

// GET /api/v1/dictionaries{,/{name}}, GET /api/v1/logs/presets가 spec/openapi/data-query.yaml대로 동작하는지 본다 (H3).
// 내용은 스키마 생성물(A3)이다. 사전 이름·코드값을 테스트에 적지 않고 생성물에서 고른다.
// 고르는 규칙의 경우별 검증은 data-query의 SearchPresetsTest가 작은 콘텐츠로 한다. 여기서는 HTTP 모양을 본다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.catalog.DisplayDictionaries;
import dev.clipsplatform.data.query.catalog.DisplayDictionary;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class CatalogApiTest {

    static final String DICTIONARIES = "/api/v1/dictionaries";
    static final String PRESETS = "/api/v1/logs/presets";
    private static final String BAD_REQUEST = "urn:problem:common.bad-request";
    private static final String NOT_FOUND = "urn:problem:common.not-found";

    private final QueryApi api = ApiFixture.api();
    private final DisplayDictionaries content = DisplayDictionaries.load();

    static ApiResponse get(QueryApi api, String path, Map<String, List<String>> parameters, Optional<String> ifNoneMatch) {
        ApiRequest request = ApiRequest.get(path, parameters).withHeader("X-Request-Id", "req-catalog");
        if (ifNoneMatch.isPresent()) {
            request = request.withHeader("If-None-Match", ifNoneMatch.get());
        }
        return api.handle(request);
    }

    private ApiResponse get(String path, Map<String, List<String>> parameters) {
        return get(api, path, parameters, Optional.empty());
    }

    private ApiResponse getIfNoneMatch(String path, Map<String, List<String>> parameters, String etag) {
        return get(api, path, parameters, Optional.of(etag));
    }

    /** 정수 사전의 코드 전체. */
    static List<Long> codes(DisplayDictionary dictionary) {
        List<Long> codes = new ArrayList<>();
        for (Json item : dictionary.entries().items()) {
            codes.add(((JsonNumber) ((JsonObject) item).find("code").orElseThrow()).longValue());
        }
        return codes;
    }

    /** 카테고리가 있는 모듈 하나. */
    static JsonObject categorizedModule(DisplayDictionaries content) {
        for (Json item : content.find("module_id").orElseThrow().entries().items()) {
            if (((JsonObject) item).find("category").orElseThrow() instanceof JsonString) {
                return (JsonObject) item;
            }
        }
        throw new AssertionError("카테고리가 있는 모듈이 없다");
    }

    private static void assertProblem(ApiResponse response, int status, String type, String parameter) {
        assertEquals(status, response.status(), response.body());
        assertEquals(ApiResponse.PROBLEM_JSON, response.contentType());
        JsonObject problem = ApiFixture.parse(response.body());
        assertEquals(type, JsonAt.text(problem, "/type"));
        assertEquals("req-catalog", response.headers().get("X-Request-Id"));
        assertTrue(response.body().contains(parameter), "오류 위치에 " + parameter + "이(가) 없다: " + response.body());
    }

    private static String etag(ApiResponse response) {
        String etag = response.headers().get("ETag");
        assertTrue(etag != null && etag.startsWith("\"") && etag.endsWith("\"") && etag.length() <= 256,
                "ETag가 따옴표로 감싼 256자 이내 값이어야 한다: " + etag);
        return etag;
    }

    private static void assertNotModified(ApiResponse response, String etag) {
        assertEquals(304, response.status());
        assertEquals("", response.body());
        assertEquals(etag, response.headers().get("ETag"));
        assertEquals("req-catalog", response.headers().get("X-Request-Id"));
    }

    @Nested
    @DisplayName("사전 목록")
    class DictionaryList {

        @Test
        @DisplayName("생성물의 사전 전부를 요약해 돌려준다")
        void lists() {
            ApiResponse response = get(DICTIONARIES, Map.of());
            assertEquals(200, response.status());
            JsonObject body = ApiFixture.parse(response.body());
            assertEquals(content.all().size(), JsonAt.size(body, "/dictionaries"));
            for (int i = 0; i < content.all().size(); i++) {
                DisplayDictionary dictionary = content.all().get(i);
                assertEquals(dictionary.name(), JsonAt.text(body, "/dictionaries/" + i + "/name"));
                assertEquals(dictionary.version(), JsonAt.number(body, "/dictionaries/" + i + "/version"));
                assertEquals(dictionary.entryCount(), JsonAt.number(body, "/dictionaries/" + i + "/entry_count"));
            }
        }

        @Test
        @DisplayName("If-None-Match가 ETag와 같으면 304, 다르면 200")
        void conditional() {
            String etag = etag(get(DICTIONARIES, Map.of()));
            assertNotModified(getIfNoneMatch(DICTIONARIES, Map.of(), etag), etag);
            // 약한 비교, 목록, *도 RFC 9110대로 맞는다.
            assertNotModified(getIfNoneMatch(DICTIONARIES, Map.of(), "W/" + etag), etag);
            assertNotModified(getIfNoneMatch(DICTIONARIES, Map.of(), "\"old\", " + etag), etag);
            assertNotModified(getIfNoneMatch(DICTIONARIES, Map.of(), "*"), etag);
            assertEquals(200, getIfNoneMatch(DICTIONARIES, Map.of(), "\"old\"").status());
            // 상한을 넘는 헤더는 무시한다(거절하지 않는다).
            assertEquals(200, getIfNoneMatch(DICTIONARIES, Map.of(), etag + ",".repeat(300)).status());
        }
    }

    @Nested
    @DisplayName("사전 하나")
    class SingleDictionary {

        @Test
        @DisplayName("항목 전체를 생성물 그대로 돌려준다")
        void returnsEntriesAsIs() {
            for (DisplayDictionary dictionary : content.all()) {
                ApiResponse response = get(DICTIONARIES + "/" + dictionary.name(), Map.of());
                assertEquals(200, response.status(), dictionary.name());
                JsonObject body = ApiFixture.parse(response.body());
                assertEquals(dictionary.name(), JsonAt.text(body, "/name"));
                assertEquals(dictionary.keyType(), JsonAt.text(body, "/key_type"));
                assertEquals(dictionary.entries().toJson(), JsonAt.at(body, "/entries").toJson());
            }
        }

        @Test
        @DisplayName("사전마다 ETag가 다르고, 같으면 304")
        void conditional() {
            Map<String, String> etags = new HashMap<>();
            for (DisplayDictionary dictionary : content.all()) {
                String path = DICTIONARIES + "/" + dictionary.name();
                String etag = etag(get(path, Map.of()));
                assertNotModified(getIfNoneMatch(path, Map.of(), etag), etag);
                String previous = etags.put(etag, dictionary.name());
                assertTrue(previous == null, previous + "와 " + dictionary.name() + "의 ETag가 같다");
            }
            assertNotEquals(etag(get(DICTIONARIES, Map.of())), etags.keySet().iterator().next(),
                    "목록과 사전 하나의 ETag는 달라야 한다");
        }

        @Test
        @DisplayName("모르는 사전 이름은 404")
        void unknownName() {
            assertProblem(get(DICTIONARIES + "/no_such_dictionary", Map.of()), 404, NOT_FOUND, "name");
        }

        @Test
        @DisplayName("DictionaryName 규칙과 다른 이름은 400")
        void invalidName() {
            for (String name : List.of("Device_Type", "1abc", "a/b", "a-b", "", "x".repeat(65))) {
                assertProblem(get(DICTIONARIES + "/" + name, Map.of()), 400, BAD_REQUEST, "name");
            }
        }
    }

    @Nested
    @DisplayName("검색 프리셋")
    class Presets {

        @Test
        @DisplayName("범위가 없으면 공통 프리셋이고 출처가 모두 common이다")
        void common() {
            JsonObject body = ApiFixture.parse(get(PRESETS, Map.of()).body());
            assertTrue(JsonAt.isNull(body, "/scope/category"));
            assertTrue(JsonAt.isNull(body, "/scope/device_type"));
            assertTrue(JsonAt.isNull(body, "/scope/module_id"));
            assertEquals("common", JsonAt.text(body, "/sources/default_columns"));
            assertEquals("common", JsonAt.text(body, "/sources/popular_fields"));
            assertEquals("common", JsonAt.text(body, "/sources/histogram_split"));
            assertTrue(JsonAt.size(body, "/default_columns") > 0);
        }

        @Test
        @DisplayName("module_id만 주면 scope.category를 모듈의 카테고리로 채운다")
        void fillsCategoryFromModule() {
            JsonObject module = categorizedModule(content);
            String code = Long.toString(((JsonNumber) module.find("code").orElseThrow()).longValue());
            JsonObject body = ApiFixture.parse(get(PRESETS, Map.of("module_id", List.of(code))).body());
            assertEquals(((JsonString) module.find("category").orElseThrow()).value(),
                    JsonAt.text(body, "/scope/category"));
            assertEquals(Long.parseLong(code), JsonAt.number(body, "/scope/module_id"));
            assertNotEquals("common", JsonAt.text(body, "/sources/default_columns"),
                    "카테고리 프리셋이 있으면 공통보다 앞선다");
        }

        @Test
        @DisplayName("범위마다 ETag가 다르고, 같으면 304")
        void conditional() {
            JsonObject module = categorizedModule(content);
            String code = Long.toString(((JsonNumber) module.find("code").orElseThrow()).longValue());
            Map<String, List<String>> scoped = Map.of("module_id", List.of(code));
            String etag = etag(get(PRESETS, scoped));
            assertNotModified(getIfNoneMatch(PRESETS, scoped, etag), etag);
            assertNotEquals(etag, etag(get(PRESETS, Map.of())));
            assertEquals(200, getIfNoneMatch(PRESETS, Map.of(), etag).status());
        }

        @Test
        @DisplayName("형식이 틀리거나 사전에 없는 범위 값은 400")
        void rejectsBadValues() {
            long unknownDevice = codes(content.find("device_type").orElseThrow()).stream()
                    .mapToLong(Long::longValue).max().orElseThrow() + 1;
            long unknownModule = codes(content.find("module_id").orElseThrow()).stream()
                    .mapToLong(Long::longValue).max().orElseThrow() + 1;
            for (String category : List.of("Traffic", "no_such_category", "x".repeat(65))) {
                assertProblem(get(PRESETS, Map.of("category", List.of(category))), 400, BAD_REQUEST, "category");
            }
            for (String value : List.of("0", "-1", "abc", Long.toString(unknownDevice))) {
                assertProblem(get(PRESETS, Map.of("device_type", List.of(value))), 400, BAD_REQUEST, "device_type");
            }
            for (String value : List.of("0", "1.5", Long.toString(unknownModule))) {
                assertProblem(get(PRESETS, Map.of("module_id", List.of(value))), 400, BAD_REQUEST, "module_id");
            }
        }

        @Test
        @DisplayName("사전에 있지만 프리셋이 없는 장비 유형은 오류가 아니다")
        void knownWithoutPreset() {
            for (long code : codes(content.find("device_type").orElseThrow())) {
                ApiResponse response = get(PRESETS, Map.of("device_type", List.of(Long.toString(code))));
                assertEquals(200, response.status(), response.body());
                assertEquals(code, JsonAt.number(ApiFixture.parse(response.body()), "/scope/device_type"));
            }
        }
    }
}
