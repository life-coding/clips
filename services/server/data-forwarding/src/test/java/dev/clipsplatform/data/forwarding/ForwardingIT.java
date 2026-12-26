package dev.clipsplatform.data.forwarding;

// 전송 규칙 저장 → 스냅샷(long-poll) → (가짜 forwarder) 적용 보고 → 상태, 상한·감사·권한, 미리 보기·테스트 중계, 이름 표 리비전 (작업 H32).
//
// 공유 PostgreSQL(deploy/compose)의 clips_h32만 쓴다(AGENTS.md §6). 가짜 forwarder는 루프백 HTTP 서버 하나다 — 지표·미리 보기·
// 테스트 경로를 연다. forwarder의 스냅샷 물음·적용 보고는 내부 API를 직접 부른다(HTTP 바인딩은 bootstrap 몫이고 거기서 따로 본다).
// 시간에 기대는 곳(long-poll)은 상한 있는 대기다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import dev.clipsplatform.data.alerting.CanonicalJson;
import dev.clipsplatform.data.alerting.HealthReading;
import dev.clipsplatform.data.alerting.SecretBox;
import dev.clipsplatform.data.ingestconfig.IngestConfig;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import dev.clipsplatform.device.registry.DeviceSpec;
import dev.clipsplatform.device.registry.IdentMode;
import dev.clipsplatform.device.registry.MatchKeys;
import dev.clipsplatform.platform.audit.AuditLog;
import dev.clipsplatform.platform.audit.AuditSchema;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

@Tag("postgres")
class ForwardingIT {

    /** 이 작업의 DB. 다른 이름이면 스키마를 지우지 않고 멈춘다(다른 흐름의 DB를 지우지 않는다). */
    static final String DATABASE = "clips_h32";

    private static final Actor ADMIN = new Actor(0, "admin-a", true);
    private static final Actor READER = new Actor(0, "reader-a", false);
    private static final String TCP_RULE = "{\"name\":\"SIEM\",\"dest\":{\"host\":\"siem.example.test\"},"
            + "\"format\":{\"kind\":\"syslog\"}}";

    private DataSource dataSource;
    private IngestConfig ingest;
    private Forwarding forwarding;
    private HttpServer fakeForwarder;
    private final AtomicReference<String> fakeMetrics = new AtomicReference<>("{}");
    private final AtomicReference<String> lastDraft = new AtomicReference<>("");

    @BeforeEach
    void setUp() throws Exception {
        dataSource = fresh();
        AuditSchema.migrate(dataSource);
        ingest = IngestConfig.start(dataSource, IngestConfig.Settings.defaults(), Clock.systemUTC());
        fakeForwarder = startFakeForwarder();
        URI url = URI.create("http://127.0.0.1:" + fakeForwarder.getAddress().getPort());
        forwarding = Forwarding.start(dataSource, ingest, new AuditLog(dataSource),
                new Forwarding.Settings(8, Optional.of(url), SecretBox.ephemeral(), name -> !name.equals("nope")),
                Clock.systemUTC());
    }

    @AfterEach
    void tearDown() {
        if (forwarding != null) {
            forwarding.close();
        }
        if (ingest != null) {
            ingest.close();
        }
        if (fakeForwarder != null) {
            fakeForwarder.stop(0);
        }
    }

