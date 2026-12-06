package dev.clipsplatform.app.visibility.ops;

// 리스너 추가·중지 위임(S4, H7 ④): 가짜 ingest(루프백)의 /internal/listeners로 넘기는지, ingest의 판단을 그대로
// 돌려주는지, instance 인자로 대상을 고르는지, 응답이 ops-metrics.yaml·common.yaml과 맞는지 본다.

import static dev.clipsplatform.app.visibility.ops.OpsFixture.assertConforms;
import static dev.clipsplatform.app.visibility.ops.OpsFixture.call;
import static dev.clipsplatform.app.visibility.ops.OpsFixture.json;
import static dev.clipsplatform.app.visibility.ops.OpsFixture.target;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.app.visibility.search.ApiResponse;
import dev.clipsplatform.data.query.json.JsonObject;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ListenerDelegationTest {

    private static final String SPEC_BODY = "{\"protocol\":\"udp\",\"port\":5515,\"device_type\":\"NGFW\"}";

    /**
     * ingest가 201로 돌려주는 Listener. ingest 내부 API는 process·instance를 적지 않는다. device_type·format_version은
     * D4 전 ingest-go가 아직 돌려주는 S4 칸이다 — server가 지우는지 본다(S5).
     */
    private static final String CREATED = "{\"id\":\"udp-5515\",\"name\":\"udp-5515\",\"protocol\":\"udp\","
            + "\"bind\":\"0.0.0.0\",\"port\":5515,\"device_type\":\"NGFW\",\"format_version\":null,\"enabled\":true,"
            + "\"status\":\"listening\",\"since\":\"2026-12-02T00:00:00Z\"}";

    private static final String CONFLICT = "{\"type\":\"urn:problem:data.ops.listener-port-in-use\","
            + "\"title\":\"포트를 이미 쓰고 있다\",\"status\":409,\"detail\":\"같은 protocol·port 리스너가 있다\","
            + "\"request_id\":\"d-2\"}";

    private final OpenApiSchema spec = new OpenApiSchema();

    @Test
    @DisplayName("ingest가 하나면 POST는 본문·X-Request-Id를 그대로 넘기고, 201 Listener에 process를 채우고 Location을 준다")
    void createDelegates() throws Exception {
        try (FakeProcess ingest = ingest("go-side", reply(201, ApiResponse.JSON, CREATED), noContent());
                OpsApi api = OpsFixture.api(List.of(target("ingest", null, ingest.baseUrl())), Optional.empty())) {
            RecordingSink created = call(api, "POST", OpsApi.LISTENERS_PATH, SPEC_BODY, "d-1");

            assertEquals(201, created.status);
            assertEquals("d-1", created.headers.get("X-Request-Id"));
            assertEquals(OpsApi.LISTENER_PREFIX + "udp-5515", created.headers.get("Location"));
            assertConforms(spec, "Listener", created.json());
            assertEquals("\"ingest\"", json(created.json(), "/process"));
            // ingest가 하나이고 이름이 없으면 instance를 생략한다.
            assertFalse(created.json().has("instance"));
            // S5: ingest-go(D4 전)가 돌려준 device_type·format_version은 응답에서 지운다(Listener는 닫힌 잎).
            assertFalse(created.json().has("device_type"));
            assertFalse(created.json().has("format_version"));

            FakeProcess.Received sent = last(ingest);
            assertEquals("POST", sent.method());
            assertEquals(ListenerControl.INTERNAL_PATH, sent.path());
            assertEquals("d-1", sent.requestId());
            assertEquals(SPEC_BODY, sent.body());
        }
    }

    @Test
    @DisplayName("DELETE는 /internal/listeners/{id}로 넘기고 204, 규칙에 맞지 않는 id는 넘기지 않고 400이다")
    void deleteDelegates() throws Exception {
        try (FakeProcess ingest = ingest("go-side", reply(201, ApiResponse.JSON, CREATED), noContent());
                OpsApi api = OpsFixture.api(List.of(target("ingest", null, ingest.baseUrl())), Optional.empty())) {
            RecordingSink deleted = call(api, "DELETE", OpsApi.LISTENER_PREFIX + "udp-5515", "", "d-3");
            assertEquals(204, deleted.status);
            assertEquals("", deleted.body.toString());
            assertEquals("d-3", deleted.headers.get("X-Request-Id"));
            assertEquals("DELETE", last(ingest).method());
            assertEquals(ListenerControl.INTERNAL_PATH + "/udp-5515", last(ingest).path());

            int before = ingest.received.size();
            assertProblem(call(api, "DELETE", OpsApi.LISTENER_PREFIX + "..%2F..%2Fx", "", null), 400,
                    OpsProblems.BAD_REQUEST);
            assertProblem(call(api, "DELETE", OpsApi.LISTENER_PREFIX + "Upper", "", null), 400,
                    OpsProblems.BAD_REQUEST);
            assertEquals(before, ingest.received.size(), "규칙에 맞지 않는 id를 ingest로 넘겼다");
        }
    }

    @Test
    @DisplayName("ingest의 400·409·413·422는 status·type·본문 그대로, 404·405는 503, 5xx는 500, 해석 못 하는 거절은 503")
    void ingestAnswersPassThrough() throws Exception {
        String rejected = "{\"type\":\"urn:problem:data.ingest.listener-rejected\",\"title\":\"열 수 없다\","
                + "\"status\":422,\"detail\":\"특권 포트다\",\"request_id\":\"x\"}";
        String tooLarge = "{\"type\":\"urn:problem:common.payload-too-large\",\"title\":\"요청 본문이 너무 크다\","
                + "\"status\":413,\"detail\":\"본문이 상한 65536바이트를 넘었다\",\"request_id\":\"x\"}";
        String badRequest = "{\"type\":\"urn:problem:common.bad-request\",\"title\":\"요청 모양이 명세와 다르다\","
                + "\"status\":400,\"detail\":\"모르는 칸이다\",\"request_id\":\"x\"}";
        record Case(FakeProcess.Reply reply, int status, String type) {
        }
        List<Case> cases = List.of(
                new Case(reply(409, ApiResponse.PROBLEM_JSON, CONFLICT), 409,
                        "urn:problem:data.ops.listener-port-in-use"),
                new Case(reply(422, ApiResponse.PROBLEM_JSON, rejected), 422,
                        "urn:problem:data.ingest.listener-rejected"),
                new Case(reply(413, ApiResponse.PROBLEM_JSON, tooLarge), 413, "urn:problem:common.payload-too-large"),
                new Case(reply(400, ApiResponse.PROBLEM_JSON, badRequest), 400, OpsProblems.BAD_REQUEST),
                new Case(reply(404, ApiResponse.PROBLEM_JSON, "{}"), 503, OpsProblems.SERVICE_UNAVAILABLE),
                new Case(reply(405, "text/plain", ""), 503, OpsProblems.SERVICE_UNAVAILABLE),
                new Case(reply(500, ApiResponse.PROBLEM_JSON, "{}"), 500, OpsProblems.INTERNAL_ERROR),
                new Case(reply(409, "text/plain", "busy"), 503, OpsProblems.SERVICE_UNAVAILABLE),
                // 201인데 무엇을 열었는지 모르면 성공으로 꾸미지 않는다.
                new Case(reply(201, ApiResponse.JSON, "{\"status\":\"listening\"}"), 500, OpsProblems.INTERNAL_ERROR));
        for (Case c : cases) {
            try (FakeProcess ingest = ingest("go-side", c.reply(), c.reply());
                    OpsApi api = OpsFixture.api(List.of(target("ingest", null, ingest.baseUrl())),
                            Optional.empty())) {
                RecordingSink created = call(api, "POST", OpsApi.LISTENERS_PATH, SPEC_BODY, "p-1");
                assertProblem(created, c.status(), c.type());
                assertEquals("p-1", created.headers.get("X-Request-Id"));
            }
        }
        // 그대로 옮긴 본문은 ingest의 문장이다(server가 고쳐 쓰지 않는다).
        try (FakeProcess ingest = ingest("go-side", reply(409, ApiResponse.PROBLEM_JSON, CONFLICT), noContent());
                OpsApi api = OpsFixture.api(List.of(target("ingest", null, ingest.baseUrl())), Optional.empty())) {
            assertEquals(CONFLICT, call(api, "POST", OpsApi.LISTENERS_PATH, SPEC_BODY, null).body.toString());
        }
    }

    @Test
    @DisplayName("ingest에 닿지 못하거나, 수집 대상에 ingest가 없거나, 주소가 없으면 503이다")
    void unreachable() throws Exception {
        try (OpsApi down = OpsFixture.api(List.of(target("ingest", null, OpsFixture.closedPort())), Optional.empty());
                OpsApi none = OpsFixture.api(List.of(), Optional.empty());
                OpsApi unset = OpsFixture.api(List.of(target("ingest", null, null)), Optional.empty())) {
            for (OpsApi api : List.of(down, none, unset)) {
                assertProblem(call(api, "POST", OpsApi.LISTENERS_PATH, SPEC_BODY, null), 503,
                        OpsProblems.SERVICE_UNAVAILABLE);
                assertProblem(call(api, "DELETE", OpsApi.LISTENER_PREFIX + "udp-5515", "", null), 503,
                        OpsProblems.SERVICE_UNAVAILABLE);
            }
        }
    }

    @Test
    @DisplayName("ingest가 둘이면 instance로 고른다: 생략·모르는 이름은 400, 고른 쪽에만 넘기고 응답에 instance를 채운다")
    void twoIngestsChooseByInstance() throws Exception {
        try (FakeProcess go = ingest("go-side", reply(201, ApiResponse.JSON, CREATED), noContent());
                FakeProcess java = ingest("java-side", reply(201, ApiResponse.JSON, CREATED), noContent());
                OpsApi api = OpsFixture.api(List.of(target("ingest", "go", go.baseUrl()),
                        target("ingest", "java", java.baseUrl())), Optional.empty())) {
            assertProblem(call(api, "POST", OpsApi.LISTENERS_PATH, SPEC_BODY, null), 400, OpsProblems.BAD_REQUEST);
            assertProblem(call(api, "POST", OpsApi.LISTENERS_PATH, "nope", SPEC_BODY, null), 400,
                    OpsProblems.BAD_REQUEST);
            assertProblem(call(api, "POST", OpsApi.LISTENERS_PATH, "", SPEC_BODY, null), 400,
                    OpsProblems.BAD_REQUEST);
            assertProblem(call(api, "DELETE", OpsApi.LISTENER_PREFIX + "udp-5515", "", null), 400,
                    OpsProblems.BAD_REQUEST);
            assertTrue(go.received.isEmpty() && java.received.isEmpty(), "고르지 못했는데 넘겼다");

            RecordingSink created = call(api, "POST", OpsApi.LISTENERS_PATH, "java", SPEC_BODY, "c-1");
            assertEquals(201, created.status);
            assertConforms(spec, "Listener", created.json());
            assertEquals("\"java\"", json(created.json(), "/instance"));
            assertEquals(OpsApi.LISTENER_PREFIX + "udp-5515?instance=java", created.headers.get("Location"));
            assertEquals(1, java.received.size());
            assertTrue(go.received.isEmpty());

            assertEquals(204, call(api, "DELETE", OpsApi.LISTENER_PREFIX + "udp-5515", "go", "", null).status);
            assertEquals("DELETE", last(go).method());
        }
    }

    @Test
    @DisplayName("설정에 instance가 없으면 ingest가 지표에 적은 instance로 고른다")
    void reportedInstance() throws Exception {
        String reported = OpsFixture.ingest(Instant.now(), "syslog-udp", 5514)
                .replaceFirst("\"process\":\"ingest\",", "\"process\":\"ingest\",\"instance\":\"java\",");
        try (FakeProcess java = new FakeProcess(PipelineCollector.METRICS_PATH, FakeProcess.Reply.json(reported))
                        .route(ListenerControl.INTERNAL_PATH, (method, path) -> reply(201, ApiResponse.JSON, CREATED));
                OpsApi api = OpsFixture.api(List.of(target("ingest", null, java.baseUrl())), Optional.empty())) {
            api.collectNow();
            RecordingSink created = call(api, "POST", OpsApi.LISTENERS_PATH, "java", SPEC_BODY, null);
            assertEquals(201, created.status);
            assertEquals("\"java\"", json(created.json(), "/instance"));
        }
    }

    @Test
    @DisplayName("GET /{id}: 같은 id가 두 ingest에 있으면 instance 없이는 400, 있으면 그 행, 모르는 instance는 400")
    void getByInstance() throws Exception {
        Instant now = Instant.now();
        try (FakeProcess go = FakeProcess.metrics(OpsFixture.ingest(now, "syslog-udp", 5514));
                FakeProcess java = FakeProcess.metrics(OpsFixture.ingest(now, "syslog-udp", 5514));
                OpsApi api = OpsFixture.api(List.of(target("ingest", "go", go.baseUrl()),
                        target("ingest", "java", java.baseUrl())), Optional.empty())) {
            api.collectNow();
            String path = OpsApi.LISTENER_PREFIX + "syslog-udp";
            assertProblem(call(api, "GET", path, "", null), 400, OpsProblems.BAD_REQUEST);
            RecordingSink one = call(api, "GET", path, "java", "", null);
            assertEquals(200, one.status);
            assertConforms(spec, "Listener", one.json());
            assertEquals("\"java\"", json(one.json(), "/instance"));
            assertEquals("\"java\"", json(one.json(), "/counters/instance"));
            assertProblem(call(api, "GET", path, "rust", "", null), 400, OpsProblems.BAD_REQUEST);
            assertProblem(call(api, "GET", OpsApi.LISTENER_PREFIX + "nope", "go", "", null), 404,
                    OpsProblems.NOT_FOUND);

            RecordingSink list = call(api, "GET", OpsApi.LISTENERS_PATH, "", null);
            assertConforms(spec, "ListenerListResponse", list.json());
            assertEquals("[\"go\",\"java\"]", List.of(json(list.json(), "/listeners/0/instance"),
                    json(list.json(), "/listeners/1/instance")).toString().replace(" ", ""));
        }
    }

    /** 지표와 리스너 API를 함께 내는 가짜 ingest. POST는 {@code post}, DELETE는 {@code delete}로 답한다. */
    private static FakeProcess ingest(String label, FakeProcess.Reply post, FakeProcess.Reply delete)
            throws java.io.IOException {
        return new FakeProcess(PipelineCollector.METRICS_PATH,
                FakeProcess.Reply.json(OpsFixture.ingest(Instant.now(), label, 5514)))
                .route(ListenerControl.INTERNAL_PATH, (method, path) -> "DELETE".equals(method) ? delete : post);
    }

    private static FakeProcess.Reply reply(int status, String contentType, String body) {
        return new FakeProcess.Reply(status, contentType, body, Duration.ZERO);
    }

    private static FakeProcess.Reply noContent() {
        return new FakeProcess.Reply(204, ApiResponse.JSON, "", Duration.ZERO);
    }

    private static FakeProcess.Received last(FakeProcess process) {
        return process.received.get(process.received.size() - 1);
    }

    private void assertProblem(RecordingSink sink, int status, String type) {
        assertEquals(status, sink.status, sink.body.toString());
        assertEquals(ApiResponse.PROBLEM_JSON, sink.contentType);
        JsonObject body = sink.json();
        assertEquals("\"" + type + "\"", json(body, "/type"));
        assertEquals(String.valueOf(status), json(body, "/status"));
        assertEquals(List.of(), spec.violationsInCommon("Problem", body));
    }
}
