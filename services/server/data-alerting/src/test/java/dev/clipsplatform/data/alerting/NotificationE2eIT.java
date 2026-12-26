package dev.clipsplatform.data.alerting;

// 발동 → 통지 e2e(작업 H30 완료 기준): realtime이 쓰는 내부 경로로 발동을 넣으면 시험 Webhook 수신기가 서명된 본문을 받는다.
// 실패하면 재시도하고, 끝내 실패하면 통지 실패 장애 알람(sys.notify_failure)이 화면으로만 난다(AL-R14).

import static dev.clipsplatform.data.alerting.AlertingFixture.call;
import static dev.clipsplatform.data.alerting.AlertingFixture.fire;
import static dev.clipsplatform.data.alerting.AlertingFixture.firing;
import static dev.clipsplatform.data.alerting.AlertingFixture.json;
import static dev.clipsplatform.data.alerting.AlertingFixture.outcomes;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("postgres")
class NotificationE2eIT {

    // 서명 키는 실행마다 만든다 — 저장소에 키 모양 글자를 남기지 않는다(gitleaks).
    private static final String SECRET = AlertingFixture.randomSecret();

    private WebhookReceiver receiver;
    private Alerting alerting;
    private DataSource dataSource;
    private final List<String> console = new CopyOnWriteArrayList<>();

    @BeforeEach
    void open() throws Exception {
        dataSource = AlertingFixture.fresh();
        receiver = new WebhookReceiver();
        alerting = AlertingFixture.open(dataSource, Clock.systemUTC(), (tenant, body) -> console.add(body));
    }

    @AfterEach
    void close() {
        alerting.close();
        receiver.close();
    }

    private String webhookChannel() {
        AlertingApi.Response created = call(alerting, "POST", "/api/v1/notification-channels",
                "{\"name\":\"soar\",\"channel_type\":\"webhook\",\"webhook\":{\"url\":\"" + receiver.url()
                        + "\",\"allow_http\":true,\"signing_secret\":\"" + SECRET + "\"}}");
        assertEquals(201, created.status(), created.body());
        return Fields.text(json(created), "id").orElseThrow();
    }

    private String ruleWith(String channel) {
        AlertingApi.Response rule = call(alerting, "POST", "/api/v1/alert-rules",
                AlertingIT.ruleBody("high", List.of(channel)));
        assertEquals(201, rule.status(), rule.body());
        return Fields.text(json(rule), "id").orElseThrow();
    }

    @Test
    void firingReachesWebhookSignedAndMeasured() throws Exception {
        String rule = ruleWith(webhookChannel());
        Instant now = Instant.now();
        long sent = System.nanoTime();
        AlertingApi.Response response = fire(alerting, firing("e-1", "fire", rule, "0", "203.0.113.7", 5, now));
        assertEquals(List.of("opened"), outcomes(response));
        String alertId = AlertingFixture.alertId(response, 0).orElseThrow();

        WebhookReceiver.Received request = receiver.next(10);
        assertNotNull(request, "Webhook이 오지 않았다");
        long millis = (request.receivedNanos() - sent) / 1_000_000;
        // 5초 예산(AL-N5)의 server 몫은 300ms 남짓이다 — 공유 DB에서도 넉넉히 1초 안이어야 한다.
        assertTrue(millis < 1_000, "발동 → Webhook " + millis + "ms");
        String expected = "v1=" + WebhookSender.sign(SECRET, request.headers().get("X-Webhook-Timestamp"),
                request.body().getBytes(StandardCharsets.UTF_8));
        assertEquals(expected, request.headers().get("X-Webhook-Signature"));
        JsonObject body = (JsonObject) Json.parse(request.body());
        assertEquals(1L, Fields.integer(body, "schema_version").orElseThrow());
        assertEquals("alert.opened", Fields.text(body, "event").orElseThrow());
        assertEquals(request.headers().get("X-Webhook-Id"), Fields.text(body, "delivery_id").orElseThrow());
        JsonObject alert = Fields.object(body, "alert").orElseThrow();
        assertEquals(alertId, Fields.text(alert, "id").orElseThrow());
        assertEquals("https://console.example.test/#/monitor/alerts?alert=" + alertId, Fields.text(alert, "console_url").orElseThrow());
        assertTrue(request.body().contains("203.0.113.7"));

        // 통지 기록: 화면 + Webhook 둘 다 delivered, 지연(받은 때부터) 기록. 지표에 첫 넘김이 하나.
        AlertingIT.waitFor(() -> notifications(alertId).size() == 2);
        for (Json record : notifications(alertId).items()) {
            JsonObject entry = (JsonObject) record;
            assertEquals("delivered", Fields.text(entry, "result").orElseThrow());
            assertTrue(Fields.integer(entry, "latency_ms").isPresent());
        }
        AlertingMetrics.Snapshot metrics = alerting.metrics().snapshot();
        assertEquals(1, metrics.handovers());
        assertEquals(1, metrics.alertsOpened());

        // 같은 키 다시 발동: 묶기만, Webhook이 더 오지 않는다.
        assertEquals(List.of("grouped"), outcomes(fire(alerting,
                firing("e-2", "fire", rule, "0", "203.0.113.7", 9, now.plusSeconds(1)))));
        assertEquals(null, receiver.next(1));
    }

