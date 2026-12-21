package dev.clipsplatform.data.alerting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNull;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.platform.audit.AuditLog;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * 실시간 룰 스냅샷 경로 GET /internal/alerting/rules/snapshot (작업 R1, realtime-alerting.md §2, alerting.yaml getRealtimeRuleSnapshot).
 * 공유 PostgreSQL의 clips_r1을 쓴다.
 */
@Tag("postgres")
class RealtimeRuleSnapshotIT {

    private static final String DB = "clips_r1";
    private static final String PATH = "/internal/alerting/rules/snapshot";
    /** 시험 장비 유형 코드(NGFW). 실제 코드표와 무관한 시험 값이다. */
    private static final long NGFW = 7;

    /** 시험 사용자 정의 장비 유형 코드(1000부터 — spec). 실제 코드표와 무관하다. */
    private static final long MAIL_GW = 1000;

    /** 시험 코드표. 시험이 사용자 정의 유형의 등록·폐기를 흉내 내려고 바꾼다(조립에서는 수신 설정 캐시가 이 자리다). */
    private final Map<String, Long> known = new java.util.concurrent.ConcurrentHashMap<>(Map.of("NGFW", NGFW));

    private Alerting alerting;

    @BeforeEach
    void open() throws Exception {
        DataSource dataSource = AlertingFixture.fresh(DB);
        DeviceTypeCodes codes = name -> {
            Long code = known.get(name.toUpperCase(java.util.Locale.ROOT));
            return code == null ? OptionalLong.empty() : OptionalLong.of(code);
        };
        alerting = Alerting.start(dataSource, new AuditLog(dataSource),
                new Alerting.Settings(BuiltinRules.parse(AlertingFixture.BUILTIN), SecretBox.ephemeral(),
                        ConsoleChannel.NONE, OperatorDirectory.development(), Optional.empty(), codes, 500),
                Clock.systemUTC(), address -> true, List.of(Duration.ofMillis(100)));
    }

    @AfterEach
    void close() {
        alerting.close();
    }

    private AlertingApi.Response snapshot(Map<String, String> query) {
        return alerting.api().handleInternal("GET", PATH, query, Optional.of("req-r1"), "");
    }

    private static JsonObject rule(JsonObject snapshot, String id) {
        for (Json item : Fields.array(snapshot, "rules").orElseThrow().items()) {
            if (Fields.text((JsonObject) item, "rule_id").orElseThrow().equals(id)) {
                return (JsonObject) item;
            }
        }
        throw new AssertionError("스냅샷에 룰이 없다: " + id);
    }

    private static boolean has(JsonObject snapshot, String id) {
        return Fields.array(snapshot, "rules").orElseThrow().items().stream()
                .anyMatch(item -> Fields.text((JsonObject) item, "rule_id").orElseThrow().equals(id));
    }

    private String createUserRule(String appliesTo, String filter) {
        String body = "{\"title\":\"실시간 시험\",\"applies_to\":" + appliesTo + ",\"scope\":\"device\","
                + "\"severity\":\"high\",\"filter\":" + filter + ",\"threshold\":{\"window\":\"5m\",\"count_gte\":20},"
                + "\"group_by\":[\"src_ip\"],\"suppress\":\"10m\"}";
        AlertingApi.Response response = AlertingFixture.call(alerting, "POST", "/api/v1/alert-rules", body);
        assertEquals(201, response.status(), response.body());
        return Fields.text(AlertingFixture.json(response), "id").orElseThrow();
    }

    private static final String DENY =
            "{\"op\":\"eq\",\"field\":\"action\",\"value\":{\"type\":\"string\",\"value\":\"deny\"}}";

    @Test
    void snapshotCarriesEnabledRealtimeRulesWithDigest() {
        AlertingApi.Response first = snapshot(Map.of());
        assertEquals(200, first.status(), first.body());
        JsonObject body = AlertingFixture.json(first);
        long revision = Fields.integer(body, "revision").orElseThrow();
        assertEquals("\"" + revision + "\"", first.headers().get("ETag"));
        assertEquals(500L, Fields.integer(body, "key_limit").orElseThrow());

        JsonObject builtin = rule(body, "fw.mass_block_same_src");
        assertEquals(0L, Fields.integer(builtin, "tenant_id").orElseThrow());
        assertEquals(List.of(NGFW), ((JsonArray) builtin.find("device_type_codes").orElseThrow()).items().stream()
                .map(item -> ((dev.clipsplatform.data.query.json.JsonNumber) item).longValue()).toList(),
                "장비 유형 이름은 코드로");
        assertEquals(900L, Fields.integer(builtin, "suppress_seconds").orElseThrow(), "억제 창은 초로");
        assertFalse(has(body, "sys.process_down"), "health 룰은 싣지 않는다");

        // digest = digest를 뺀 객체의 JCS SHA-256(ingest-config.yaml "무결성").
        JsonObject.Builder rest = JsonObject.builder();
        body.members().forEach((name, value) -> {
            if (!"digest".equals(name)) {
                rest.put(name, value);
            }
        });
        assertEquals(CanonicalJson.sha256(CanonicalJson.write(rest.build())), Fields.text(body, "digest").orElseThrow());
    }