    @Test
    void ruleToSnapshotToAppliedReportToStatus() throws Exception {
        Response first = snapshot(Optional.empty(), 0);
        assertEquals(200, first.status());
        JsonObject initial = object(first.body());
        long r0 = number(initial, "revision");
        assertTrue(r0 >= 1, "기동 때 이름 표를 반영해 리비전이 1 이상이다");
        assertEquals(0, ((JsonArray) initial.find("rules").orElseThrow()).size());
        assertDigest(initial);

        // forwarder처럼 long-poll로 기다리는 동안 규칙을 만든다 — 커밋 신호로 바로 깨어나야 한다.
        CompletableFuture<Response> waiting = CompletableFuture.supplyAsync(() -> snapshot(Optional.of(r0), 20));
        Response created = api("POST", "/api/v1/forwarding/rules", TCP_RULE, ADMIN);
        assertEquals(201, created.status(), created.body());
        long ruleId = number(object(created.body()), "rule_id");
        Response woke = waiting.get(10, TimeUnit.SECONDS);
        assertEquals(200, woke.status());
        JsonObject snapshot = object(woke.body());
        assertEquals(r0 + 1, number(snapshot, "revision"));
        assertDigest(snapshot);
        assertEquals(8, number(snapshot, "max_enabled_rules"));
        JsonObject rule = (JsonObject) ((JsonArray) snapshot.find("rules").orElseThrow()).get(0);
        assertEquals(ruleId, number(rule, "rule_id"));
        assertEquals("{\"host\":\"siem.example.test\",\"port\":514,\"protocol\":\"tcp\",\"tls\":null}",
                rule.find("dest").orElseThrow().toJson());
        assertEquals("lf", text(rule, "framing"));
        assertEquals("\"" + (r0 + 1) + "\"", woke.headers().get("ETag"));

        assertEquals(304, snapshot(Optional.of(r0 + 1), 0).status(), "바뀐 것이 없으면 304");
        Response ahead = snapshot(Optional.of(r0 + 50), 0);
        assertEquals("true", ahead.headers().get("X-Config-Revision-Reset"), "DB를 되돌렸으면 알린다");

        // 가짜 forwarder의 적용 보고: 규칙 하나 실패 + 남은 소비자 하나.
        Response applied = forwarding.internalApi().handle("POST", InternalForwardingApi.APPLIED_PATH, Map.of(),
                Optional.of("rq-1"), "{\"process\":\"forwarder\",\"result\":\"applied\",\"attempted_revision\":"
                        + (r0 + 1) + ",\"applied_revision\":" + (r0 + 1) + ",\"source\":\"server\",\"rules\":[{\"rule_id\":"
                        + ruleId + ",\"result\":\"failed\",\"reason\":\"대상 이름을 풀 수 없다\"}],"
                        + "\"orphan_consumers\":[\"forward-99\"],\"reported_at\":\"" + Instant.now() + "\"}");
        assertEquals(204, applied.status(), applied.body());
        assertEquals(400, forwarding.internalApi().handle("POST", InternalForwardingApi.APPLIED_PATH, Map.of(),
                Optional.empty(), "{\"process\":\"forwarder\"}").status(), "모양이 틀린 보고");

        fakeMetrics.set(metrics(ruleId, "\"state\":\"reconnecting\",\"hold_ratio\":0.85,\"gaps_total\":2,"
                + "\"disconnected_since\":\"2026-12-21T00:00:00Z\",\"last_error\":\"refused\\nX\""));
        forwarding.collectForwarder();
        JsonObject status = object(api("GET", "/api/v1/forwarding/status", "", READER).body());
        assertEquals(r0 + 1, number(status, "server_revision"));
        JsonObject forwarder = (JsonObject) ((JsonArray) status.find("forwarders").orElseThrow()).get(0);
        assertEquals("in_sync", text(forwarder, "state"));
        JsonObject ruleStatus = (JsonObject) ((JsonArray) status.find("rules").orElseThrow()).get(0);
        assertEquals("대상 이름을 풀 수 없다", text(ruleStatus, "apply_error"));
        assertEquals("ok", text(ruleStatus, "collect_status"));
        JsonObject metrics = (JsonObject) ruleStatus.find("metrics").orElseThrow();
        assertEquals("reconnecting", text(metrics, "state"));
        assertEquals("refused X", text(metrics, "last_error"), "다른 프로세스의 글자는 제어 문자를 지운다");
        assertEquals("[\"forward-99\"]", status.find("orphan_consumers").orElseThrow().toJson());

        // 같은 관측이 상태 평가기 입력이 된다(FW-D11): 테넌트·프로토콜은 규칙 표에서 붙인다.
        HealthReading.ForwarderReading reading = forwarding.healthReading().orElseThrow();
        assertTrue(reading.expected(), "켜진 규칙이 있다");
        HealthReading.ForwardRuleReading ruleReading = reading.rules().get(0);
        assertEquals(ruleId, ruleReading.ruleId());
        assertFalse(ruleReading.udp());
        assertEquals(0.85, ruleReading.holdRatio().getAsDouble());
        assertEquals(2, ruleReading.gapsTotal().getAsLong());
        assertTrue(ruleReading.disconnectedSince().isPresent());
    }

