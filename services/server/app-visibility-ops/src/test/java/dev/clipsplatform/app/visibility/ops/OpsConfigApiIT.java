package dev.clipsplatform.app.visibility.ops;

// 수신 설정 HTTP 경로의 통합 테스트(공유 PostgreSQL, DB clips_h9). 응답은 spec/openapi 원본 스키마와 대조한다.
// H9 완료 기준: 테스트 로그 상한을 넘는 요청 400·다른 리스너 지정 불가, 잘못된 IP/CIDR/시간대 거절, 토큰 원문이 조회 응답에 없음.
// ingest는 가짜 프로세스(/internal/metrics)다. 네트워크는 루프백만 쓴다(AGENTS.md §6).

import static dev.clipsplatform.app.visibility.ops.OpsFixture.assertConforms;
import static dev.clipsplatform.app.visibility.ops.OpsFixture.json;
import static dev.clipsplatform.app.visibility.ops.OpsFixture.target;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.app.visibility.search.ApiRequest;
import dev.clipsplatform.data.ingestconfig.IngestConfig;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("postgres")
class OpsConfigApiIT {

    private final OpenApiSchema spec = new OpenApiSchema();
    private IngestConfig config;
    private FakeProcess ingest;
    private OpsApi api;

    @BeforeEach
    void start() throws Exception {
        config = IngestConfig.start(PostgresFixture.fresh(), IngestConfig.Settings.defaults(), Clock.systemUTC());
        ingest = FakeProcess.metrics(metrics(List.of(), List.of(), List.of(), 0));
        api = OpsApi.manual(OpsFixture.settings(List.of(target("ingest", "go", ingest.baseUrl())),
                Duration.ofMillis(800), false, Optional.empty()), OpsFixture.self(), Clock.systemUTC(),
                new OpsApi.ConfigWiring(config, Optional.empty(), Duration.ofSeconds(300), List::of));
    }

    @AfterEach
    void stop() {
        api.close();
        ingest.close();
        config.close();
    }

    /**
     * 가짜 ingest 지표. 큰 표(by_device·unregistered·candidates)와 적용 상태(config)를 함께 담는다 — 가짜는 include를 보지 않는다.
     */
    private static String metrics(List<String> listenerRows, List<String> deviceRows, List<String> unregisteredRows,
            long appliedRevision) {
        String config = appliedRevision > 0
                ? ",\"config\":{\"applied_revision\":" + appliedRevision + ",\"source\":\"server\","
                        + "\"last_attempted_revision\":" + appliedRevision + ",\"last_result\":\"applied\"}" : "";
        return "{\"process\":\"ingest\",\"instance\":\"go\",\"collected_at\":\"" + Instant.now()
                + "\",\"window_seconds\":1" + config + ",\"ingest\":{\"listeners\":[" + String.join(",", listenerRows)
                + "],\"by_device\":[" + String.join(",", deviceRows) + "],\"unregistered\":{\"tracked\":"
                + unregisteredRows.size() + ",\"limit\":65536,\"evicted_total\":0,\"sources\":["
                + String.join(",", unregisteredRows) + "]},\"candidates\":{\"tracked\":1,\"limit\":1000,"
                + "\"evicted_total\":0,\"items\":[{\"candidate_id\":\"0123456789abcdef0123456789abcdef\","
                + "\"device_id\":1,\"log_type_id\":\"\",\"module_value\":\"9999\",\"listener_id\":\"udp-5514\","
                + "\"events_total\":3,\"first_seen\":\"" + Instant.now().minusSeconds(60) + "\",\"last_seen\":\""
                + Instant.now() + "\",\"quarantined_lines\":3,\"quarantined_bytes\":300,\"format\":\"kv\","
                + "\"format_confidence\":0.8,\"signature\":\"act,dst,src\",\"senders\":[{\"ip\":\"192.0.2.10\","
                + "\"events_total\":2},{\"ip\":\"192.0.2.11\",\"events_total\":1}],\"sender_count\":2}]}}}";
    }

