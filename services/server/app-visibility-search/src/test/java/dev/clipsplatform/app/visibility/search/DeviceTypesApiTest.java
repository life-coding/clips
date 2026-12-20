package dev.clipsplatform.app.visibility.search;

// GET /api/v1/logs/device-types가 spec/openapi/data-query.yaml대로 동작하는지 본다 (H8).
// 세는 규칙의 경우별 검증은 data-query의 DeviceTypePresenceTest가 작은 사전으로 한다. 여기서는 HTTP 모양
// (파라미터 검증, 오류 유형, 응답 스키마)과 실제 사전 생성물로 라벨이 붙는지를 본다.
// 사전 코드값은 테스트에 적지 않고 생성물에서 고른다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.QueryEngineRegistry;
import dev.clipsplatform.data.query.QueryExecutor;
import dev.clipsplatform.data.query.QueryLimits;
import dev.clipsplatform.data.query.catalog.DisplayDictionaries;
import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import dev.clipsplatform.data.query.memory.MemoryRecord;
import dev.clipsplatform.data.schema.Modules;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class DeviceTypesApiTest {

    private static final String PATH = "/api/v1/logs/device-types";
    private static final String BAD_REQUEST = "urn:problem:common.bad-request";

    private final OpenApiSchema spec = new OpenApiSchema();

    /** 사전의 첫 항목(내장 유형). */
    private final JsonObject builtin = (JsonObject) DisplayDictionaries.load().find("device_type").orElseThrow()
            .entries().get(0);
    private final long builtinCode = ((JsonNumber) builtin.find("code").orElseThrow()).longValue();

    /** 폐기 코드 하나. 사전에 없으니 라벨 없이 나와야 한다. */
    private final long retiredCode = Modules.RETIRED_DEVICE_TYPE_CODES.get(0);

    private final QueryApi api = api();

    private QueryApi api() {
        List<MemoryRecord> records = List.of(
                rec(ApiFixture.TENANT, "2026-12-05T01:00:00Z", builtinCode, 1),
                rec(ApiFixture.TENANT, "2026-12-05T02:00:00Z", builtinCode, 2),
                rec(ApiFixture.TENANT, "2026-12-05T03:00:00Z", retiredCode, 3),
                rec(ApiFixture.TENANT, "2026-12-05T04:00:00Z", 0, 0),
                rec(ApiFixture.OTHER_TENANT, "2026-12-05T05:00:00Z", builtinCode, 99));
        QueryEngineRegistry registry = new QueryEngineRegistry(List.of(new InMemoryQueryEngine("memory", records)));
        FieldRegistry fields = SchemaFieldRegistry.load();
        return new QueryApi(new QueryExecutor(registry, fields, QueryLimits.defaults()), fields,
                RequestIdentity.development());
    }

    private static MemoryRecord rec(int tenant, String time, long deviceType, long deviceId) {
        return MemoryRecord.builder(tenant, 1, Instant.parse(time)).int64("device_type", deviceType)
                .int64("device_id", deviceId).string("category", "traffic").build();
    }

    private ApiResponse get(Map<String, String> parameters) {
        Map<String, List<String>> query = new LinkedHashMap<>();
        parameters.forEach((name, value) -> query.put(name, List.of(value)));
        return api.handle(ApiRequest.get(PATH, query).withHeader("X-Request-Id", "req-device-types"));
    }

    private void assertConforms(String schema, JsonObject value) {
        List<String> violations = spec.violations(schema, value);
        assertTrue(violations.isEmpty(), schema + "이(가) 명세와 다르다: " + violations + "\n응답: " + value.toJson());
    }

    private void assertProblem(ApiResponse response, String type, String parameter) {
        assertEquals(400, response.status(), response.body());
        assertEquals(ApiResponse.PROBLEM_JSON, response.contentType());
        JsonObject problem = ApiFixture.parse(response.body());
        assertEquals(type, JsonAt.text(problem, "/type"));
        assertTrue(spec.violationsInCommon("Problem", problem).isEmpty(), response.body());
        assertTrue(response.body().contains(parameter), "오류 위치에 " + parameter + "이(가) 없다: " + response.body());
    }

    @Test
    @DisplayName("로그가 있는 유형을 사전 라벨·건수·장비 수와 함께, 명세 모양으로 돌려준다")
    void listsTypesWithLogs() {
        ApiResponse response = get(Map.of("from", "2026-12-05T10:00:00Z", "to", "2026-12-06T00:00:00Z",
                "registered_only", "true"));
        assertEquals(200, response.status(), response.body());
        assertEquals("req-device-types", response.headers().get("X-Request-Id"));
        assertFalse(response.headers().containsKey("ETag"), "요약은 계속 바뀌므로 ETag를 주지 않는다");
        JsonObject body = ApiFixture.parse(response.body());
        assertConforms("DeviceTypePresenceResponse", body);
        assertEquals("2026-12-05T00:00:00Z", JsonAt.text(body, "/covered/from"));
        assertEquals("2026-12-06T00:00:00Z", JsonAt.text(body, "/covered/to"));
        // 장비 관리가 없으니 registered_only는 무시하고 none(spec O10).
        assertEquals("none", JsonAt.text(body, "/registry"));
        assertEquals(3, JsonAt.size(body, "/items"));

        assertEquals(builtinCode, JsonAt.number(body, "/items/0/device_type"));
        assertEquals(((JsonString) builtin.find("label").orElseThrow()).value(), JsonAt.text(body, "/items/0/name"));
        assertEquals(((JsonString) builtin.find("display_name").orElseThrow()).value(),
                JsonAt.text(body, "/items/0/display_name"));
        assertEquals("builtin", JsonAt.text(body, "/items/0/origin"));
        assertEquals(2, JsonAt.number(body, "/items/0/event_count"), "다른 테넌트의 건은 세지 않는다");
        assertEquals(2, JsonAt.number(body, "/items/0/device_count"));
        assertTrue(JsonAt.isNull(body, "/items/0/registered"));

        // 사전에 없는 코드는 그 뒤 코드 오름차순: 0(OTHER), 폐기 코드.
        assertEquals(0, JsonAt.number(body, "/items/1/device_type"));
        assertEquals("OTHER", JsonAt.text(body, "/items/1/name"));
        assertTrue(JsonAt.isNull(body, "/items/1/origin"));
        assertEquals(retiredCode, JsonAt.number(body, "/items/2/device_type"));
        assertTrue(JsonAt.isNull(body, "/items/2/name"), "폐기 코드에 라벨을 지어내지 않는다");
        assertTrue(JsonAt.isNull(body, "/items/2/display_name"));
    }

    @Test
    @DisplayName("범위 안에 로그가 없으면 빈 목록")
    void emptyRange() {
        ApiResponse response = get(Map.of("from", "2026-11-01T00:00:00Z", "to", "2026-11-02T00:00:00Z"));
        assertEquals(200, response.status());
        JsonObject body = ApiFixture.parse(response.body());
        assertConforms("DeviceTypePresenceResponse", body);
        assertEquals(0, JsonAt.size(body, "/items"));
    }

    @Test
    @DisplayName("from·to가 없으면 time-range-required")
    void missingRange() {
        assertProblem(get(Map.of("to", "2026-12-06T00:00:00Z")), "urn:problem:data.query.time-range-required", "from");
        assertProblem(get(Map.of("from", "2026-12-06T00:00:00Z")), "urn:problem:data.query.time-range-required", "to");
    }

    @Test
    @DisplayName("형식이 틀린 파라미터·뒤집힌 범위·366일 초과는 400")
    void invalidParameters() {
        assertProblem(get(Map.of("from", "2026-12-05", "to", "2026-12-06T00:00:00Z")), BAD_REQUEST, "from");
        assertProblem(get(Map.of("from", "2026-12-05T00:00:00", "to", "2026-12-06T00:00:00Z")), BAD_REQUEST, "from");
        assertProblem(get(Map.of("from", "2026-12-05T00:00:00Z", "to", "x".repeat(100))), BAD_REQUEST, "to");
        assertProblem(get(Map.of("from", "2026-12-05T00:00:00Z", "to", "2026-12-06T00:00:00Z",
                "registered_only", "yes")), BAD_REQUEST, "registered_only");
        assertProblem(get(Map.of("from", "2026-12-06T00:00:00Z", "to", "2026-12-05T00:00:00Z")),
                "urn:problem:data.query.invalid-time-range", "to");
        assertProblem(get(Map.of("from", "2025-01-01T00:00:00Z", "to", "2026-01-03T00:00:00Z")), BAD_REQUEST, "to");
    }
}