    @Test
    void limitsConflictsReadOnlyAndAudit() throws Exception {
        long firstId = 0;
        for (int i = 1; i <= 8; i++) {
            Response created = api("POST", "/api/v1/forwarding/rules",
                    "{\"name\":\"r" + i + "\",\"dest\":{\"host\":\"10.0.0." + i + "\"}}", ADMIN);
            assertEquals(201, created.status(), created.body());
            firstId = firstId == 0 ? number(object(created.body()), "rule_id") : firstId;
        }
        Response ninth = api("POST", "/api/v1/forwarding/rules", "{\"name\":\"r9\",\"dest\":{\"host\":\"h9\"}}", ADMIN);
        assertEquals(422, ninth.status());
        assertTrue(ninth.body().contains("data.forwarding.rule-limit"), ninth.body());
        Response off = api("POST", "/api/v1/forwarding/rules",
                "{\"name\":\"r9\",\"enabled\":false,\"dest\":{\"host\":\"h9\"}}", ADMIN);
        assertEquals(201, off.status(), "꺼 둔 규칙은 상한에 들지 않는다");
        long offId = number(object(off.body()), "rule_id");
        assertEquals(422, api("POST", "/api/v1/forwarding/rules/" + offId + "/enable", "", ADMIN).status());
        assertEquals(200, api("POST", "/api/v1/forwarding/rules/" + firstId + "/disable", "", ADMIN).status());
        assertEquals(200, api("POST", "/api/v1/forwarding/rules/" + offId + "/enable", "", ADMIN).status());
        assertEquals(200, api("POST", "/api/v1/forwarding/rules/" + offId + "/enable", "", ADMIN).status(),
                "이미 켜져 있으면 그대로 200");

        assertEquals(409, api("POST", "/api/v1/forwarding/rules", "{\"name\":\"r2\",\"enabled\":false,"
                + "\"dest\":{\"host\":\"x\"}}", ADMIN).status(), "같은 이름");
        assertEquals(403, api("POST", "/api/v1/forwarding/rules", "{\"name\":\"ro\",\"enabled\":false,"
                + "\"dest\":{\"host\":\"x\"}}", READER).status(), "읽기 관리자");
        assertEquals(403, api("DELETE", "/api/v1/forwarding/rules/" + offId, "", READER).status());
        assertEquals(200, api("GET", "/api/v1/forwarding/rules/" + offId, "", READER).status(), "조회는 된다");
        assertEquals(404, api("GET", "/api/v1/forwarding/rules/" + offId, "", new Actor(7, "other", true)).status(),
                "다른 테넌트의 규칙은 없는 것이다");

        Response updated = api("PUT", "/api/v1/forwarding/rules/" + offId, "{\"name\":\"r9-tls\",\"dest\":{\"host\":"
                + "\"h9\",\"protocol\":\"tls\"},\"scope\":{\"op\":\"exists\",\"field\":\"action\"}}", ADMIN);
        assertEquals(200, updated.status(), updated.body());
        assertTrue(updated.body().contains("\"client_key_set\":false"));
        assertEquals(422, api("PUT", "/api/v1/forwarding/rules/" + offId, "{\"dest\":{\"host\":\"h9\"},\"scope\":"
                + "{\"op\":\"regex\",\"field\":\"action\",\"pattern\":\"a.*\"}}", ADMIN).status(), "FW-D8 밖");
        assertEquals(400, api("PUT", "/api/v1/forwarding/rules/" + offId, "{\"dest\":{\"host\":\"h9\"},\"scope\":"
                + "{\"op\":\"exists\",\"field\":\"nope\"}}", ADMIN).status(), "모르는 필드");

        assertEquals(204, api("DELETE", "/api/v1/forwarding/rules/" + offId, "", ADMIN).status());
        assertEquals(404, api("GET", "/api/v1/forwarding/rules/" + offId, "", ADMIN).status());
        long next = number(object(api("POST", "/api/v1/forwarding/rules", "{\"name\":\"again\",\"enabled\":false,"
                + "\"dest\":{\"host\":\"h9\"}}", ADMIN).body()), "rule_id");
        assertTrue(next > offId, "번호를 다시 쓰지 않는다(forward-<id> offset이 새 규칙에 붙지 않게)");

        // 감사: 만들기 10 + 끄기 1 + 켜기 1 + 고치기 1 + 지우기 1 = 14. 같은 상태 켜기·거절은 남지 않는다.
        assertEquals(14, auditCount("forwarding:rule:write"));
    }

