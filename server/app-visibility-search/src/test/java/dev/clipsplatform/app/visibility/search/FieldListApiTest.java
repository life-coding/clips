package dev.clipsplatform.app.visibility.search;

// GET /api/v1/logs/fields가 spec/openapi/data-query.yaml대로 동작하는지 본다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class FieldListApiTest {

    private static final String PATH = "/api/v1/logs/fields";

    private final QueryApi api = ApiFixture.api();

    @Test
    @DisplayName("필드 목록을 이름 오름차순으로 돌려준다")
    void listsFields() {
        JsonObject response = get(Map.of());
        assertTrue(JsonAt.size(response, "/fields") > 0);
        List<String> names = names(response);
        List<String> sorted = new ArrayList<>(names);
        sorted.sort(null);
        assertEquals(sorted, names, "이름 순이 아니다");
        assertFalse(JsonAt.bool(response, "/page/has_more"), "표본 필드는 한 페이지에 들어간다");
    }

    @Test
    @DisplayName("필드마다 이름·타입·계층이 있다")
    void fieldDescriptorShape() {
        JsonObject response = get(Map.of("q", List.of("src_ip")));
        assertEquals(1, JsonAt.size(response, "/fields"));
        assertEquals("src_ip", JsonAt.text(response, "/fields/0/name"));
        assertEquals("ip", JsonAt.text(response, "/fields/0/type"));
        assertEquals("common", JsonAt.text(response, "/fields/0/tier"));
        assertTrue(JsonAt.bool(response, "/fields/0/searchable"));
    }

    @Test
    @DisplayName("tier로 좁힌다")
    void filterByTier() {
        JsonObject response = get(Map.of("tier", List.of("category")));
        assertTrue(JsonAt.size(response, "/fields") > 0);
        for (Json field : JsonAt.array(response, "/fields").items()) {
            assertEquals("category", JsonAt.text(field, "/tier"));
        }
    }

    @Test
    @DisplayName("category로 좁힌다")
    void filterByCategory() {
        JsonObject response = get(Map.of("category", List.of("threat")));
        assertEquals(List.of("signature"), names(response));
    }

    @Test
    @DisplayName("q는 접두어이고 대소문자를 가리지 않는다")
    void filterByPrefix() {
        assertEquals(names(get(Map.of("q", List.of("dst_")))), names(get(Map.of("q", List.of("DST_")))));
        for (String name : names(get(Map.of("q", List.of("dst_"))))) {
            assertTrue(name.startsWith("dst_"), name);
        }
    }

    @Test
    @DisplayName("모르는 tier는 400이다")
    void unknownTierRejected() {
        ApiResponse response = api.handle(ApiRequest.get(PATH, Map.of("tier", List.of("nope"))));
        assertEquals(400, response.status());
    }

    @Test
    @DisplayName("커서로 이어 읽고, 두 페이지가 겹치지 않는다")
    void cursorPaging() {
        JsonObject first = get(Map.of("limit", List.of("3")));
        assertEquals(3, JsonAt.size(first, "/fields"));
        assertTrue(JsonAt.bool(first, "/page/has_more"));
        String cursor = JsonAt.text(first, "/page/next_cursor");

        JsonObject second = get(Map.of("limit", List.of("3"), "cursor", List.of(cursor)));
        List<String> firstNames = names(first);
        for (String name : names(second)) {
            assertFalse(firstNames.contains(name), "두 페이지가 겹친다: " + name);
        }
    }

    @Test
    @DisplayName("손상된 커서는 invalid-cursor로 거절한다")
    void brokenCursorRejected() {
        ApiResponse response = api.handle(ApiRequest.get(PATH, Map.of("cursor", List.of("!!!not-base64"))));
        assertEquals(400, response.status());
        assertEquals("urn:problem:data.query.invalid-cursor",
                JsonAt.text(ApiFixture.parse(response.body()), "/type"));
    }

    @Test
    @DisplayName("limit은 정수여야 하고 범위를 넘으면 거절한다")
    void limitValidated() {
        assertEquals(400, api.handle(ApiRequest.get(PATH, Map.of("limit", List.of("abc")))).status());
        assertEquals(400, api.handle(ApiRequest.get(PATH, Map.of("limit", List.of("0")))).status());
        assertEquals(400, api.handle(ApiRequest.get(PATH, Map.of("limit", List.of("1001")))).status());
    }

    @Test
    @DisplayName("스키마 레지스트리에 붙지 않았으면 schema_version은 null이다 (0이 아니다)")
    void schemaVersionUnknown() {
        assertTrue(JsonAt.isNull(get(Map.of()), "/schema_version"));
    }

    @Test
    @DisplayName("device_type·module_id 필터는 조용히 무시하지 않고 거절한다")
    void unsupportedFiltersRejected() {
        for (String name : List.of("device_type", "module_id")) {
            ApiResponse response = api.handle(ApiRequest.get(PATH, Map.of(name, List.of("1"))));
            assertEquals(422, response.status(), name);
            assertEquals("urn:problem:data.query.unsupported-capability",
                    JsonAt.text(ApiFixture.parse(response.body()), "/type"));
        }
    }

    private JsonObject get(Map<String, List<String>> parameters) {
        ApiResponse response = api.handle(ApiRequest.get(PATH, parameters));
        assertEquals(200, response.status(), response.body());
        return ApiFixture.parse(response.body());
    }

    private static List<String> names(Json response) {
        List<String> names = new ArrayList<>();
        for (Json field : JsonAt.array(response, "/fields").items()) {
            names.add(JsonAt.text(field, "/name"));
        }
        return names;
    }
}
