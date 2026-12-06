package dev.clipsplatform.data.ingestconfig;

// 로그 유형 등록 통합 테스트(공유 PostgreSQL, DB clips_h9). H11 완료 기준:
//   만들기 → 초안 저장(revision 충돌 409) → 적용(오류 422) → 리비전 증가·스냅샷 log_types[]에 묶음
//   → 적용 보고로 applied / 실패 보고로 failed·앞 활성판으로 되돌림, 번호 대장이 버전 사이에 유지, 후보 연결

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.ingestconfig.mapping.LogSamples;
import dev.clipsplatform.data.ingestconfig.mapping.MappingDocument;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("postgres")
class LogTypesIT {

    private static final String ACTOR = "test";
    private static final String CANDIDATE = "0123456789abcdef0123456789abcdef";

    private DataSource dataSource;

    @BeforeEach
    void reset() throws Exception {
        dataSource = PostgresFixture.fresh();
    }

    private IngestConfig start() {
        return IngestConfig.start(dataSource, IngestConfig.Settings.defaults(), Clock.systemUTC());
    }

    /** kv 문서. {@code extra}를 주면 그 원본 필드를 unmapped로 하나 더 둔다(버전 사이 번호 유지 확인용). */
    static MappingDocument kv(String vendor, Optional<String> extra) throws Exception {
        String more = extra.map(name -> ",{\"from\":[\"" + name + "\"],\"disposition\":\"unmapped\",\"transform\":\"copy\"}")
                .orElse("");
        String json = """
                {"ocsf_version":"1.10.0","format":"kv","format_options":{"envelope":"auto"},
                 "identification":{"conditions":[{"kind":"listener","field":null,"value":"udp:514"}],"priority":100},
                 "source":{"vendor_name":"%s","product_name":"Gateway","log_name":null,"event_code_from":null},
                 "event_class":{"class_uid":4001,"activity":{"mode":"const","activity_id":6,"from":null,"values":null}},
                 "fields":[
                  {"from":["time"],"disposition":"promote","target_path":"time","flat_name":"event_time","transform":"time","time_format":"epoch_s"},
                  {"from":["src"],"disposition":"promote","target_path":"src_endpoint.ip","flat_name":"src_ip","transform":"copy"},
                  {"from":["act"],"disposition":"promote","target_path":"action","flat_name":"action","transform":"dict","dict_values":{"ACCEPT":"allow"}},
                  {"from":["zone"],"disposition":"unmapped","transform":"copy"}%s],
                 "unlisted_fields":"unmapped"}
                """.formatted(vendor, more);
        return MappingDocument.read(Json.parse(json), "/mapping");
    }

    private static List<LogSamples.Sample> samples() throws Exception {
        return LogSamples.read(Optional.of(Json.parse("""
                [{"id":"s1","candidate_id":null,"received_at":"2026-12-07T00:00:00Z","sender_ip":"192.0.2.10",
                  "listener":{"protocol":"udp","port":514},"raw":"time=1733650061 src=192.0.2.10 act=ACCEPT zone=dmz",
                  "raw_truncated":false,"size_bytes":48}]
                """)), "/samples", 0, 20);
    }

    private static ApplyReports.IngestState report(long applied, long attempted, boolean failed) {
        return new ApplyReports.IngestState(new ApplyReports.Key("ingest", Optional.of("go")), "unknown",
                Optional.of(new ApplyReports.Observation(applied, Optional.of("server"), Optional.of(attempted),
                        Optional.of(failed), failed ? Optional.of("compile_failed: 시험") : Optional.empty(), Map.of(),
                        Instant.now())), Optional.empty());
    }

    private static String text(JsonObject o, String... path) {
        Json current = o;
        for (String p : path) {
            current = ((JsonObject) current).find(p).orElseThrow(() -> new AssertionError("없음: " + p));
        }
        return current instanceof JsonString s ? s.value() : current.toJson();
    }

    private static JsonObject snapshot(IngestConfig config) throws Exception {
        return (JsonObject) Json.parse(config.snapshots().latest(RevisionSignal.UNKNOWN, Optional.empty()).body());
    }

