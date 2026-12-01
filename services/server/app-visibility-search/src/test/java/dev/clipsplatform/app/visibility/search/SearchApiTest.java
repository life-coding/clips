package dev.clipsplatform.app.visibility.search;

// POST /api/v1/logs/search가 spec/openapi/data-query.yaml대로 동작하는지 본다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.QueryLimits;
import dev.clipsplatform.data.query.json.JsonObject;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class SearchApiTest {

    private static final String PATH = "/api/v1/logs/search";

    private final QueryApi api = ApiFixture.api();

    @Test
    @DisplayName("DSL 형식 요청이 조건에 맞는 행만 돌려준다")
    void searchByDsl() {
        JsonObject response = ApiFixture.post(api, PATH,
                "{\"dsl\":\"action = deny\",\"time_range\":" + ApiFixture.dayRange() + "}");
        assertEquals(2, JsonAt.size(response, "/rows"));
        assertEquals(2, JsonAt.number(response, "/meta/returned_rows"));
        assertEquals(List.of("deny", "deny"), JsonAt.fieldValues(response, "action"));
    }

    @Test
    @DisplayName("IR 직접 전달도 같은 결과를 낸다")
    void searchByIr() {
        String ir = "{\"version\":\"v0\",\"time_range\":" + ApiFixture.dayRange()
                + ",\"filter\":{\"op\":\"eq\",\"field\":\"action\","
                + "\"value\":{\"type\":\"string\",\"value\":\"deny\"}}}";
        JsonObject response = ApiFixture.post(api, PATH, "{\"ir\":" + ir + "}");
        assertEquals(2, JsonAt.size(response, "/rows"));
    }

    @Test
    @DisplayName("ir과 dsl을 섞어 보내면 거절한다")
    void mixedFormsRejected() {
        ApiResponse response = api.handle(ApiRequest.post(PATH,
                "{\"ir\":{},\"dsl\":\"action = deny\",\"time_range\":" + ApiFixture.dayRange() + "}"));
        assertEquals(400, response.status());
        assertEquals("urn:problem:common.bad-request",
                JsonAt.text(ApiFixture.parse(response.body()), "/type"));
    }

    @Test
    @DisplayName("시간 범위가 없으면 time-range-required로 거절한다 (docs/architecture.md §5.2)")
    void timeRangeRequired() {
        ApiResponse dsl = api.handle(ApiRequest.post(PATH, "{\"dsl\":\"action = deny\"}"));
        assertEquals(400, dsl.status());
        assertEquals("urn:problem:data.query.time-range-required",
                JsonAt.text(ApiFixture.parse(dsl.body()), "/type"));

        // IR 형식에서도 같다. 스키마가 막고 엔진도 확인한다 (query-engine.md §3.3).
        ApiResponse ir = api.handle(ApiRequest.post(PATH, "{\"ir\":{\"version\":\"v0\"}}"));
        assertEquals(400, ir.status());
        assertEquals("urn:problem:data.query.time-range-required",
                JsonAt.text(ApiFixture.parse(ir.body()), "/type"));
    }

    @Test
    @DisplayName("DSL 파싱 오류는 열 번호를 담아 돌려준다")
    void dslParseErrorCarriesColumn() {
        ApiResponse response = api.handle(ApiRequest.post(PATH,
                "{\"dsl\":\"action = deny AND\",\"time_range\":" + ApiFixture.dayRange() + "}"));
        assertEquals(400, response.status());
        JsonObject problem = ApiFixture.parse(response.body());
        assertEquals("urn:problem:data.query.dsl-parse-error", JsonAt.text(problem, "/type"));
        assertTrue(JsonAt.number(problem, "/errors/0/column") > 0,
                "열 번호가 없다: " + response.body());
    }

    @Test
    @DisplayName("모르는 필드는 unknown-field로 거절한다")
    void unknownFieldRejected() {
        ApiResponse response = api.handle(ApiRequest.post(PATH,
                "{\"dsl\":\"no_such_field = x\",\"time_range\":" + ApiFixture.dayRange() + "}"));
        assertEquals(400, response.status());
        assertEquals("urn:problem:data.query.unknown-field",
                JsonAt.text(ApiFixture.parse(response.body()), "/type"));
    }

    @Test
    @DisplayName("다른 테넌트의 레코드는 어떤 질의에도 나오지 않는다 (ADR-0002)")
    void tenantIsolation() {
        // 조건 없는 질의. 모든 레코드를 보려고 해도 테넌트 0의 것만 나온다.
        JsonObject all = ApiFixture.post(api, PATH,
                "{\"dsl\":\"\",\"time_range\":" + ApiFixture.dayRange() + "}");
        assertEquals(3, JsonAt.size(all, "/rows"), "테넌트 0의 레코드는 3건이다");
        assertFalse(JsonAt.fieldValues(all, "user").contains(ApiFixture.INTRUDER),
                "다른 테넌트의 레코드가 섞였다: " + all.toJson());

        // 다른 테넌트의 레코드만 고르는 조건을 걸어도 빈 결과다.
        JsonObject targeted = ApiFixture.post(api, PATH,
                "{\"dsl\":\"user = " + ApiFixture.INTRUDER + "\",\"time_range\":"
                        + ApiFixture.dayRange() + "}");
        assertEquals(0, JsonAt.size(targeted, "/rows"));
    }

    @Test
    @DisplayName("요청에 tenant_id를 담을 길이 없다 (IR 루트가 막는다)")
    void tenantCannotBeRequested() {
        // IR 루트는 additionalProperties: false다. 테넌트를 넣으려는 시도는 모양 오류가 된다.
        ApiResponse inIr = api.handle(ApiRequest.post(PATH,
                "{\"ir\":{\"version\":\"v0\",\"tenant_id\":1,\"time_range\":"
                        + ApiFixture.dayRange() + "}}"));
        assertEquals(400, inIr.status());
        assertEquals("urn:problem:common.bad-request",
                JsonAt.text(ApiFixture.parse(inIr.body()), "/type"));

        // DSL 형식의 바깥 필드에도 자리가 없다.
        ApiResponse inBody = api.handle(ApiRequest.post(PATH,
                "{\"dsl\":\"\",\"tenant_id\":1,\"time_range\":" + ApiFixture.dayRange() + "}"));
        assertEquals(400, inBody.status());
    }

    @Test
    @DisplayName("요청의 engine으로 구현을 고르고, 없으면 기본 엔진을 쓴다")
    void engineSelection() {
        JsonObject explicit = ApiFixture.post(api, PATH,
                "{\"dsl\":\"\",\"time_range\":" + ApiFixture.dayRange() + ",\"engine\":\""
                        + ApiFixture.SECONDARY_ENGINE + "\"}");
        assertEquals(ApiFixture.SECONDARY_ENGINE, JsonAt.text(explicit, "/meta/engine"));
        assertFalse(JsonAt.bool(explicit, "/meta/engine_default_used"));

        JsonObject fallback = ApiFixture.post(api, PATH,
                "{\"dsl\":\"\",\"time_range\":" + ApiFixture.dayRange() + "}");
        assertEquals(ApiFixture.PRIMARY_ENGINE, JsonAt.text(fallback, "/meta/engine"));
        assertTrue(JsonAt.bool(fallback, "/meta/engine_default_used"));
    }

    @Test
    @DisplayName("등록되지 않은 엔진은 503 engine-unavailable이다")
    void unknownEngineRejected() {
        ApiResponse response = api.handle(ApiRequest.post(PATH,
                "{\"dsl\":\"\",\"time_range\":" + ApiFixture.dayRange() + ",\"engine\":\"clickhouse\"}"));
        assertEquals(503, response.status());
        assertEquals("urn:problem:data.query.engine-unavailable",
                JsonAt.text(ApiFixture.parse(response.body()), "/type"));
    }

    @Test
    @DisplayName("엔진 이름의 문자 규칙을 어기면 등록부를 보기 전에 거절한다")
    void malformedEngineNameRejected() {
        ApiResponse response = api.handle(ApiRequest.post(PATH,
                "{\"dsl\":\"\",\"time_range\":" + ApiFixture.dayRange() + ",\"engine\":\"DROP TABLE\"}"));
        assertEquals(400, response.status());
    }

    @Test
    @DisplayName("측정값을 응답에 담는다 (PoC가 저장소를 비교하는 근거)")
    void metaCarriesMeasurements() {
        JsonObject response = ApiFixture.post(api, PATH,
                "{\"dsl\":\"\",\"time_range\":" + ApiFixture.dayRange() + "}");
        assertTrue(JsonAt.number(response, "/meta/took_ms") >= 0);
        // 기준 구현은 스캔 행 수를 안다. 모르는 엔진은 null을 돌려준다 (0이 아니다).
        assertFalse(JsonAt.isNull(response, "/meta/scanned_rows"));
        assertEquals(3, JsonAt.number(response, "/meta/returned_rows"));
        assertFalse(JsonAt.bool(response, "/meta/truncated"));
        assertEquals(100, JsonAt.number(response, "/meta/limit_applied"), "limit 기본값은 100이다");
    }

    @Test
    @DisplayName("행 수 상한에 걸리면 잘라서 돌려주고 truncated로 알린다 (조용히 자르지 않는다)")
    void rowLimitTruncates() {
        QueryApi limited = ApiFixture.api(QueryLimits.defaults().withMaxRows(2));
        JsonObject response = ApiFixture.post(limited, PATH,
                "{\"dsl\":\"\",\"time_range\":" + ApiFixture.dayRange() + "}");
        assertEquals(2, JsonAt.size(response, "/rows"));
        assertTrue(JsonAt.bool(response, "/meta/truncated"));
        assertEquals(2, JsonAt.number(response, "/meta/limit_applied"));
    }

    @Test
    @DisplayName("질의의 limit은 설정 상한을 올리지 못한다")
    void queryLimitCannotRaiseCeiling() {
        QueryApi limited = ApiFixture.api(QueryLimits.defaults().withMaxRows(1));
        JsonObject response = ApiFixture.post(limited, PATH,
                "{\"dsl\":\"\",\"time_range\":" + ApiFixture.dayRange() + ",\"limit\":1000}");
        assertEquals(1, JsonAt.number(response, "/meta/limit_applied"));
        assertEquals(1, JsonAt.size(response, "/rows"));
    }

    @Test
    @DisplayName("스캔 상한을 넘으면 422 limit-exceeded로 거절한다 (부분 결과를 성공으로 주지 않는다)")
    void scanLimitRejects() {
        QueryApi limited = ApiFixture.api(QueryLimits.defaults().withMaxScannedRows(1));
        ApiResponse response = limited.handle(ApiRequest.post(PATH,
                "{\"dsl\":\"\",\"time_range\":" + ApiFixture.dayRange() + "}"));
        assertEquals(422, response.status());
        assertEquals("urn:problem:data.query.limit-exceeded",
                JsonAt.text(ApiFixture.parse(response.body()), "/type"));
    }

    @Test
    @DisplayName("괄호를 깊게 중첩한 DSL은 query-too-complex로 거절한다 (스택을 넘기지 않는다)")
    void deepNestingRejected() {
        // 길이 상한(8192)에 먼저 걸리지 않게 깊이만 넘긴다. 상한은 32다 (QueryLimits 미결정 I6).
        int depth = 200;
        String dsl = "(".repeat(depth) + "action = deny" + ")".repeat(depth);
        ApiResponse response = api.handle(ApiRequest.post(PATH,
                "{\"dsl\":\"" + dsl + "\",\"time_range\":" + ApiFixture.dayRange() + "}"));
        assertEquals(400, response.status());
        assertEquals("urn:problem:data.query.query-too-complex",
                JsonAt.text(ApiFixture.parse(response.body()), "/type"));
    }

    @Test
    @DisplayName("길이 상한을 넘는 DSL은 파싱을 시작하기 전에 거절한다")
    void overlongDslRejected() {
        int depth = 5_000;
        String dsl = "(".repeat(depth) + "action = deny" + ")".repeat(depth);
        ApiResponse response = api.handle(ApiRequest.post(PATH,
                "{\"dsl\":\"" + dsl + "\",\"time_range\":" + ApiFixture.dayRange() + "}"));
        assertEquals(400, response.status());
        assertEquals("urn:problem:data.query.dsl-parse-error",
                JsonAt.text(ApiFixture.parse(response.body()), "/type"));
    }

    @Test
    @DisplayName("본문이 JSON이 아니거나 비어 있으면 400이고, 파서 내부를 응답에 담지 않는다")
    void malformedBodyRejected() {
        for (String body : List.of("", "not json", "[]", "{\"dsl\":5}")) {
            ApiResponse response = api.handle(ApiRequest.post(PATH, body));
            assertEquals(400, response.status(), "본문: " + body);
            String text = response.body();
            assertFalse(text.contains("dev.clipsplatform"), "내부 경로가 샜다: " + text);
            assertFalse(text.contains("Exception"), "예외 이름이 샜다: " + text);
        }
    }

    @Test
    @DisplayName("오류 응답은 problem+json이고 request_id를 헤더와 본문에 함께 담는다")
    void problemResponseShape() {
        ApiRequest request = ApiRequest.post(PATH, "{}").withHeader("X-Request-Id", "req-123");
        ApiResponse response = api.handle(request);
        assertEquals(ApiResponse.PROBLEM_JSON, response.contentType());
        assertEquals("req-123", response.headers().get("X-Request-Id"));
        assertEquals("req-123", JsonAt.text(ApiFixture.parse(response.body()), "/request_id"));
    }

    @Test
    @DisplayName("클라이언트가 보낸 요청 ID의 제어문자를 지운다 (헤더 주입·로그 위조 방지)")
    void requestIdSanitized() {
        ApiRequest request = ApiRequest.post(PATH, "{\"dsl\":\"\",\"time_range\":"
                + ApiFixture.dayRange() + "}").withHeader("X-Request-Id", "ok\r\nX-Evil: 1");
        ApiResponse response = api.handle(request);
        String echoed = response.headers().get("X-Request-Id");
        assertFalse(echoed.contains("\r"), "CR가 남았다: " + echoed);
        assertFalse(echoed.contains("\n"), "LF가 남았다: " + echoed);
        assertFalse(echoed.contains(" "), "공백이 남았다: " + echoed);
    }

    @Test
    @DisplayName("요청 ID가 없으면 서버가 만들고, 요청마다 다르다")
    void requestIdGenerated() {
        String first = api.handle(ApiRequest.post(PATH, "{}")).headers().get("X-Request-Id");
        String second = api.handle(ApiRequest.post(PATH, "{}")).headers().get("X-Request-Id");
        assertFalse(first.isBlank());
        assertNotEquals(first, second);
    }

    @Test
    @DisplayName("모르는 경로와 메서드는 404다")
    void unknownRouteIsNotFound() {
        assertEquals(404, api.handle(ApiRequest.post("/api/v1/nope", "{}")).status());
        assertEquals(404, api.handle(ApiRequest.get(PATH, Map.of())).status());
    }

    @Test
    @DisplayName("원본을 보관한 행은 raw를 담고, 없는 행은 null이다 (빈 문자열과 다르다)")
    void rawIsNullWhenAbsent() {
        JsonObject response = ApiFixture.post(api, PATH,
                "{\"dsl\":\"\",\"time_range\":" + ApiFixture.dayRange()
                        + ",\"sort\":[{\"field\":\"event_time\",\"order\":\"desc\"}]}");
        long withRaw = response.find("rows").stream().count();
        assertEquals(1, withRaw, "응답에 rows가 있다");
        // 표본의 첫 레코드만 원본을 가진다. 나머지는 null이어야 한다.
        long nulls = JsonAt.array(response, "/rows").items().stream()
                .filter(row -> JsonAt.isNull(row, "/raw")).count();
        assertEquals(2, nulls, "원본이 없는 행은 null이다: " + response.toJson());
    }
}