    private static String listening(String id, int port) {
        return "{\"id\":\"" + id + "\",\"protocol\":\"udp\",\"port\":" + port + ",\"received_events_total\":5}";
    }

    private RecordingSink call(String method, String path, String body) throws Exception {
        return call(method, path, Map.of(), body);
    }

    private RecordingSink call(String method, String path, Map<String, List<String>> query, String body)
            throws Exception {
        RecordingSink sink = new RecordingSink();
        api.handle(new ApiRequest(method, path, query, Map.of("X-Request-Id", "it"), body), sink);
        return sink;
    }

    private static void assertProblem(RecordingSink sink, int status, String type) {
        assertEquals(status, sink.status, sink.body::toString);
        assertEquals("\"" + type + "\"", json(sink.json(), "/type"), sink.body::toString);
    }

    @Test
    void listenersAreStoredAndMergedWithIngestState() throws Exception {
        RecordingSink created = call("POST", OpsApi.LISTENERS_PATH,
                "{\"protocol\":\"udp\",\"port\":5514,\"device_type\":\"NGFW\",\"format_version\":\"1\"}");
        assertEquals(201, created.status, created.body::toString);
        assertEquals(OpsApi.LISTENER_PREFIX + "udp-5514", created.headers.get("Location"));
        assertConforms(spec, "Listener", created.json());
        assertEquals("\"pending\"", json(created.json(), "/status"), "저장했지만 ingest가 아직 열지 않았다");
        assertFalse(created.body.toString().contains("device_type"), "S5: 리스너는 장비 유형을 갖지 않는다(옛 칸은 무시)");

        ingest.reply(FakeProcess.Reply.json(metrics(List.of(listening("udp-5514", 5514)), List.of(), List.of(), 0)));
        api.collectNow();
        RecordingSink list = call("GET", OpsApi.LISTENERS_PATH, "");
        assertConforms(spec, "ListenerListResponse", list.json());
        assertEquals("\"listening\"", json(list.json(), "/listeners/0/status"));
        assertEquals("5", json(list.json(), "/listeners/0/counters/received_events_total"));
        assertEquals("\"go\"", json(list.json(), "/listeners/0/instances/0/instance"));

        RecordingSink stopped = call("PUT", OpsApi.LISTENER_PREFIX + "udp-5514",
                "{\"protocol\":\"udp\",\"port\":5514,\"enabled\":false}");
        assertEquals(200, stopped.status);
        assertConforms(spec, "Listener", stopped.json());

        assertProblem(call("POST", OpsApi.LISTENERS_PATH, "{\"protocol\":\"udp\",\"port\":5514}"), 409,
                OpsProblems.LISTENER_PORT_IN_USE);
        assertProblem(call("POST", OpsApi.LISTENERS_PATH, "{\"protocol\":\"tls\",\"port\":6514}"), 422,
                OpsProblems.LISTENER_REJECTED);
        assertProblem(call("POST", OpsApi.LISTENERS_PATH, "{\"protocol\":\"udp\",\"port\":70000}"), 400,
                OpsProblems.BAD_REQUEST);
        assertProblem(call("PUT", OpsApi.LISTENER_PREFIX + "nope", "{\"protocol\":\"udp\",\"port\":1}"), 404,
                OpsProblems.NOT_FOUND);
        assertEquals(204, call("DELETE", OpsApi.LISTENER_PREFIX + "udp-5514", "").status);
        assertEquals(204, call("DELETE", OpsApi.LISTENER_PREFIX + "udp-5514", "").status, "멱등");
        assertProblem(call("GET", OpsApi.LISTENER_PREFIX + "udp-5514", ""), 404, OpsProblems.NOT_FOUND);
    }