    @Test
    void longPollWakesOnRuleChangeAndAnswers304WhenQuiet() throws Exception {
        long revision = Fields.integer(AlertingFixture.json(snapshot(Map.of())), "revision").orElseThrow();
        long started = System.nanoTime();
        AlertingApi.Response quiet = snapshot(Map.of("since", Long.toString(revision), "wait", "1"));
        assertEquals(304, quiet.status());
        assertTrue(System.nanoTime() - started >= TimeUnit.MILLISECONDS.toNanos(900), "wait초만큼 붙잡는다");

        CompletableFuture<AlertingApi.Response> waiting = CompletableFuture.supplyAsync(
                () -> snapshot(Map.of("since", Long.toString(revision), "wait", "20", "instance", "rt-1")));
        Thread.sleep(300);
        long changed = System.nanoTime();
        String id = createUserRule("\"*\"", DENY);
        AlertingApi.Response woke = waiting.get(10, TimeUnit.SECONDS);
        long wokeMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - changed);
        assertEquals(200, woke.status());
        assertTrue(wokeMillis < 5_000, "LISTEN/NOTIFY로 바로 깬다: " + wokeMillis + "ms");
        JsonObject body = AlertingFixture.json(woke);
        assertTrue(Fields.integer(body, "revision").orElseThrow() > revision);
        JsonObject user = rule(body, id);
        assertTrue(user.find("device_type_codes").orElseThrow() instanceof JsonNull, "\"*\"는 null");
        assertEquals("device", Fields.text(user, "scope").orElseThrow());
        assertEquals(600L, Fields.integer(user, "suppress_seconds").orElseThrow());
    }

    @Test
    void excludesUnknownDeviceTypesPeriodicAndDisabledRules() {
        // 저장 때는 코드표에 있었으나 그 뒤 폐기된 유형(H36 — 모르는 이름은 저장부터 422다).
        known.put("MAIL_GW", MAIL_GW);
        String unknown = createUserRule("[\"MAIL_GW\"]", DENY);
        known.remove("MAIL_GW");
        alerting.deviceTypesChanged();
        String periodic = createUserRule("\"*\"", "{\"op\":\"regex\",\"field\":\"action\",\"pattern\":\"de.*\"}");
        assertEquals(200, AlertingFixture.call(alerting, "PUT", "/api/v1/alert-rules/fw.mass_block_same_src/override",
                "{\"enabled\":false}").status());
        JsonObject body = AlertingFixture.json(snapshot(Map.of()));
        assertFalse(has(body, unknown), "모르는 장비 유형 이름이면 싣지 않는다(엉뚱한 장비에서 세지 않게)");
        assertFalse(has(body, periodic), "정규식 룰은 주기 룰이다(AL-D21)");
        assertFalse(has(body, "fw.mass_block_same_src"), "끈 기본 룰");
    }

    @Test
    void unknownDeviceTypeIsRejectedAtSave() {
        String body = "{\"title\":\"실시간 시험\",\"applies_to\":[\"NO_SUCH_TYPE\"],\"scope\":\"device\","
                + "\"severity\":\"high\",\"filter\":" + DENY + ",\"threshold\":{\"window\":\"5m\",\"count_gte\":20}}";
        AlertingApi.Response response = AlertingFixture.call(alerting, "POST", "/api/v1/alert-rules", body);
        assertEquals(422, response.status(), response.body());
        assertTrue(response.body().contains("/applies_to/0"), response.body());
    }

    /**
     * H36 lead 결정 ①: 사용자 정의 장비 유형이 룰보다 나중에 생겨도(또는 다시 생겨도) 다음 룰 변경을 기다리지 않는다 — 장비 유형 변경이 룰
     * 리비전을 올려 long-poll을 깨우고, 새 스냅샷에 그 룰이 실린다.
     */
    @Test
    void deviceTypeChangeRaisesRevisionAndLoadsTheRule() throws Exception {
        known.put("MAIL_GW", MAIL_GW);
        String id = createUserRule("[\"MAIL_GW\"]", DENY);
        known.remove("MAIL_GW");
        alerting.deviceTypesChanged();
        JsonObject without = AlertingFixture.json(snapshot(Map.of()));
        assertFalse(has(without, id), "유형이 없어진 룰은 빠진다");
        long revision = Fields.integer(without, "revision").orElseThrow();

        CompletableFuture<AlertingApi.Response> waiting = CompletableFuture.supplyAsync(
                () -> snapshot(Map.of("since", Long.toString(revision), "wait", "20", "instance", "rt-1")));
        Thread.sleep(300);
        known.put("MAIL_GW", MAIL_GW);
        alerting.deviceTypesChanged();
        AlertingApi.Response woke = waiting.get(10, TimeUnit.SECONDS);
        assertEquals(200, woke.status());
        JsonObject body = AlertingFixture.json(woke);
        assertTrue(Fields.integer(body, "revision").orElseThrow() > revision, "장비 유형 변경이 리비전을 올린다");
        assertEquals(List.of(MAIL_GW), ((JsonArray) rule(body, id).find("device_type_codes").orElseThrow()).items()
                .stream().map(item -> ((dev.clipsplatform.data.query.json.JsonNumber) item).longValue()).toList());
    }

    @Test
    void revisionResetAndBadParameters() {
        long revision = Fields.integer(AlertingFixture.json(snapshot(Map.of())), "revision").orElseThrow();
        AlertingApi.Response reset = snapshot(Map.of("since", Long.toString(revision + 100)));
        assertEquals(200, reset.status());
        assertEquals("true", reset.headers().get("X-Rule-Revision-Reset"), "DB를 되돌렸다");
        assertEquals(400, snapshot(Map.of("wait", "61")).status());
        assertEquals(400, snapshot(Map.of("since", "-1")).status());
        assertEquals(400, snapshot(Map.of("instance", "bad name")).status());
        assertEquals(404, alerting.api().handleInternal("POST", PATH, Map.of(), Optional.empty(), "").status());
    }
}
