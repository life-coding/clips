package dev.clipsplatform.app.visibility.ops;

// 로그 유형 등록 HTTP 경로의 통합 테스트(공유 PostgreSQL, DB clips_h9, 작업 H11). 응답은 log-onboarding.yaml 원본 스키마와
// 대조한다. 끝에서 후보로 만든 로그 유형을 적용하면 격리분 재처리가 가짜 ingest의 /internal/quarantine/reprocess로 가는지 본다.

import static dev.clipsplatform.app.visibility.ops.OpsFixture.assertConforms;
import static dev.clipsplatform.app.visibility.ops.OpsFixture.json;
import static dev.clipsplatform.app.visibility.ops.OpsFixture.target;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.app.visibility.search.ApiRequest;
import dev.clipsplatform.data.ingestconfig.IngestConfig;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("postgres")
class OpsLogTypeApiIT {

    private static final String CANDIDATE = "0123456789abcdef0123456789abcdef";
    private static final String REPROCESS = "/internal/quarantine/reprocess";
    private static final String DOC = OpenApiSchema.LOG_ONBOARDING;

    private final OpenApiSchema spec = new OpenApiSchema();
    private IngestConfig config;
    private FakeProcess ingest;
    private OpsApi api;

    @BeforeEach
    void start() throws Exception {
        config = IngestConfig.start(PostgresFixture.fresh(), IngestConfig.Settings.defaults(), Clock.systemUTC());
        ingest = FakeProcess.metrics(metrics(0)).route(REPROCESS, (method, path) -> new FakeProcess.Reply(202,
                "application/json", "{\"state\":\"running\",\"revision\":0}", Duration.ZERO));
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

    /** 가짜 ingest 지표: 적용 상태(config)만. 적용 리비전을 바꿔 가며 applied를 본다. */
    private static String metrics(long applied) {
        String config = applied > 0 ? ",\"config\":{\"applied_revision\":" + applied + ",\"source\":\"server\","
                + "\"last_attempted_revision\":" + applied + ",\"last_result\":\"applied\"}" : "";
        return "{\"process\":\"ingest\",\"instance\":\"go\",\"collected_at\":\"" + Instant.now()
                + "\",\"window_seconds\":1" + config + "}";
    }

    // act 값은 공통 action 라벨(allow·deny) 그대로다. 장비 고유 값(ACCEPT·DROP)은 내장 사전 표가 있어야 바뀐다 — 제안은
    // A7 엔진 하나가 내고 장비 지식은 schema/ 콘텐츠에만 있다(작업 J44, ADR-0009).
    private static final String SAMPLES = """
            [{"id":"s1","candidate_id":"%1$s","received_at":"2026-12-07T00:00:00Z","sender_ip":"192.0.2.10",
              "listener":{"protocol":"udp","port":514},
              "raw":"<134>Dec  7 10:00:00 gw1 app: time=1733650061 src=192.0.2.10 dst=198.51.100.20 dpt=443 act=allow proto=tcp sent=10 rcvd=20",
              "raw_truncated":false,"size_bytes":120},
             {"id":"s2","candidate_id":"%1$s","received_at":"2026-12-07T00:00:01Z","sender_ip":"192.0.2.10",
              "listener":{"protocol":"udp","port":514},
              "raw":"<134>Dec  7 10:00:01 gw1 app: time=1733650062 src=192.0.2.11 dst=198.51.100.21 dpt=80 act=deny proto=udp sent=1 rcvd=0",
              "raw_truncated":false,"size_bytes":118}]
            """.formatted(CANDIDATE);

    private RecordingSink call(String method, String path, String body) throws Exception {
        RecordingSink sink = new RecordingSink();
        api.handle(new ApiRequest(method, path, Map.of(), Map.of("X-Request-Id", "it"), body), sink);
        return sink;
    }

    private static void assertProblem(RecordingSink sink, int status, String type) {
        assertEquals(status, sink.status, sink.body::toString);
        assertEquals("\"" + type + "\"", json(sink.json(), "/type"), sink.body::toString);
    }

    @Test
    void suggestPreviewCreateActivateAndReprocessReachesIngest() throws Exception {
        RecordingSink catalog = call("GET", LogTypeEndpoints.OCSF_CLASSES, "");
        assertEquals(200, catalog.status);
        assertConforms(spec, DOC, "OcsfCatalog", catalog.json());

        // 붙여넣은 샘플(작업 J44): 같은 줄을 글로 보내면 server가 줄·칸으로 나누고 같은 엔진으로 제안한다.
        RecordingSink pasted = call("POST", LogTypeEndpoints.SAMPLE_SUGGESTION, "{\"text\":\"src_ip,dst_ip,dst_port\\n"
                + "192.0.2.10,198.51.100.20,443\\n192.0.2.11,198.51.100.21,80\",\"listener\":{\"protocol\":\"udp\",\"port\":514}}");
        assertEquals(200, pasted.status, pasted.body::toString);
        assertConforms(spec, DOC, "PastedSuggestion", pasted.json());
        assertEquals("2", json(pasted.json(), "/split/lines_used"));
        assertEquals("\"src_endpoint.ip\"", json(pasted.json(), "/suggestion/field_suggestions/0/target_path"));
        assertProblem(call("POST", LogTypeEndpoints.SAMPLE_SUGGESTION, "{\"text\":\"a\"}"), 400, OpsProblems.BAD_REQUEST);
        // 글자 수(140,000)는 명세 안이지만 UTF-8로 280,000바이트라 256 KiB를 넘는다.
        assertProblem(call("POST", LogTypeEndpoints.SAMPLE_SUGGESTION, "{\"text\":\"" + "é".repeat(140_000)
                + "\",\"listener\":{\"protocol\":\"udp\",\"port\":514}}"), 413, OpsProblems.PAYLOAD_TOO_LARGE);

        RecordingSink suggestion = call("POST", LogTypeEndpoints.SUGGESTION,
                "{\"candidate_id\":\"" + CANDIDATE + "\",\"samples\":" + SAMPLES + "}");
        assertEquals(200, suggestion.status, suggestion.body::toString);
        assertConforms(spec, DOC, "MappingSuggestion", suggestion.json());
        assertEquals("\"kv\"", json(suggestion.json(), "/detected_format"));
        assertEquals("4001", json(suggestion.json(), "/mapping/event_class/class_uid"));

        // 제안은 벤더를 모른다("확인 필요"). 관리자가 채운 문서로 바꾼다.
        String mapping = OpsFixture.at(suggestion.json(), "/mapping").toJson()
                .replace("\"vendor_name\":\"확인 필요\"", "\"vendor_name\":\"Example\"")
                .replace("\"product_name\":\"확인 필요\"", "\"product_name\":\"Gateway\"");
        RecordingSink preview = call("POST", LogTypeEndpoints.PREVIEW,
                "{\"mapping\":" + mapping + ",\"samples\":" + SAMPLES + "}");
        assertEquals(200, preview.status, preview.body::toString);
        assertConforms(spec, DOC, "PreviewResponse", preview.json());
        assertEquals("2", json(preview.json(), "/summary/ok"), preview.body::toString);
        assertEquals("\"192.0.2.10\"", json(preview.json(), "/rows/0/output/src_ip"));
        assertEquals("\"allow\"", json(preview.json(), "/rows/0/output/action"));

        RecordingSink created = call("POST", LogTypeEndpoints.LOG_TYPES, "{\"display_name\":\"Example Gateway\","
                + "\"candidate_id\":\"" + CANDIDATE + "\",\"mapping\":" + mapping + ",\"samples\":" + SAMPLES + "}");
        assertEquals(201, created.status, created.body::toString);
        assertConforms(spec, DOC, "LogTypeDetail", created.json());
        String id = json(created.json(), "/log_type/id").replace("\"", "");
        String base = LogTypeEndpoints.LOG_TYPES + "/" + id;
        assertEquals(base, created.headers.get("Location"));

        RecordingSink list = call("GET", LogTypeEndpoints.LOG_TYPES, "");
        assertConforms(spec, DOC, "LogTypeListResponse", list.json());
        assertConforms(spec, DOC, "VersionListResponse", call("GET", base + "/versions", "").json());
        assertConforms(spec, DOC, "MappingVersion", call("GET", base + "/versions/1", "").json());
        assertProblem(call("PUT", base + "/draft", "{\"base_revision\":7,\"mapping\":" + mapping + ",\"samples\":[]}"),
                409, OpsProblems.CONFLICT);
        assertProblem(call("PUT", base + "/draft", "{\"mapping\":" + mapping + ",\"samples\":[]}"), 400,
                OpsProblems.BAD_REQUEST);

        String broken = mapping.replace("\"vendor_name\":\"Example\"", "\"vendor_name\":\"확인 필요\"");
        RecordingSink draft = call("PUT", base + "/draft", "{\"base_revision\":1,\"mapping\":" + broken
                + ",\"samples\":[]}");
        assertEquals(200, draft.status, draft.body::toString);
        assertConforms(spec, DOC, "MappingVersion", draft.json());
        RecordingSink invalid = call("POST", base + "/activations", "{\"version\":1}");
        assertProblem(invalid, 422, OpsProblems.MAPPING_INVALID);
        assertEquals("\"/source/vendor_name\"", json(invalid.json(), "/errors/0/pointer"));

        assertEquals(200, call("PUT", base + "/draft", "{\"base_revision\":2,\"mapping\":" + mapping
                + ",\"samples\":[]}").status);
        RecordingSink activated = call("POST", base + "/activations", "{\"version\":1,\"comment\":\"적용\"}");
        assertEquals(202, activated.status, activated.body::toString);
        assertConforms(spec, DOC, "Activation", activated.json());
        assertEquals("\"pending\"", json(activated.json(), "/status"));
        long revision = config.serverRevision();

        ingest.reply(FakeProcess.Reply.json(metrics(revision)));
        api.collectNow();
        RecordingSink activations = call("GET", base + "/activations", "");
        assertConforms(spec, DOC, "ActivationListResponse", activations.json());
        assertEquals("\"applied\"", json(activations.json(), "/activations/0/status"), "ingest가 그 리비전을 적용했다");

        RecordingSink reprocess = call("POST", CandidateEndpoints.PREFIX + "/" + CANDIDATE + "/reprocess", "");
        assertEquals(202, reprocess.status, reprocess.body::toString);
        assertConforms(spec, OpenApiSchema.INGEST_CONFIG, "ReprocessState", reprocess.json());
        FakeProcess.Received sent = ingest.received.stream().filter(r -> REPROCESS.equals(r.path())).findFirst()
                .orElseThrow(() -> new AssertionError("재처리가 ingest에 가지 않았다"));
        JsonObject command = (JsonObject) Json.parse(sent.body());
        assertEquals("\"" + CANDIDATE + "\"", command.find("candidate_id").orElseThrow().toJson());
        assertEquals(Long.toString(revision), command.find("min_revision").orElseThrow().toJson(),
                "그 활성화의 리비전 이상을 적용한 ingest만 재처리한다");
    }

    @Test
    void shapeAndSizeRejections() throws Exception {
        StringBuilder many = new StringBuilder("[");
        for (int i = 0; i < 21; i++) {
            many.append(i == 0 ? "" : ",").append("{\"id\":\"s").append(i).append("\",\"candidate_id\":null,")
                    .append("\"received_at\":\"2026-12-07T00:00:00Z\",\"sender_ip\":\"192.0.2.1\",")
                    .append("\"listener\":{\"protocol\":\"udp\",\"port\":514},\"raw\":\"a=1\",\"raw_truncated\":false,")
                    .append("\"size_bytes\":3}");
        }
        many.append(']');
        String mapping = "{\"ocsf_version\":\"1.10.0\",\"format\":\"kv\",\"identification\":{\"conditions\":"
                + "[{\"kind\":\"raw_prefix\",\"value\":\"a\"}],\"priority\":1},\"source\":{\"vendor_name\":\"V\","
                + "\"product_name\":\"P\",\"log_name\":null,\"event_code_from\":null},\"event_class\":{\"class_uid\":4001,"
                + "\"activity\":{\"mode\":\"const\",\"activity_id\":6}},\"fields\":[],\"unlisted_fields\":\"unmapped\"}";
        assertProblem(call("POST", LogTypeEndpoints.LOG_TYPES, "{\"display_name\":\"x\",\"candidate_id\":null,"
                + "\"mapping\":" + mapping + ",\"samples\":" + many + "}"), 413, OpsProblems.PAYLOAD_TOO_LARGE);
        RecordingSink badShape = call("POST", LogTypeEndpoints.LOG_TYPES, "{\"display_name\":\"x\",\"mapping\":"
                + mapping.replace("\"format\":\"kv\"", "\"format\":\"xml\"") + ",\"samples\":[]}");
        assertProblem(badShape, 400, OpsProblems.BAD_REQUEST);
        assertEquals("\"/mapping/format\"", json(badShape.json(), "/errors/0/pointer"));
        assertProblem(call("GET", LogTypeEndpoints.LOG_TYPES + "/no-such", ""), 404, OpsProblems.NOT_FOUND);
        assertProblem(call("PUT", LogTypeEndpoints.LOG_TYPES + "/xtg-syslog-csv-v1/draft",
                "{\"base_revision\":null,\"mapping\":" + mapping + ",\"samples\":[]}"), 409, OpsProblems.CONFLICT);
        RecordingSink builtins = new RecordingSink();
        api.handle(new ApiRequest("GET", LogTypeEndpoints.LOG_TYPES, Map.of("origin", List.of("builtin")), Map.of(), ""),
                builtins);
        assertConforms(spec, DOC, "LogTypeListResponse", builtins.json());
        assertTrue(builtins.body.toString().contains("xtg-syslog-csv-v1"), builtins.body::toString);
    }
}
