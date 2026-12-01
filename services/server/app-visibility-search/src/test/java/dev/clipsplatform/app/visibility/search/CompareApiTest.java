package dev.clipsplatform.app.visibility.search;

// POST /api/v1/query/compare (PoC 전용)가 spec/openapi/data-query.yaml대로 동작하는지 본다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.json.JsonObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class CompareApiTest {

    private static final String PATH = "/api/v1/query/compare";

    private final QueryApi api = ApiFixture.api();

    @Test
    @DisplayName("같은 질의를 두 엔진에 돌리면 결과가 같다고 알린다")
    void searchResultsMatch() {
        JsonObject response = ApiFixture.post(api, PATH, compareBody("search",
                "{\"dsl\":\"action = deny\",\"time_range\":" + ApiFixture.dayRange() + "}"));
        assertTrue(JsonAt.bool(response, "/results_match"));
        assertTrue(JsonAt.isNull(response, "/mismatch_reason"));
        assertEquals("rows", JsonAt.text(response, "/compare_mode"));
        assertEquals(2, JsonAt.size(response, "/engines"));
    }

    @Test
    @DisplayName("엔진별 응답 시간과 스캔·반환 행 수를 돌려준다 (저장소 비교의 근거)")
    void perEngineMeasurements() {
        JsonObject response = ApiFixture.post(api, PATH, compareBody("search",
                "{\"dsl\":\"\",\"time_range\":" + ApiFixture.dayRange() + "}"));
        for (int i = 0; i < 2; i++) {
            String at = "/engines/" + i;
            assertEquals("ok", JsonAt.text(response, at + "/status"));
            assertTrue(JsonAt.number(response, at + "/took_ms") >= 0, at + "에 took_ms가 없다");
            assertFalse(JsonAt.isNull(response, at + "/scanned_rows"));
            assertEquals(3, JsonAt.number(response, at + "/returned_rows"));
            assertFalse(JsonAt.bool(response, at + "/truncated"));
        }
        assertEquals(ApiFixture.PRIMARY_ENGINE, JsonAt.text(response, "/engines/0/engine"));
        assertEquals(ApiFixture.SECONDARY_ENGINE, JsonAt.text(response, "/engines/1/engine"));
    }

    @Test
    @DisplayName("통계도 비교한다")
    void statsResultsMatch() {
        JsonObject response = ApiFixture.post(api, PATH, compareBody("stats",
                "{\"time_range\":" + ApiFixture.dayRange()
                        + ",\"aggregation\":{\"kind\":\"top_n\",\"field\":\"action\",\"limit\":5}}"));
        assertTrue(JsonAt.bool(response, "/results_match"));
        assertEquals(2, JsonAt.size(response, "/engines"));
    }

    @Test
    @DisplayName("한쪽 엔진이 없어도 200이고, 그 엔진의 status가 unavailable이다")
    void missingEngineIsReportedNotFailed() {
        QueryApi single = ApiFixture.apiWithOneEngine();
        ApiResponse raw = single.handle(ApiRequest.post(PATH, compareBody("search",
                "{\"dsl\":\"\",\"time_range\":" + ApiFixture.dayRange() + "}")));
        // 비교 자체가 실패한 것이 아니다.
        assertEquals(200, raw.status());
        JsonObject response = ApiFixture.parse(raw.body());
        assertEquals("ok", JsonAt.text(response, "/engines/0/status"));
        assertEquals("unavailable", JsonAt.text(response, "/engines/1/status"));
        assertEquals("urn:problem:data.query.engine-unavailable",
                JsonAt.text(response, "/engines/1/problem/type"));
        // 실행된 엔진이 2개 미만이므로 비교할 수 없다. false가 아니라 null이다.
        assertTrue(JsonAt.isNull(response, "/results_match"));
    }

    @Test
    @DisplayName("실행하지 못한 엔진의 행 수는 0이 아니라 null이다")
    void unavailableEngineHasNullCounts() {
        QueryApi single = ApiFixture.apiWithOneEngine();
        JsonObject response = ApiFixture.post(single, PATH, compareBody("search",
                "{\"dsl\":\"\",\"time_range\":" + ApiFixture.dayRange() + "}"));
        assertTrue(JsonAt.isNull(response, "/engines/1/returned_rows"));
        assertTrue(JsonAt.isNull(response, "/engines/1/took_ms"));
        assertTrue(JsonAt.isNull(response, "/engines/1/scanned_rows"));
    }

    @Test
    @DisplayName("compare_mode가 none이면 비교하지 않고 시간만 잰다")
    void noneModeSkipsComparison() {
        JsonObject response = ApiFixture.post(api, PATH,
                "{\"kind\":\"search\",\"engines\":[\"" + ApiFixture.PRIMARY_ENGINE + "\",\""
                        + ApiFixture.SECONDARY_ENGINE + "\"],\"compare_mode\":\"none\",\"request\":"
                        + "{\"dsl\":\"\",\"time_range\":" + ApiFixture.dayRange() + "}}");
        assertTrue(JsonAt.isNull(response, "/results_match"));
        assertEquals("none", JsonAt.text(response, "/compare_mode"));
        assertTrue(JsonAt.number(response, "/engines/0/took_ms") >= 0);
    }

    @Test
    @DisplayName("row_count 모드는 행 수만 본다")
    void rowCountMode() {
        JsonObject response = ApiFixture.post(api, PATH,
                "{\"kind\":\"search\",\"engines\":[\"" + ApiFixture.PRIMARY_ENGINE + "\",\""
                        + ApiFixture.SECONDARY_ENGINE + "\"],\"compare_mode\":\"row_count\","
                        + "\"request\":{\"dsl\":\"\",\"time_range\":" + ApiFixture.dayRange() + "}}");
        assertTrue(JsonAt.bool(response, "/results_match"));
        assertEquals("row_count", JsonAt.text(response, "/compare_mode"));
    }

    @Test
    @DisplayName("본문의 engine은 무시한다. 엔진은 engines가 정한다")
    void innerEngineIgnored() {
        JsonObject response = ApiFixture.post(api, PATH, compareBody("search",
                "{\"dsl\":\"\",\"time_range\":" + ApiFixture.dayRange()
                        + ",\"engine\":\"not-a-real-engine\"}"));
        assertEquals(ApiFixture.PRIMARY_ENGINE, JsonAt.text(response, "/engines/0/engine"));
        assertEquals("ok", JsonAt.text(response, "/engines/0/status"));
    }

    @Test
    @DisplayName("같은 엔진을 두 번 적으면 거절한다")
    void duplicateEnginesRejected() {
        ApiResponse response = api.handle(ApiRequest.post(PATH,
                "{\"kind\":\"search\",\"engines\":[\"" + ApiFixture.PRIMARY_ENGINE + "\",\""
                        + ApiFixture.PRIMARY_ENGINE + "\"],\"request\":{\"dsl\":\"\",\"time_range\":"
                        + ApiFixture.dayRange() + "}}"));
        assertEquals(400, response.status());
    }

    @Test
    @DisplayName("kind가 search도 stats도 아니면 거절한다")
    void unknownKindRejected() {
        ApiResponse response = api.handle(ApiRequest.post(PATH, compareBody("pivot",
                "{\"dsl\":\"\",\"time_range\":" + ApiFixture.dayRange() + "}")));
        assertEquals(400, response.status());
    }

    @Test
    @DisplayName("안쪽 질의가 잘못되면 비교 전에 거절한다")
    void invalidInnerRequestRejected() {
        ApiResponse response = api.handle(ApiRequest.post(PATH,
                compareBody("search", "{\"dsl\":\"action = deny\"}")));
        assertEquals(400, response.status());
        assertEquals("urn:problem:data.query.time-range-required",
                JsonAt.text(ApiFixture.parse(response.body()), "/type"));
    }

    private static String compareBody(String kind, String request) {
        return "{\"kind\":\"" + kind + "\",\"engines\":[\"" + ApiFixture.PRIMARY_ENGINE + "\",\""
                + ApiFixture.SECONDARY_ENGINE + "\"],\"request\":" + request + "}";
    }
}