    @Test
    void testLogsAreBoundedAndGoOnlyToThatListener() throws Exception {
        try (DatagramSocket receiver = new DatagramSocket(0, InetAddress.getLoopbackAddress())) {
            receiver.setSoTimeout(5_000);
            int port = receiver.getLocalPort();
            assertEquals(201, call("POST", OpsApi.LISTENERS_PATH,
                    "{\"protocol\":\"udp\",\"bind\":\"127.0.0.1\",\"port\":" + port + "}").status);
            assertEquals(201, call("POST", OpsApi.LISTENERS_PATH, "{\"protocol\":\"http\",\"port\":18080}").status);
            String udp = "udp-" + port;
            String path = OpsApi.LISTENER_PREFIX + udp + OpsApi.TEST_LOGS_SUFFIX;

            assertProblem(call("POST", path, "{}"), 422, OpsProblems.TEST_LOGS_REJECTED);

            ingest.reply(FakeProcess.Reply.json(metrics(List.of(listening(udp, port)), List.of(), List.of(), 0)));
            api.collectNow();
            for (String over : List.of("{\"count\":1001}", "{\"count\":0}", "{\"eps\":101}", "{\"eps\":0}",
                    "{\"count\":\"10\"}")) {
                assertProblem(call("POST", path, over), 400, OpsProblems.BAD_REQUEST);
            }
            // 보낼 곳은 요청으로 정하지 않는다: 주소·포트·다른 리스너를 적으면 명세에 없는 칸이라 400이다.
            for (String redirect : List.of("{\"host\":\"192.0.2.1\"}", "{\"port\":514}",
                    "{\"listener_id\":\"http-18080\"}")) {
                assertProblem(call("POST", path, redirect), 400, OpsProblems.BAD_REQUEST);
            }
            assertProblem(call("POST", OpsApi.LISTENER_PREFIX + "http-18080" + OpsApi.TEST_LOGS_SUFFIX, "{}"), 422,
                    OpsProblems.TEST_LOGS_REJECTED);
            assertProblem(call("POST", OpsApi.LISTENER_PREFIX + "udp-1" + OpsApi.TEST_LOGS_SUFFIX, "{}"), 404,
                    OpsProblems.NOT_FOUND);
            assertProblem(call("POST", path, "{\"device_type_code\":999}"), 422, OpsProblems.TEST_LOGS_REJECTED);

            RecordingSink accepted = call("POST", path, "{\"count\":3,\"eps\":100,\"device_type_code\":1}");
            assertEquals(202, accepted.status, accepted.body::toString);
            assertConforms(spec, "TestLogsAccepted", accepted.json());
            List<String> lines = new ArrayList<>();
            byte[] buffer = new byte[2048];
            for (int i = 0; i < 3; i++) {
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                receiver.receive(packet);
                lines.add(new String(packet.getData(), 0, packet.getLength(), StandardCharsets.UTF_8));
            }
            assertTrue(lines.get(0).startsWith("<134>1 "), lines.get(0));
            assertTrue(lines.get(2).endsWith("test log 3/3 device_type=NGFW"), lines.get(2));
        }
    }