    @Test
    void previewAndTestRelayToForwarder() throws Exception {
        String draft = "{\"rule\":" + TCP_RULE + "}";
        Response preview = api("POST", "/api/v1/forwarding/preview", draft, ADMIN);
        assertEquals(200, preview.status(), preview.body());
        assertTrue(preview.body().contains("\"matched_records\":1"));
        JsonObject command = object(lastDraft.get());
        assertEquals(0, number(command, "tenant_id"));
        assertFalse(((JsonObject) command.find("rule").orElseThrow()).has("rule_id"), "저장 전 초안은 번호가 없다");
        assertEquals(403, api("POST", "/api/v1/forwarding/preview", draft, READER).status());
        assertEquals(422, api("POST", "/api/v1/forwarding/preview", "{\"rule\":{\"dest\":{\"host\":\"h\","
                + "\"protocol\":\"udp\",\"tls\":{}}}}", ADMIN).status(), "만들기와 같은 거절");

        Response test = api("POST", "/api/v1/forwarding/test", draft, ADMIN);
        assertEquals(200, test.status(), test.body());
        assertTrue(test.body().contains("\"result\":\"ok\""));
        Response again = api("POST", "/api/v1/forwarding/test", draft, ADMIN);
        assertEquals(429, again.status(), "같은 대상에 5초에 한 번");
        assertEquals("5", again.headers().get("Retry-After"));
        // 보내기 전 시도 1건 + 결과 1건. 429는 보내지 않았으니 남기지 않는다.
        assertEquals(2, auditCount("forwarding:rule:test"));

        // 감사를 남길 수 없으면 보내지 않는다(503, forwarder에 닿지 않는다).
        lastDraft.set(null);
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE platform.audit_outbox RENAME TO audit_outbox_off");
        }
        try {
            Response refused = api("POST", "/api/v1/forwarding/test",
                    draft.replace("siem.example.test", "siem2.example.test"), ADMIN);
            assertEquals(503, refused.status(), refused.body());
            assertTrue(refused.body().contains("common.service-unavailable"), refused.body());
            assertEquals(null, lastDraft.get(), "감사 없이 forwarder에 보내지 않는다");
        } finally {
            try (Connection connection = dataSource.getConnection();
                    Statement statement = connection.createStatement()) {
                statement.execute("ALTER TABLE platform.audit_outbox_off RENAME TO audit_outbox");
            }
        }

