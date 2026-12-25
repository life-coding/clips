package dev.clipsplatform.app.visibility.search;

// POST /api/v1/stats/query가 spec/openapi/data-query.yaml대로 동작하는지 본다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class StatsApiTest {

    private static final String PATH = "/api/v1/stats/query";

    private final QueryApi api = ApiFixture.api();

    @Test
    @DisplayName("건수 집계는 표 하나로 온다")
    void count() {
        JsonObject response = ApiFixture.post(api, PATH,
                "{\"time_range\":" + ApiFixture.dayRange() + ",\"aggregation\":{\"kind\":\"count\"}}");
        assertEquals(1, JsonAt.size(response, "/result/columns"));
        assertEquals("count", JsonAt.text(response, "/result/columns/0/name"));
        assertEquals("metric", JsonAt.text(response, "/result/columns/0/role"));
        // 테넌트 0의 레코드만 센다. 다른 테넌트의 1건은 들어가지 않는다 (ADR-0002).
        assertEquals(3, JsonAt.number(response, "/result/rows/0/0"));
    }

    @Test
    @DisplayName("조건 DSL과 집계를 함께 보낼 수 있다")
    void countWithFilter() {
        JsonObject response = ApiFixture.post(api, PATH,
                "{\"dsl\":\"action = deny\",\"time_range\":" + ApiFixture.dayRange()
                        + ",\"aggregation\":{\"kind\":\"count\"}}");
        assertEquals(2, JsonAt.number(response, "/result/rows/0/0"));
    }

    @Test
    @DisplayName("Top-N은 차원과 지표 두 컬럼을 돌려준다")
    void topN() {
        JsonObject response = ApiFixture.post(api, PATH,
                "{\"time_range\":" + ApiFixture.dayRange()
                        + ",\"aggregation\":{\"kind\":\"top_n\",\"field\":\"action\",\"limit\":5}}");
        assertEquals(List.of("action", "count"), columnNames(response));
        assertEquals(List.of("dimension", "metric"), columnRoles(response));
        assertEquals("deny", JsonAt.text(response, "/result/rows/0/0"));
        assertEquals(2, JsonAt.number(response, "/result/rows/0/1"));
    }

    @Test
    @DisplayName("시계열 버킷 컬럼 이름은 bucket_start이고 RFC 3339 UTC다")
    void timeSeries() {
        JsonObject response = ApiFixture.post(api, PATH,
                "{\"time_range\":" + ApiFixture.dayRange()
                        + ",\"aggregation\":{\"kind\":\"time_series\",\"interval\":\"1h\","
                        + "\"metrics\":[{\"op\":\"count\"}]}}");
        assertEquals(List.of("bucket_start", "count"), columnNames(response));
        assertEquals("bucket", JsonAt.text(response, "/result/columns/0/role"));
        assertTrue(JsonAt.text(response, "/result/rows/0/0").endsWith("Z"),
                "버킷 시각이 UTC 표기가 아니다: " + response.toJson());
    }

    @Test
    @DisplayName("값이 없는 차원은 null 칸으로 오고 0으로 채우지 않는다")
    void missingDimensionIsNull() {
        JsonObject response = ApiFixture.post(api, PATH,
                "{\"time_range\":" + ApiFixture.dayRange()
                        + ",\"aggregation\":{\"kind\":\"top_n\",\"field\":\"user\",\"limit\":5}}");
        boolean sawNull = JsonAt.array(response, "/result/rows").items().stream()
                .anyMatch(row -> JsonAt.isNull(row, "/0"));
        assertTrue(sawNull, "user가 없는 레코드의 칸이 null이 아니다: " + response.toJson());
    }

    @Test
    @DisplayName("IR 직접 전달도 받는다")
    void statsByIr() {
        JsonObject response = ApiFixture.post(api, PATH,
                "{\"ir\":{\"version\":\"v0\",\"time_range\":" + ApiFixture.dayRange()
                        + ",\"aggregation\":{\"kind\":\"count\"}}}");
        assertEquals(3, JsonAt.number(response, "/result/rows/0/0"));
    }

    @Test
    @DisplayName("ir과 aggregation을 섞어 보내면 거절한다")
    void mixedFormsRejected() {
        ApiResponse response = api.handle(ApiRequest.post(PATH,
                "{\"ir\":{},\"time_range\":" + ApiFixture.dayRange()
                        + ",\"aggregation\":{\"kind\":\"count\"}}"));
        assertEquals(400, response.status());
    }

    @Test
    @DisplayName("시간 범위가 없으면 거절한다")
    void timeRangeRequired() {
        ApiResponse response = api.handle(ApiRequest.post(PATH,
                "{\"aggregation\":{\"kind\":\"count\"}}"));
        assertEquals(400, response.status());
        assertEquals("urn:problem:data.query.time-range-required",
                JsonAt.text(ApiFixture.parse(response.body()), "/type"));
    }

    @Test
    @DisplayName("통계 meta는 검색 meta에 롤업 정보를 더한 것이다")
    void statsMetaCarriesRollup() {
        JsonObject response = ApiFixture.post(api, PATH,
                "{\"time_range\":" + ApiFixture.dayRange() + ",\"aggregation\":{\"kind\":\"count\"}}");
        assertEquals(ApiFixture.PRIMARY_ENGINE, JsonAt.text(response, "/meta/engine"));
        assertTrue(JsonAt.number(response, "/meta/took_ms") >= 0);
        // 기준 구현에는 롤업 개념이 없다. 모르는 값을 false로 채우지 않는다 (common.yaml §6).
        assertTrue(JsonAt.isNull(response, "/meta/from_rollup"));
        assertTrue(JsonAt.isNull(response, "/meta/rollup_interval"));
        // 집계는 행 수 상한이 뜻이 없으므로 limit_applied가 null이다.
        assertTrue(JsonAt.isNull(response, "/meta/limit_applied"));
    }

    @Test
    @DisplayName("자료 기준 시각은 알 때만 싣는다 — 모르면 생략해 0 지연으로 보이지 않게 한다(H39)")
    void statsMetaCarriesDataAsOfOnlyWhenKnown() {
        String body = "{\"time_range\":" + ApiFixture.dayRange() + ",\"aggregation\":{\"kind\":\"count\"}}";
        JsonObject unknown = ApiFixture.post(api, PATH, body);
        assertTrue(((JsonObject) JsonAt.at(unknown, "/meta")).find("data_as_of").isEmpty());

        QueryApi known = ApiFixture.api();
        known.useDataFreshness(() -> java.util.Optional.of(java.time.Instant.parse("2026-12-26T01:02:03Z")));
        assertEquals("2026-12-26T01:02:03Z", JsonAt.text(ApiFixture.post(known, PATH, body), "/meta/data_as_of"));
    }

    @Test
    @DisplayName("engine으로 구현을 고를 수 있다")
    void engineSelection() {
        JsonObject response = ApiFixture.post(api, PATH,
                "{\"time_range\":" + ApiFixture.dayRange() + ",\"aggregation\":{\"kind\":\"count\"},"
                        + "\"engine\":\"" + ApiFixture.SECONDARY_ENGINE + "\"}");
        assertEquals(ApiFixture.SECONDARY_ENGINE, JsonAt.text(response, "/meta/engine"));
        assertFalse(JsonAt.bool(response, "/meta/engine_default_used"));
    }

    @Test
    @DisplayName("모르는 집계 kind는 400이고 입력을 그대로 되돌려주지 않는다")
    void unknownAggregationRejected() {
        ApiResponse response = api.handle(ApiRequest.post(PATH,
                "{\"time_range\":" + ApiFixture.dayRange()
                        + ",\"aggregation\":{\"kind\":\"vacuum\\u0007table\"}}"));
        assertEquals(400, response.status());
        assertFalse(response.body().contains(""), "제어문자가 응답에 남았다: " + response.body());
    }

    private static List<String> columnNames(Json response) {
        List<String> names = new ArrayList<>();
        for (Json column : JsonAt.array(response, "/result/columns").items()) {
            names.add(JsonAt.text(column, "/name"));
        }
        return names;
    }

    private static List<String> columnRoles(Json response) {
        List<String> roles = new ArrayList<>();
        for (Json column : JsonAt.array(response, "/result/columns").items()) {
            roles.add(JsonAt.text(column, "/role"));
        }
        return roles;
    }
}