    @Test
    void devicesValidateAndNeverShowTokenAfterIssue() throws Exception {
        String body = "{\"name\":\"본사 FW-1\",\"device_type_code\":1,\"match\":{\"source_ips\":[\"10.9.0.1\"]},"
                + "\"timezone\":\"Asia/Seoul\"}";
        RecordingSink created = call("POST", "/api/v1/devices", body);
        assertEquals(201, created.status, created.body::toString);
        assertConforms(spec, OpenApiSchema.DEVICE_REGISTRY, "Device", created.json());
        String id = json(created.json(), "/id");
        assertEquals("/api/v1/devices/" + id, created.headers.get("Location"));
        assertEquals("\"xtg-syslog-csv-v1\"", json(created.json(), "/effective_log_type_id"));

        RecordingSink badIp = call("POST", "/api/v1/devices", "{\"name\":\"x\",\"device_type_code\":1,"
                + "\"match\":{\"source_ips\":[\"10.0.0.0/24\"],\"allowed_sources\":[\"10.0.0.1/40\"]}}");
        assertProblem(badIp, 400, OpsProblems.BAD_REQUEST);
        assertEquals("\"/match/source_ips/0\"", json(badIp.json(), "/errors/0/pointer"));
        assertEquals("\"/match/allowed_sources/0\"", json(badIp.json(), "/errors/1/pointer"));
        assertProblem(call("POST", "/api/v1/devices", "{\"name\":\"x\",\"device_type_code\":1,\"timezone\":\"Asia\\nSeoul\"}"),
                400, OpsProblems.BAD_REQUEST);
        RecordingSink unknownZone = call("POST", "/api/v1/devices",
                "{\"name\":\"x\",\"device_type_code\":1,\"timezone\":\"Mars/Olympus\"}");
        assertProblem(unknownZone, 422, OpsProblems.DEVICE_UNKNOWN_REFERENCE);
        assertEquals("\"timezone\"", json(unknownZone.json(), "/errors/0/field"));
        RecordingSink taken = call("POST", "/api/v1/devices",
                "{\"name\":\"FW-2\",\"device_type_code\":1,\"match\":{\"source_ips\":[\"10.9.0.1\"]}}");
        assertProblem(taken, 409, OpsProblems.DEVICE_KEY_CONFLICT);
        assertEquals(id, json(taken.json(), "/errors/0/reason").replace("\"", ""));
        assertProblem(call("POST", "/api/v1/devices", "{\"name\":\"x\",\"device_type_code\":1,\"extra\":1}"), 400,
                OpsProblems.BAD_REQUEST);

        RecordingSink issued = call("POST", "/api/v1/devices/" + id + "/tokens", "{\"label\":\"교체\"}");
        assertEquals(201, issued.status, issued.body::toString);
        assertEquals("no-store", issued.headers.get("Cache-Control"));
        assertConforms(spec, OpenApiSchema.DEVICE_REGISTRY, "IssuedDeviceToken", issued.json());
        String token = json(issued.json(), "/token").replace("\"", "");
        RecordingSink read = call("GET", "/api/v1/devices/" + id, "");
        assertConforms(spec, OpenApiSchema.DEVICE_REGISTRY, "Device", read.json());
        assertFalse(read.body.toString().contains(token), "조회 응답에 토큰 원문이 없다");
        RecordingSink list = call("GET", "/api/v1/devices", "");
        assertConforms(spec, OpenApiSchema.DEVICE_REGISTRY, "DeviceListResponse", list.json());
        assertFalse(list.body.toString().contains(token), "목록 응답에 토큰 원문이 없다");
        String tokenId = json(issued.json(), "/id").replace("\"", "");
        assertEquals(204, call("DELETE", "/api/v1/devices/" + id + "/tokens/" + tokenId, "").status);

        assertEquals(204, call("DELETE", "/api/v1/devices/" + id, "").status);
        RecordingSink deleted = call("GET", "/api/v1/devices/" + id, "");
        assertConforms(spec, OpenApiSchema.DEVICE_REGISTRY, "Device", deleted.json());
        assertFalse("null".equals(json(deleted.json(), "/deleted_at")), "삭제됨으로 남는다(IC-R19)");
        assertProblem(call("GET", "/api/v1/devices/abc", ""), 404, OpsProblems.NOT_FOUND);
    }