    @Test
    void draftActivateAppliedAndLedgerStableAcrossVersions() throws Exception {
        try (IngestConfig config = start()) {
            LogTypes logTypes = config.logTypes();
            JsonObject created = logTypes.create("Example Gateway", Optional.of(CANDIDATE),
                    kv("확인 필요", Optional.empty()), samples(), Optional.of("첫 초안"), ACTOR);
            String id = text(created, "log_type", "id");
            assertEquals("custom-example-gateway", id);
            assertEquals("1", text(created, "log_type", "draft_version"));
            assertEquals("null", text(created, "active"));
            assertTrue(config.candidateLinks().containsKey(CANDIDATE), "후보가 drafting으로 이어진다");
            assertFalse(config.candidateLinks().get(CANDIDATE).registered());
            assertEquals(ConfigRejection.Kind.CONFLICT, assertThrows(ConfigRejection.class, () -> logTypes.create(
                    "또", Optional.of(CANDIDATE), kv("Example", Optional.empty()), List.of(), Optional.empty(), ACTOR))
                    .kind(), "한 후보에 로그 유형 하나");

            long before = config.serverRevision();
            ConfigRejection invalid = assertThrows(ConfigRejection.class,
                    () -> logTypes.activate(id, 1, Optional.empty(), ACTOR));
            assertEquals(ConfigRejection.Kind.MAPPING_INVALID, invalid.kind(), "벤더가 '확인 필요'면 적용하지 못한다");
            assertEquals(Optional.of("/source/vendor_name"), invalid.items().get(0).pointer());
            assertEquals(before, config.serverRevision(), "거절한 적용은 리비전을 올리지 않는다");

            assertEquals(ConfigRejection.Kind.CONFLICT, assertThrows(ConfigRejection.class,
                    () -> logTypes.saveDraft(id, Optional.of(9), Optional.empty(), kv("Example", Optional.empty()),
                            List.of(), Optional.empty(), ACTOR)).kind(), "다른 관리자가 먼저 고쳤다");
            JsonObject saved = logTypes.saveDraft(id, Optional.of(1), Optional.empty(), kv("Example", Optional.empty()),
                    samples(), Optional.empty(), ACTOR);
            assertEquals("2", text(saved, "revision"));
            assertFalse(text(saved, "issues").contains("\"error\""), "고친 초안에는 error가 없다");

            JsonObject activation = logTypes.activate(id, 1, Optional.of("적용"), ACTOR);
            assertEquals("pending", text(activation, "status"));
            assertEquals("activate", text(activation, "kind"));
            long revision = config.serverRevision();
            assertEquals(before + 1, revision, "적용은 리비전을 1 올린다");

            JsonArray bundles = (JsonArray) snapshot(config).find("log_types").orElseThrow();
            assertEquals(1, bundles.size(), "활성판이 스냅샷 log_types[]에 실린다");
            JsonObject bundle = (JsonObject) bundles.get(0);
            assertEquals(id, text(bundle, "log_type_id"));
            assertEquals(id + "@v1", text(bundle, "name"));
            Map<String, Long> firstIds = fieldIds(bundle);
            assertTrue(config.candidateLinks().get(CANDIDATE).registered(), "적용하면 후보가 registered다");
            assertEquals(revision, config.candidateLinks().get(CANDIDATE).activationRevision().getAsLong());

            logTypes.settle(List.of(report(revision - 1, revision - 1, false)), ACTOR);
            assertEquals("pending", firstStatus(logTypes, id), "ingest가 아직 그 리비전 아래면 pending");
            logTypes.settle(List.of(report(revision, revision, false)), ACTOR);
            assertEquals("applied", firstStatus(logTypes, id));

            // 버전 2: 칸 하나를 더한다. 있던 칸의 번호는 그대로, 새 칸만 새 번호다.
            logTypes.saveDraft(id, Optional.empty(), Optional.empty(), kv("Example", Optional.of("note")), List.of(),
                    Optional.empty(), ACTOR);
            logTypes.activate(id, 2, Optional.empty(), ACTOR);
            JsonObject second = (JsonObject) ((JsonArray) snapshot(config).find("log_types").orElseThrow()).get(0);
            Map<String, Long> secondIds = fieldIds(second);
            firstIds.forEach((key, value) -> assertEquals(value, secondIds.get(key), "칸 번호는 버전 사이에 같다: " + key));
            assertEquals(firstIds.size() + 2, secondIds.size(), "새 칸 하나에 번호 둘(원래 이름·raw)");
            assertEquals(moduleId(bundle), moduleId(second), "module_id도 같다");
            assertEquals("inactive", versionState(logTypes, id, 1));
            assertEquals(ConfigRejection.Kind.CONFLICT, assertThrows(ConfigRejection.class,
                    () -> logTypes.activate(id, 1, Optional.empty(), ACTOR)).kind(), "진행 중인 적용이 있다");
        }
    }