        fakeForwarder.stop(0);
        fakeForwarder = null;
        Response down = api("POST", "/api/v1/forwarding/preview", draft, ADMIN);
        assertEquals(503, down.status());
        assertTrue(down.body().contains("data.forwarding.forwarder-unavailable"));
    }

    @Test
    void deviceNameChangeRaisesForwardingRevision() throws Exception {
        long before = number(object(snapshot(Optional.empty(), 0).body()), "revision");
        ingest.registry().create(0, new DeviceSpec("FW-1", 1, 0, IdentMode.IP,
                new MatchKeys(List.of("192.0.2.10"), List.of(), List.of(), List.of()), Optional.empty(),
                Optional.empty(), true), "admin-a");
        // 이름 표 반영 스레드는 수신 리비전 신호로 깬다 — 기다리지 않고 한 번 맞춰 결정적으로 본다.
        forwarding.syncNames();
        JsonObject snapshot = object(snapshot(Optional.empty(), 0).body());
        assertEquals(before + 1, number(snapshot, "revision"), "이름 표가 바뀌면 전송 리비전이 오른다(FW-D7)");
        JsonObject device = (JsonObject) ((JsonArray) snapshot.find("devices").orElseThrow()).get(0);
        assertEquals("FW-1", text(device, "name"));
        assertEquals("192.0.2.10", text(device, "source_ip"));
        assertTrue(forwarding.syncNames().isEmpty(), "바뀐 것이 없으면 올리지 않는다");
    }

    // ---------------------------------------------------------------- 도우미

    private Response api(String method, String path, String body, Actor actor) {
        return forwarding.api().handle(method, path, Optional.empty(), body, actor);
    }

    private Response snapshot(Optional<Long> since, int wait) {
        Map<String, String> query = new java.util.LinkedHashMap<>();
        since.ifPresent(value -> query.put("since", Long.toString(value)));
        query.put("wait", Integer.toString(wait));
        return forwarding.internalApi().handle("GET", InternalForwardingApi.SNAPSHOT_PATH, query, Optional.empty(), "");
    }

    /** forwarder가 하는 것처럼 digest를 다시 계산해 본다(forwarder snapshot.Digest와 같은 방법). */
    private static void assertDigest(JsonObject snapshot) {
        JsonObject.Builder without = JsonObject.builder();
        snapshot.members().forEach((name, value) -> {
            if (!"digest".equals(name)) {
                without.put(name, value);
            }
        });
        assertEquals(CanonicalJson.sha256(CanonicalJson.write(without.build())), text(snapshot, "digest"));
    }

    private int auditCount(String action) throws SQLException {
        try (Connection connection = dataSource.getConnection(); PreparedStatement statement = connection
                .prepareStatement("SELECT count(*) FROM platform.audit_outbox WHERE action = ?")) {
            statement.setString(1, action);
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        }
    }

    private static String metrics(long ruleId, String fields) {
        return "{\"process\":\"forwarder\",\"collected_at\":\"" + Instant.now() + "\",\"window_seconds\":1,"
                + "\"forwarding\":{\"applied_revision\":1,\"rules\":[{\"rule_id\":" + ruleId + "," + fields + "}]}}";
    }

    private HttpServer startFakeForwarder() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/internal/metrics", exchange -> reply(exchange, 200, fakeMetrics.get()));
        server.createContext("/internal/forwarding/preview", exchange -> {
            lastDraft.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            reply(exchange, 200, "{\"samples\":[],\"matched_records\":1,\"scanned_records\":10,"
                    + "\"scanned_seconds\":60,\"estimated_eps\":0.02,\"estimated_bytes_per_sec\":1,\"notices\":[]}");
        });
        server.createContext("/internal/forwarding/test", exchange -> {
            lastDraft.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            reply(exchange, 200, "{\"result\":\"ok\",\"category\":null,\"latency_ms\":3,\"messages_sent\":4,"
                    + "\"attempted_at\":\"" + Instant.now() + "\",\"message\":null}");
        });
        server.start();
        return server;
    }

    private static void reply(com.sun.net.httpserver.HttpExchange exchange, int status, String body)
            throws IOException {
        try (exchange) {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        }
    }

    private static JsonObject object(String body) throws Exception {
        return (JsonObject) Json.parse(body);
    }

    private static long number(JsonObject object, String name) {
        return ((JsonNumber) object.find(name).orElseThrow()).longValue();
    }

    private static String text(JsonObject object, String name) {
        return ((JsonString) object.find(name).orElseThrow()).value();
    }

    /** 비운 DB(data·device·platform 스키마를 통째로 지운다 — clips_h32는 이 작업만 쓴다). */
    static DataSource fresh() throws SQLException {
        String url = System.getenv().getOrDefault("POSTGRES_URL", "jdbc:postgresql://127.0.0.1:15432/" + DATABASE);
        String user = System.getenv("POSTGRES_USER");
        String password = System.getenv("POSTGRES_PASSWORD");
        if (user == null || password == null) {
            throw new IllegalStateException("POSTGRES_USER·POSTGRES_PASSWORD 환경 변수가 없다 (deploy/compose/README.md)");
        }
        PGSimpleDataSource source = new PGSimpleDataSource();
        source.setUrl(url);
        source.setUser(user);
        source.setPassword(password);
        try (Connection connection = source.getConnection(); Statement statement = connection.createStatement()) {
            if (!DATABASE.equals(connection.getCatalog())) {
                throw new IllegalStateException("통합 테스트는 " + DATABASE + "에만 붙는다: " + connection.getCatalog());
            }
            statement.execute("DROP SCHEMA IF EXISTS data CASCADE");
            statement.execute("DROP SCHEMA IF EXISTS device CASCADE");
            statement.execute("DROP SCHEMA IF EXISTS platform CASCADE");
        }
        return source;
    }
}