    @Test
    void statusUnregisteredCandidatesRevisionAndDeviceTypes() throws Exception {
        assertEquals(201, call("POST", OpsApi.LISTENERS_PATH, "{\"protocol\":\"udp\",\"port\":5514}").status);
        RecordingSink created = call("POST", "/api/v1/devices",
                "{\"name\":\"FW\",\"device_type_code\":1,\"match\":{\"source_ips\":[\"10.9.0.1\"]}}");
        String id = json(created.json(), "/id");
        // H37: 다른 유형의 장비 하나(아래 device_type_code 거르기). 리비전을 읽기 전에 만든다.
        RecordingSink ips = call("POST", "/api/v1/devices",
                "{\"name\":\"IPS\",\"device_type_code\":5,\"match\":{\"source_ips\":[\"10.9.0.2\"]}}");
        assertEquals(201, ips.status, ips.body::toString);
        String ipsId = json(ips.json(), "/id");
        long revision = config.serverRevision();
        ingest.reply(FakeProcess.Reply.json(metrics(List.of(listening("udp-5514", 5514)),
                List.of("{\"device_id\":" + id + ",\"events_total\":10,\"eps\":2.5,\"last_received_at\":\""
                        + Instant.now() + "\"}"),
                List.of("{\"source_ip\":\"198.51.100.7\",\"hostname\":\"edge\",\"listener_id\":\"udp-5514\","
                        + "\"events_total\":4,\"first_seen\":\"" + Instant.now().minusSeconds(30) + "\",\"last_seen\":\""
                        + Instant.now() + "\"}", "{\"source_ip\":\"10.9.0.1\",\"events_total\":1,\"first_seen\":\""
                        + Instant.now() + "\",\"last_seen\":\"" + Instant.now() + "\"}"), revision)));
        api.collectNow();
        api.collectTablesNow();

        RecordingSink status = call("GET", "/api/v1/devices/status", "");
        assertConforms(spec, OpenApiSchema.DEVICE_REGISTRY, "DeviceStatusListResponse", status.json());
        assertEquals("\"receiving\"", json(status.json(), "/devices/0/state"));
        assertEquals("false", json(status.json(), "/history_available"));

        // H37: 방화벽 보기는 방화벽 장비만 묻는다 — IPS 장비의 끊김이 보이지 않는다.
        RecordingSink firewallOnly = call("GET", "/api/v1/devices/status",
                Map.of("device_type_code", List.of("1")), "");
        assertConforms(spec, OpenApiSchema.DEVICE_REGISTRY, "DeviceStatusListResponse", firewallOnly.json());
        assertEquals(id, json(firewallOnly.json(), "/devices/0/device_id"));
        assertEquals(1, ((JsonArray) OpsFixture.at(firewallOnly.json(), "/devices")).size(), "IPS 장비는 담지 않는다");
        RecordingSink ipsOnly = call("GET", "/api/v1/devices/status", Map.of("device_type_code", List.of("5")), "");
        assertEquals(ipsId, json(ipsOnly.json(), "/devices/0/device_id"));
        assertEquals(1, ((JsonArray) OpsFixture.at(ipsOnly.json(), "/devices")).size());
        RecordingSink both = call("GET", "/api/v1/devices/status", Map.of("device_type_code", List.of("1", "5")), "");
        assertEquals(ipsId, json(both.json(), "/devices/1/device_id"));
        assertProblem(call("GET", "/api/v1/devices/status", Map.of("device_type_code", List.of("0")), ""), 400,
                OpsProblems.BAD_REQUEST);

        RecordingSink unregistered = call("GET", "/api/v1/devices/unregistered", "");
        assertConforms(spec, OpenApiSchema.DEVICE_REGISTRY, "UnregisteredListResponse", unregistered.json());
        assertEquals("1", json(unregistered.json(), "/counters/total"), "등록된 출발지(10.9.0.1)는 뺀다");
        assertEquals("\"198.51.100.7\"", json(unregistered.json(), "/sources/0/source_ip"));

        RecordingSink candidates = call("GET", "/api/v1/ingest/candidates", "");
        assertConforms(spec, OpenApiSchema.LOG_ONBOARDING, "CandidateListResponse", candidates.json());
        assertEquals("\"new\"", json(candidates.json(), "/candidates/0/status"));
        assertEquals("null", json(candidates.json(), "/candidates/0/rejected_by_log_type_id"),
                "로그 유형이 없는 장비의 줄도 후보다(lead 결정 3)");
        assertProblem(call("POST", "/api/v1/ingest/candidates/0123456789abcdef0123456789abcdef/reprocess", ""), 409,
                OpsProblems.REPROCESS_NOT_READY);

        RecordingSink revisionStatus = call("GET", ConfigApis.CONFIG_REVISION_PATH, "");
        assertConforms(spec, OpenApiSchema.INGEST_CONFIG, "ConfigRevisionStatus", revisionStatus.json());
        assertEquals("\"in_sync\"", json(revisionStatus.json(), "/ingests/0/state"));

        RecordingSink pipeline = call("GET", OpsApi.PIPELINE_PATH, "");
        assertConforms(spec, "PipelineSnapshot", pipeline.json());
        assertEquals(Long.toString(revision), json(pipeline.json(), "/config/server_revision"));

        RecordingSink types = call("GET", "/api/v1/device-types", "");
        assertConforms(spec, OpenApiSchema.DEVICE_REGISTRY, "DeviceTypeListResponse", types.json());
        RecordingSink custom = call("POST", "/api/v1/device-types", "{\"name\":\"waf\",\"display_name\":\"웹 방화벽\"}");
        assertEquals(201, custom.status, custom.body::toString);
        assertConforms(spec, OpenApiSchema.DEVICE_REGISTRY, "DeviceType", custom.json());
        assertProblem(call("DELETE", "/api/v1/device-types/1", ""), 409, OpsProblems.DEVICE_TYPE_BUILTIN);
        assertEquals("1000", json(custom.json(), "/code"));
    }

