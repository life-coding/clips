package dev.clipsplatform.app.visibility.ops;

// 운영 API 엔드포인트: 응답 모양을 ops-metrics.yaml·common.yaml 원본과 대조한다 (H6 완료 기준 "OpenAPI 대조").
// 리스너·장비 등 수신 설정 경로는 PostgreSQL이 있어야 한다 — 그 동작은 OpsConfigApiIT(@Tag postgres). loadgen은 가짜 loggen으로 위임을 본다.

import static dev.clipsplatform.app.visibility.ops.OpsFixture.assertConforms;
import static dev.clipsplatform.app.visibility.ops.OpsFixture.call;
import static dev.clipsplatform.app.visibility.ops.OpsFixture.json;
import static dev.clipsplatform.app.visibility.ops.OpsFixture.target;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.app.visibility.search.ApiResponse;
import dev.clipsplatform.data.query.json.JsonObject;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class OpsApiTest {

    private static final String STATE = "{\"state\":\"running\",\"target_eps\":5000,\"actual_eps\":4990.5,"
            + "\"modules\":[{\"module_id\":2101,\"weight\":1}],"
            + "\"target\":{\"protocol\":\"udp\",\"host\":\"127.0.0.1\",\"port\":5514},"
            + "\"generated_events_total\":100,\"generated_bytes_total\":20000,\"send_errors_total\":0,"
            + "\"started_at\":\"2026-12-01T00:00:00Z\",\"elapsed_seconds\":1.5,\"duration_seconds\":null,"
            + "\"error\":null}";

    private final OpenApiSchema spec = new OpenApiSchema();

    @Test
    @DisplayName("GET /pipeline: 첫 수집 전에는 503, 뒤에는 최신 스냅샷(PipelineSnapshot)과 X-Request-Id")
    void pipeline() throws Exception {
        try (OpsApi api = OpsFixture.api(List.of(), Optional.empty())) {
            RecordingSink before = call(api, "GET", OpsApi.PIPELINE_PATH, "", "rid-1");
            assertProblem(before, 503, OpsProblems.SERVICE_UNAVAILABLE);
            assertEquals("rid-1", before.headers.get("X-Request-Id"));

            CollectedSnapshot collected = api.collectNow();
            RecordingSink after = call(api, "GET", OpsApi.PIPELINE_PATH, "", "rid-2");
            assertEquals(200, after.status);
            assertEquals(ApiResponse.JSON, after.contentType);
            assertEquals("rid-2", after.headers.get("X-Request-Id"));
            assertEquals(collected.json(), after.body.toString());
            assertConforms(spec, "PipelineSnapshot", after.json());
        }
    }

    @Test
    @DisplayName("S5 ingest 칸(모듈별 실패·표 개수·격리 사용량)이 스냅샷에 실리고 ingest 둘이면 개수는 더한다")
    void s5IngestFieldsReachPipelineSnapshot() throws Exception {
        String body = """
                {"process":"ingest","instance":"%s","collected_at":"%s","window_seconds":1,
                 "ingest":{"by_module":[{"module_id":1000000001,"label":null,"events_total":5,"eps":1,
                    "parse_failed_total":2,"parse_partial_total":1,"origin":"user","log_type_id":"custom-x"}],
                   "unregistered":{"tracked":3,"limit":65536,"evicted_total":0,"since":null,"sources":[]},
                   "candidates":{"tracked":1,"limit":1000,"evicted_total":0},
                   "quarantine":{"bytes_used":100,"bytes_limit":1073741824,"retention_seconds":604800,"lines":4,
                     "files":1,"dropped_total":0}}}
                """;
        try (FakeProcess go = FakeProcess.metrics(body.formatted("go", Instant.now()));
                FakeProcess java = FakeProcess.metrics(body.formatted("java", Instant.now()));
                OpsApi api = OpsFixture.api(List.of(target("ingest", "go", go.baseUrl()),
                        target("ingest", "java", java.baseUrl())), Optional.empty())) {
            JsonObject snapshot = api.collectNow().body();
            assertConforms(spec, "PipelineSnapshot", snapshot);
            assertEquals("4", json(snapshot, "/ingest/by_module/0/parse_failed_total"));
            assertEquals("\"user\"", json(snapshot, "/ingest/by_module/0/origin"));
            assertEquals("6", json(snapshot, "/ingest/unregistered/tracked"), "ingest마다 센 개수는 더한다");
            assertEquals("65536", json(snapshot, "/ingest/unregistered/limit"), "상한은 같을 때 그 값");
            assertEquals("8", json(snapshot, "/ingest/quarantine/lines"));
            assertFalse(snapshot.toJson().contains("\"sources\""), "큰 표의 행은 1초 스냅샷에 담지 않는다");
        }
    }

    @Test
    @DisplayName("설정 저장소(PostgreSQL)가 없는 server: 리스너·장비·장비 유형·리비전·후보 경로는 503(없다고 말하지 않는다)")
    void configPathsWithoutDatabase() throws Exception {
        try (OpsApi api = OpsFixture.api(List.of(), Optional.empty())) {
            api.collectNow();
            for (String[] call : List.of(new String[] {"GET", OpsApi.LISTENERS_PATH},
                    new String[] {"POST", OpsApi.LISTENERS_PATH}, new String[] {"DELETE", OpsApi.LISTENER_PREFIX + "udp-514"},
                    new String[] {"POST", OpsApi.LISTENER_PREFIX + "udp-514/test-logs"},
                    new String[] {"GET", "/api/v1/devices"}, new String[] {"GET", "/api/v1/devices/status"},
                    new String[] {"GET", "/api/v1/device-types"}, new String[] {"GET", "/api/v1/ingest/config/revision"},
                    new String[] {"GET", "/api/v1/ingest/candidates"})) {
                RecordingSink sink = call(api, call[0], call[1], "{\"protocol\":\"udp\",\"port\":514}", "rid");
                assertProblem(sink, 503, OpsProblems.SERVICE_UNAVAILABLE);
                assertTrue(OpsApi.handles(call[1]), call[1]);
            }
            assertFalse(OpsApi.handles("/api/v1/logs/search"), "검색 API 경로는 맡지 않는다");
        }
    }

    @Test
    @DisplayName("loadgen GET·PUT은 loggen으로 넘기고 응답을 그대로 준다(X-Request-Id는 우리가 보낸 값)")
    void loadgenDelegates() throws Exception {
        try (FakeProcess loggen = new FakeProcess(LoadgenClient.PATH, FakeProcess.Reply.json(STATE));
                OpsApi api = OpsFixture.api(List.of(), Optional.of(loggen.baseUrl()))) {
            RecordingSink get = call(api, "GET", OpsApi.LOADGEN_PATH, "", "lg-1");
            assertEquals(200, get.status);
            assertConforms(spec, "LoadgenState", get.json());
            assertEquals("lg-1", get.headers.get("X-Request-Id"));
            assertEquals("lg-1", loggen.received.get(0).requestId());

            String command = "{\"action\":\"start\",\"target_eps\":5000}";
            RecordingSink put = call(api, "PUT", OpsApi.LOADGEN_PATH, command, "lg-2");
            assertEquals(200, put.status);
            assertEquals("PUT", loggen.received.get(1).method());
            assertEquals(command, loggen.received.get(1).body());

            String problem = "{\"type\":\"urn:problem:common.bad-request\",\"title\":\"요청 모양이 명세와 다르다\","
                    + "\"status\":400,\"detail\":\"action은 start, update, stop 중 하나여야 한다\",\"request_id\":\"lg-3\"}";
            loggen.reply(new FakeProcess.Reply(400, "application/problem+json", problem, java.time.Duration.ZERO));
            RecordingSink rejected = call(api, "PUT", OpsApi.LOADGEN_PATH, "{\"action\":\"jump\"}", "lg-3");
            assertProblem(rejected, 400, "urn:problem:common.bad-request");
            assertEquals(OpsFixture.parse(problem).toJson(), rejected.body.toString());
        }
    }

    @Test
    @DisplayName("loggen에 닿지 못하면 GET은 200 state=unavailable, PUT은 503 loadgen-unavailable")
    void loadgenUnavailable() throws Exception {
        try (OpsApi down = OpsFixture.api(List.of(), Optional.of(OpsFixture.closedPort()));
                OpsApi none = OpsFixture.api(List.of(), Optional.empty())) {
            for (OpsApi api : List.of(down, none)) {
                RecordingSink get = call(api, "GET", OpsApi.LOADGEN_PATH, "", null);
                assertEquals(200, get.status);
                assertConforms(spec, "LoadgenState", get.json());
                assertEquals("\"unavailable\"", json(get.json(), "/state"));
                assertProblem(call(api, "PUT", OpsApi.LOADGEN_PATH, "{\"action\":\"stop\"}", null), 503,
                        OpsProblems.LOADGEN_UNAVAILABLE);
            }
            assertProblem(call(down, "PUT", OpsApi.LOADGEN_PATH, "not json", null), 400, OpsProblems.BAD_REQUEST);
            assertProblem(call(down, "PUT", OpsApi.LOADGEN_PATH, "[1]", null), 400, OpsProblems.BAD_REQUEST);
        }
    }

    @Test
    @DisplayName("loggen이 JSON이 아닌 것을 주면 그대로 옮기지 않는다")
    void loadgenGarbage() throws Exception {
        try (FakeProcess loggen = new FakeProcess(LoadgenClient.PATH,
                new FakeProcess.Reply(200, "text/html", "<html>", java.time.Duration.ZERO));
                OpsApi api = OpsFixture.api(List.of(), Optional.of(loggen.baseUrl()))) {
            assertEquals("\"unavailable\"", json(call(api, "GET", OpsApi.LOADGEN_PATH, "", null).json(), "/state"));
            assertProblem(call(api, "PUT", OpsApi.LOADGEN_PATH, "{\"action\":\"stop\"}", null), 503,
                    OpsProblems.LOADGEN_UNAVAILABLE);
        }
    }

    @Test
    @DisplayName("제품 기본 설정에서는 loadgen 경로가 없다: GET·PUT 모두 404이고 loggen으로 아무것도 넘기지 않는다 (IC-R20)")
    void loadgenAbsentByDefault() throws Exception {
        assertFalse(OpsSettings.defaults().loadgenEnabled());
        try (FakeProcess loggen = new FakeProcess(LoadgenClient.PATH, FakeProcess.Reply.json(STATE));
                OpsApi product = OpsApi.manual(OpsFixture.settings(List.of(), java.time.Duration.ofMillis(800), false,
                        Optional.of(loggen.baseUrl())), OpsFixture.self(), java.time.Clock.systemUTC());
                OpsApi defaults = OpsApi.manual(OpsSettings.defaults(), OpsFixture.self(),
                        java.time.Clock.systemUTC())) {
            for (OpsApi api : List.of(product, defaults)) {
                assertProblem(call(api, "GET", OpsApi.LOADGEN_PATH, "", null), 404, OpsProblems.NOT_FOUND);
                assertProblem(call(api, "PUT", OpsApi.LOADGEN_PATH, "{\"action\":\"start\",\"target_eps\":1}", null),
                        404, OpsProblems.NOT_FOUND);
            }
            assertEquals(List.of(), loggen.received);
        }
    }

    @Test
    @DisplayName("모르는 경로·메서드는 404 problem이다")
    void unknownRoutes() throws Exception {
        try (OpsApi api = OpsFixture.api(List.of(), Optional.empty())) {
            assertProblem(call(api, "GET", OpsApi.PREFIX + "/nope", "", null), 404, OpsProblems.NOT_FOUND);
            assertProblem(call(api, "POST", OpsApi.PIPELINE_PATH, "", null), 404, OpsProblems.NOT_FOUND);
            assertProblem(call(api, "DELETE", OpsApi.LOADGEN_PATH, "", null), 404, OpsProblems.NOT_FOUND);
            assertTrue(OpsApi.handles("/api/v1/ops/pipeline"));
            assertTrue(!OpsApi.handles("/api/v1/opsx"));
        }
    }

    private void assertProblem(RecordingSink sink, int status, String type) {
        assertEquals(status, sink.status);
        assertEquals(ApiResponse.PROBLEM_JSON, sink.contentType);
        JsonObject body = sink.json();
        assertEquals("\"" + type + "\"", json(body, "/type"));
        assertEquals(String.valueOf(status), json(body, "/status"));
        assertEquals(List.of(), spec.violationsInCommon("Problem", body));
    }
}