    @Test
    void failedApplyRollsBackToPreviousActiveVersion() throws Exception {
        try (IngestConfig config = start()) {
            LogTypes logTypes = config.logTypes();
            String id = text(logTypes.create("롤백", Optional.empty(), kv("Example", Optional.empty()), List.of(),
                    Optional.empty(), ACTOR), "log_type", "id");
            logTypes.activate(id, 1, Optional.empty(), ACTOR);
            long first = config.serverRevision();
            logTypes.settle(List.of(report(first, first, false)), ACTOR);
            logTypes.saveDraft(id, Optional.empty(), Optional.empty(), kv("Example", Optional.of("note")), List.of(),
                    Optional.empty(), ACTOR);
            logTypes.activate(id, 2, Optional.empty(), ACTOR);
            long second = config.serverRevision();
            assertEquals("2", text((JsonObject) ((JsonArray) snapshot(config).find("log_types").orElseThrow()).get(0),
                    "version"));

            // ingest가 버전 2의 리비전을 시도했다가 컴파일에 실패하고 앞 리비전으로 돈다.
            logTypes.settle(List.of(report(first, second, true)), ACTOR);
            JsonObject latest = (JsonObject) ((JsonArray) logTypes.activations(id).orElseThrow().find("activations")
                    .orElseThrow()).get(0);
            assertEquals("failed", text(latest, "status"));
            assertTrue(text(latest, "detail").contains("compile_failed"), "실패 이유를 남긴다");
            assertEquals("active", versionState(logTypes, id, 1), "앞 활성판으로 되돌린다");
            assertEquals("inactive", versionState(logTypes, id, 2));
            assertTrue(config.serverRevision() > second, "되돌림은 새 리비전이다 — ingest가 고친 스냅샷을 받는다");
            assertEquals("1", text((JsonObject) ((JsonArray) snapshot(config).find("log_types").orElseThrow()).get(0),
                    "version"));
        }
    }

    @Test
    void builtinsAreListedAndReadOnly() throws Exception {
        try (IngestConfig config = start()) {
            LogTypes logTypes = config.logTypes();
            List<String> builtins = logTypes.list(Optional.of("builtin"), Optional.empty()).stream()
                    .map(t -> text(t, "id")).collect(Collectors.toList());
            assertTrue(builtins.contains("xtg-syslog-csv-v1"), "장비의 log_type_id(파서 id)와 같은 단위: " + builtins);
            assertEquals("4001", text(logTypes.detail("xtg-syslog-csv-v1").orElseThrow(), "log_type", "class_uid"));
            assertEquals(ConfigRejection.Kind.CONFLICT, assertThrows(ConfigRejection.class,
                    () -> logTypes.discardDraft("xtg-syslog-csv-v1")).kind());
            assertTrue(logTypes.detail("no-such").isEmpty());
            assertEquals(ConfigRejection.Kind.NOT_FOUND, assertThrows(ConfigRejection.class,
                    () -> logTypes.activate("no-such", 1, Optional.empty(), ACTOR)).kind());
        }
    }

    private static Map<String, Long> fieldIds(JsonObject bundle) {
        return ((JsonArray) ((JsonObject) bundle.find("field_ids").orElseThrow()).find("entries").orElseThrow())
                .items().stream().map(JsonObject.class::cast).collect(Collectors.toMap(e -> text(e, "key"),
                        e -> ((JsonNumber) e.find("field_id").orElseThrow()).longValue()));
    }

    private static long moduleId(JsonObject bundle) {
        JsonObject module = (JsonObject) ((JsonArray) ((JsonObject) bundle.find("module_ids").orElseThrow())
                .find("modules").orElseThrow()).get(0);
        return ((JsonNumber) module.find("module_id").orElseThrow()).longValue();
    }

    private static String firstStatus(LogTypes logTypes, String id) {
        return text((JsonObject) ((JsonArray) logTypes.activations(id).orElseThrow().find("activations").orElseThrow())
                .get(0), "status");
    }

    private static String versionState(LogTypes logTypes, String id, int version) {
        return text(logTypes.version(id, version).orElseThrow(), "state");
    }
}