    private static final String CANDIDATE = "0123456789abcdef0123456789abcdef";

    /** 가짜 ingest 격리 조회: 부를 때마다 지금 시각의 줄 하나(실시간 스트림이 새 줄로 본다). */
    private static FakeProcess.Reply quarantinePage() {
        return FakeProcess.Reply.json("{\"candidate_id\":\"" + CANDIDATE + "\",\"entries\":[{\"received_at\":\""
                + Instant.now() + "\",\"device_id\":1,\"raw\":\"<134>Dec  7 10:00:00 gw a=1 b=2 c=3\","
                + "\"raw_truncated\":false,\"size_bytes\":36,\"listener_id\":\"udp-5514\",\"source_ip\":\"192.0.2.10\"}],"
                + "\"page\":{\"next_cursor\":null,\"has_more\":false},\"summary\":{\"lines\":1,\"bytes\":36,"
                + "\"retention_seconds\":604800},\"reprocess\":{\"state\":\"none\"}}");
    }

    /**
     * H13: 후보의 형식·서명·송신지(ingest 후보 카운터에서), 격리 줄의 listener(server가 채운다), 실시간 원본 스트림(SSE)이
     * spec 모양으로 나온다.
     */
    @Test
    void candidateFieldsQuarantineListenerAndUnmatchedStream() throws Exception {
        assertEquals(201, call("POST", OpsApi.LISTENERS_PATH, "{\"protocol\":\"udp\",\"port\":5514}").status);
        ingest.route("/internal/quarantine", (method, path) -> quarantinePage());
        api.collectTablesNow();

        RecordingSink list = call("GET", CandidateEndpoints.PREFIX, "");
        assertEquals(200, list.status, list.body::toString);
        assertConforms(spec, OpenApiSchema.LOG_ONBOARDING, "CandidateListResponse", list.json());
        assertEquals("\"kv\"", json(list.json(), "/candidates/0/format"));
        assertEquals("\"act,dst,src\"", json(list.json(), "/candidates/0/signature"));
        assertEquals("[\"192.0.2.10\",\"192.0.2.11\"]", json(list.json(), "/candidates/0/senders"));
        assertEquals("2", json(list.json(), "/candidates/0/sender_count"));
        assertEquals("[]", json(call("GET", CandidateEndpoints.PREFIX, Map.of("format", List.of("cef")), "").json(),
                "/candidates"), "format 거르기는 ingest가 정한 형식으로 한다");

        RecordingSink page = call("GET", CandidateEndpoints.PREFIX + "/" + CANDIDATE + "/quarantine", "");
        assertEquals(200, page.status, page.body::toString);
        assertConforms(spec, OpenApiSchema.INGEST_CONFIG, "QuarantinePage", page.json());
        assertEquals("{\"protocol\":\"udp\",\"port\":5514}", json(page.json(), "/entries/0/listener"));

        assertEquals(400, call("GET", UnmatchedStream.PATH, Map.of("candidate_id", List.of("../x")), "").status);
        RecordingSink stream = new RecordingSink();
        Thread reader = Thread.ofVirtual().start(() -> {
            try {
                api.handle(new ApiRequest("GET", UnmatchedStream.PATH, Map.of("candidate_id", List.of(CANDIDATE)),
                        Map.of("X-Request-Id", "it"), ""), stream);
            } catch (java.io.IOException e) {
                // 닫을 때 끊긴다.
            }
        });
        String frame = null;
        for (int i = 0; i < 50 && frame == null; i++) {
            api.tickUnmatchedNow(); // 수동 모드: 1초 주기 대신 직접 한 번. 연결이 열리기 전의 묶음은 받지 않는다
            frame = stream.flushed.poll(200, java.util.concurrent.TimeUnit.MILLISECONDS);
        }
        assertTrue(frame != null && frame.startsWith("event: unmatched\nid: "), "1초 묶음이 와야 한다: " + frame);
        assertEquals("text/event-stream", stream.contentType);
        String data = frame.substring(frame.indexOf("data: ") + 6).trim();
        Json batch = Json.parse(data);
        assertConforms(spec, OpenApiSchema.LOG_ONBOARDING, "UnmatchedBatch", batch);
        assertEquals("\"" + CANDIDATE + "\"", json(batch, "/events/0/candidate_id"));
        assertEquals("\"192.0.2.10\"", json(batch, "/events/0/sender_ip"));
        api.close();
        reader.join(Duration.ofSeconds(5));
        assertFalse(reader.isAlive(), "닫으면 스트림이 끝난다");
    }

