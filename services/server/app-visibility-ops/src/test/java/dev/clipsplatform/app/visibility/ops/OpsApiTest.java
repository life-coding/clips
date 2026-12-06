package dev.clipsplatform.app.visibility.ops;

// 운영 API 엔드포인트: 응답 모양을 ops-metrics.yaml·common.yaml 원본과 대조한다 (H6 완료 기준 "OpenAPI 대조").
// 리스너 목록은 ingest 지표에서 만든다(추가·중지 위임은 ListenerDelegationTest). loadgen은 가짜 loggen으로 위임을 본다.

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
    @DisplayName("리스너 목록·하나는 ingest 지표에서 만들고 행마다 process·instance를 채운다 (추가·중지 위임은 ListenerDelegationTest)")
    void listeners() throws Exception {
        try (FakeProcess ingest = FakeProcess.metrics(OpsFixture.ingest(Instant.now(), "syslog-udp", 5514));
                OpsApi api = OpsFixture.api(List.of(target("ingest", "go", ingest.baseUrl())), Optional.empty())) {
            api.collectNow();

            RecordingSink list = call(api, "GET", OpsApi.LISTENERS_PATH, "", null);
            assertEquals(200, list.status);
            assertConforms(spec, "ListenerListResponse", list.json());
            assertEquals("\"ok\"", json(list.json(), "/status"));
            assertEquals("\"syslog-udp\"", json(list.json(), "/listeners/0/id"));
            assertEquals("5514", json(list.json(), "/listeners/0/port"));
            assertEquals("\"listening\"", json(list.json(), "/listeners/0/status"));
            assertEquals("100", json(list.json(), "/listeners/0/counters/received_events_total"));
            assertEquals("\"ingest\"", json(list.json(), "/listeners/0/process"));
            assertEquals("\"go\"", json(list.json(), "/listeners/0/instance"));

            RecordingSink one = call(api, "GET", OpsApi.LISTENER_PREFIX + "syslog-udp", "", null);
            assertEquals(200, one.status);
            assertConforms(spec, "Listener", one.json());

            assertProblem(call(api, "GET", OpsApi.LISTENER_PREFIX + "nope", "", null), 404, OpsProblems.NOT_FOUND);
            assertProblem(call(api, "GET", OpsApi.LISTENER_PREFIX + "Bad..Id", "", null), 404,
                    OpsProblems.NOT_FOUND);
            // 그 ingest가 리스너 관리 API를 열지 않았으면(가짜 프로세스에 경로가 없다 → 404) 503이다.
            RecordingSink create = call(api, "POST", OpsApi.LISTENERS_PATH,
                    "{\"protocol\":\"udp\",\"port\":5515,\"device_type\":\"NGFW\"}", null);
            assertProblem(create, 503, OpsProblems.SERVICE_UNAVAILABLE);
            assertTrue(json(create.json(), "/detail").contains("리스너 관리 API를 열지 않았다"));
            assertProblem(call(api, "DELETE", OpsApi.LISTENER_PREFIX + "syslog-udp", "", null), 503,
                    OpsProblems.SERVICE_UNAVAILABLE);
        }
    }

    @Test
    @DisplayName("ingest가 죽어 있으면 리스너 목록은 비고 status가 unreachable, 설정이 없으면 not_configured")
    void listenersWhenIngestDown() throws Exception {
        try (OpsApi down = OpsFixture.api(List.of(target("ingest", null, OpsFixture.closedPort())), Optional.empty());
                OpsApi none = OpsFixture.api(List.of(), Optional.empty())) {
            down.collectNow();
            none.collectNow();
            RecordingSink downList = call(down, "GET", OpsApi.LISTENERS_PATH, "", null);
            assertConforms(spec, "ListenerListResponse", downList.json());
            assertEquals("\"unreachable\"", json(downList.json(), "/status"));
            assertEquals("[]", json(downList.json(), "/listeners"));
            assertEquals("\"not_configured\"",
                    json(call(none, "GET", OpsApi.LISTENERS_PATH, "", null).json(), "/status"));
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