    @Test
    void failingWebhookRetriesThenRaisesNotifyFailure() throws Exception {
        receiver.respondWith(500);
        String channel = webhookChannel();
        String rule = ruleWith(channel);
        AlertingApi.Response response = fire(alerting, firing("x-1", "fire", rule, "0", "198.51.100.1", 5,
                Instant.now()));
        String alertId = AlertingFixture.alertId(response, 0).orElseThrow();

        // 첫 시도 + 재시도 3회 = 4번 받고, 끝내 실패하면 통지 실패 알람이 화면으로만 난다.
        for (int i = 0; i < 4; i++) {
            assertNotNull(receiver.next(10), "시도 " + (i + 1) + "이 오지 않았다");
        }
        AlertingIT.waitFor(() -> console.stream().anyMatch(body -> body.contains("\"rule_id\":\"sys.notify_failure\"")));
        JsonObject failures = json(call(alerting, "GET", "/api/v1/alerts",
                Map.of("rule_id", List.of("sys.notify_failure")), "", Operator.development()));
        JsonObject failure = (JsonObject) Fields.array(failures, "alerts").orElseThrow().get(0);
        assertEquals("channel", Fields.text(failure, "scope_type").orElseThrow());
        assertEquals(channel, Fields.text(failure, "scope_id").orElseThrow());
        // 통지 실패 알람은 Webhook으로 보내지 않는다(같은 채널로 실패를 알리면 또 실패한다).
        assertEquals(null, receiver.next(1));

        AlertingIT.waitFor(() -> notifications(alertId).size() == 5);
        long failed = notifications(alertId).items().stream()
                .filter(item -> "failed".equals(Fields.text((JsonObject) item, "result").orElseThrow())).count();
        assertEquals(4, failed);
    }

    @Test
    void channelTestIsOneShotAndRateLimited() throws Exception {
        String channel = webhookChannel();
        AlertingApi.Response test = call(alerting, "POST", "/api/v1/notification-channels/" + channel + "/test", "");
        assertEquals(200, test.status(), test.body());
        assertEquals("delivered", Fields.text(json(test), "result").orElseThrow());
        WebhookReceiver.Received request = receiver.next(5);
        assertTrue(request.body().contains("\"event\":\"channel.test\""));
        assertEquals(429, call(alerting, "POST", "/api/v1/notification-channels/" + channel + "/test", "").status());
        JsonObject stored = json(call(alerting, "GET", "/api/v1/notification-channels/" + channel, ""));
        assertEquals("delivered", Fields.text(Fields.object(stored, "last_test").orElseThrow(), "result").orElseThrow());
    }

    @Test
    void channelTestIsAuditedWithTargetBeforeSending() throws Exception {
        String channel = webhookChannel();
        // 감사를 남길 수 없으면 보내지 않는다(503).
        try (java.sql.Connection connection = dataSource.getConnection();
                java.sql.Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE platform.audit_outbox RENAME TO audit_outbox_off");
        }
        try {
            AlertingApi.Response refused = call(alerting, "POST", "/api/v1/notification-channels/" + channel + "/test",
                    "");
            assertEquals(503, refused.status(), refused.body());
            assertEquals(null, receiver.next(1), "감사 없이 보내지 않는다");
        } finally {
            try (java.sql.Connection connection = dataSource.getConnection();
                    java.sql.Statement statement = connection.createStatement()) {
                statement.execute("ALTER TABLE platform.audit_outbox_off RENAME TO audit_outbox");
            }
        }
        assertEquals(200, call(alerting, "POST", "/api/v1/notification-channels/" + channel + "/test", "").status());
        try (java.sql.Connection connection = dataSource.getConnection();
                java.sql.PreparedStatement statement = connection.prepareStatement("SELECT change_after::text FROM "
                        + "platform.audit_outbox WHERE resource_id = ? ORDER BY seq DESC LIMIT 1")) {
            statement.setString(1, channel);
            try (java.sql.ResultSet rows = statement.executeQuery()) {
                assertTrue(rows.next());
                String after = rows.getString(1);
                assertTrue(after.contains(Channels.origin(receiver.url())), after);
                assertTrue(after.contains("\"test\""), after);
                assertFalse(after.contains(SECRET), "서명 키는 감사에 없다");
            }
        }
    }

    private JsonArray notifications(String alertId) {
        return Fields.array(json(call(alerting, "GET", "/api/v1/alerts/" + alertId, "")), "notifications").orElseThrow();
    }
}