    /**
     * H40(S33 계약): 장비·장비 유형의 로그 유형 목록 칸, 장비 유형 목록 PUT, 장비별 파싱 실패 합치기, 후보의 device_id 거르기, attach 모양.
     * 응답은 spec 스키마로 대조한다(닫힌 객체 — 모르는 칸이 있으면 어긋난다).
     */
    @Test
    void logTypeListsOverHttp() throws Exception {
        RecordingSink created = call("POST", "/api/v1/devices",
                "{\"name\":\"FW-L\",\"device_type_code\":1,\"match\":{\"source_ips\":[\"10.40.0.1\"]}}");
        assertEquals(201, created.status, created.body::toString);
        assertConforms(spec, OpenApiSchema.DEVICE_REGISTRY, "Device", created.json());
        assertEquals("\"xtg-syslog-csv-v1\"", json(created.json(), "/effective_log_types/0/log_type_id"));
        assertEquals("true", json(created.json(), "/use_device_type_log_types"));
        String id = json(created.json(), "/id");
        assertProblem(call("POST", "/api/v1/devices", "{\"name\":\"FW-X\",\"device_type_code\":1,\"log_type_id\":null,"
                + "\"log_type_ids\":[],\"match\":{\"source_ips\":[\"10.40.0.2\"]}}"), 400, OpsProblems.BAD_REQUEST);
        assertProblem(call("PUT", "/api/v1/devices/" + id, "{\"name\":\"FW-L\",\"device_type_code\":1,"
                + "\"log_type_ids\":[\"no-such\"],\"match\":{\"source_ips\":[\"10.40.0.1\"]}}"), 422,
                OpsProblems.DEVICE_UNKNOWN_REFERENCE);

        RecordingSink type = call("GET", "/api/v1/device-types/1", "");
        assertConforms(spec, OpenApiSchema.DEVICE_REGISTRY, "DeviceType", type.json());
        assertEquals("\"content\"", json(type.json(), "/log_types/0/via"));
        RecordingSink put = call("PUT", "/api/v1/device-types/1/log-types", "{\"log_type_ids\":[]}");
        assertEquals(200, put.status, put.body::toString);
        assertConforms(spec, OpenApiSchema.DEVICE_REGISTRY, "DeviceType", put.json());
        assertProblem(call("PUT", "/api/v1/device-types/1/log-types", "{\"log_type_ids\":[\"xtg-syslog-csv-v1\"]}"),
                422, OpsProblems.DEVICE_UNKNOWN_REFERENCE);
        assertProblem(call("PUT", "/api/v1/device-types/1/log-types", "{}"), 400, OpsProblems.BAD_REQUEST);
        assertProblem(call("PUT", "/api/v1/device-types/4000000/log-types", "{\"log_type_ids\":[]}"), 404,
                OpsProblems.NOT_FOUND);

        // 붙일 곳의 모양: scope에 맞는 칸이 없으면 400(로그 유형을 찾기 전에 본다).
        assertProblem(call("POST", "/api/v1/ingest/log-types/x/activations",
                "{\"version\":1,\"attach\":{\"scope\":\"device_type\"}}"), 400, OpsProblems.BAD_REQUEST);
        assertProblem(call("POST", "/api/v1/ingest/log-types/x/activations",
                "{\"version\":1,\"attach\":{\"scope\":\"none\",\"device_id\":1}}"), 400, OpsProblems.BAD_REQUEST);

        // 장비별 파싱 실패(S33): ingest 둘이면 더한다 — 여기서는 하나. 옛 ingest처럼 칸이 없으면 생략한다.
        assertEquals(201, call("POST", OpsApi.LISTENERS_PATH, "{\"protocol\":\"udp\",\"port\":5514}").status);
        ingest.reply(FakeProcess.Reply.json(metrics(List.of(listening("udp-5514", 5514)),
                List.of("{\"device_id\":" + id + ",\"events_total\":10,\"eps\":1.0,\"last_received_at\":\""
                        + Instant.now() + "\",\"parse_failed_total\":4,\"parse_partial_total\":1}"), List.of(),
                config.serverRevision())));
        api.collectNow();
        api.collectTablesNow();
        RecordingSink status = call("GET", "/api/v1/devices/status", "");
        assertConforms(spec, OpenApiSchema.DEVICE_REGISTRY, "DeviceStatusListResponse", status.json());
        assertEquals("4", json(status.json(), "/devices/0/parse_failed_total"));
        assertEquals("1", json(status.json(), "/devices/0/parse_partial_total"));

        // 후보의 device_id 거르기(장비 패널 로그 확인). 가짜 후보는 장비 1의 것이다.
        RecordingSink mine = call("GET", "/api/v1/ingest/candidates", Map.of("device_id", List.of("1")), "");
        assertConforms(spec, OpenApiSchema.LOG_ONBOARDING, "CandidateListResponse", mine.json());
        assertEquals(1, ((JsonArray) OpsFixture.at(mine.json(), "/candidates")).size());
        RecordingSink others = call("GET", "/api/v1/ingest/candidates", Map.of("device_id", List.of("2")), "");
        assertEquals(0, ((JsonArray) OpsFixture.at(others.json(), "/candidates")).size());
        assertProblem(call("GET", "/api/v1/ingest/candidates", Map.of("device_id", List.of("0")), ""), 400,
                OpsProblems.BAD_REQUEST);
    }
}
