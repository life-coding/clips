package dev.clipsplatform.data.alerting;

// 통합 테스트의 PostgreSQL과 알람 모듈 조립: deploy/compose의 공유 PostgreSQL, DB는 이 작업 몫인 clips_h30만(AGENTS.md §6).

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.platform.audit.AuditLog;
import dev.clipsplatform.platform.audit.AuditSchema;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.postgresql.ds.PGSimpleDataSource;

final class AlertingFixture {

    /** 이 작업의 DB. 다른 이름이면 스키마를 지우지 않고 멈춘다(다른 흐름의 DB를 지우지 않는다). */
    static final String DATABASE = "clips_h30";

    /** 기본 룰(콘텐츠) 시험 값. spec/content/examples/alerts의 모양을 따른다. */
    static final List<String> BUILTIN = List.of(
            "{\"version\":\"v0\",\"id\":\"fw.mass_block_same_src\",\"rule_version\":1,\"kind\":\"realtime\","
                    + "\"title\":\"방화벽: 같은 출발지 대량 차단\",\"applies_to\":[\"NGFW\"],\"scope\":\"tenant\","
                    + "\"filter\":{\"op\":\"eq\",\"field\":\"action\",\"value\":{\"type\":\"string\",\"value\":\"deny\"}},"
                    + "\"threshold\":{\"window\":\"1m\",\"count_gte\":1000},\"group_by\":[\"src_ip\"],"
                    // 주의 질문(S30): 같은 출발지의 허용 로그 — spec 예제와 같다.
                    + "\"caution\":{\"filter\":{\"op\":\"eq\",\"field\":\"action\",\"value\":{\"type\":\"string\","
                    + "\"value\":\"allow\"}},\"text\":\"차단 알람인데 같은 출발지에서 허용된 로그 {count}건이 섞여 있다\"},"
                    + "\"suppress\":\"15m\","
                    + "\"severity\":\"high\",\"auto_resolve\":false,\"default_enabled\":true}",
            "{\"version\":\"v0\",\"id\":\"sys.notify_failure\",\"rule_version\":1,\"kind\":\"health\","
                    + "\"title\":\"통지 실패\",\"applies_to\":\"*\",\"scope\":\"channel\","
                    + "\"health\":{\"check\":\"notify.failure\"},\"suppress\":\"15m\",\"severity\":\"medium\","
                    + "\"auto_resolve\":true,\"default_enabled\":true}",
            "{\"version\":\"v0\",\"id\":\"sys.process_down\",\"rule_version\":1,\"kind\":\"health\","
                    + "\"title\":\"프로세스 중단\",\"applies_to\":\"*\",\"scope\":\"process\","
                    + "\"health\":{\"check\":\"process.down\"},\"suppress\":\"15m\",\"severity\":\"critical\","
                    + "\"auto_resolve\":true,\"default_enabled\":true}");

    private AlertingFixture() {
    }

    /** 시험용 서명 키(32바이트 난수의 16진수 64자). */
    static String randomSecret() {
        byte[] bytes = new byte[32];
        new java.security.SecureRandom().nextBytes(bytes);
        return java.util.HexFormat.of().formatHex(bytes);
    }

    /** 비운 DB(data·platform 스키마를 통째로 지운다 — clips_h30은 이 작업만 쓴다) + 감사 표. */
    static DataSource fresh() throws SQLException {
        return fresh(DATABASE);
    }

    /** 다른 작업의 DB(작업 R1 실시간 룰 스냅샷 시험은 clips_r1 — AGENTS.md §6 "DB 이름은 흐름별로"). */
    static DataSource fresh(String database) throws SQLException {
        DataSource dataSource = connect(database);
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            if (!database.equals(connection.getCatalog())) {
                throw new IllegalStateException("통합 테스트는 " + database + "에만 붙는다: " + connection.getCatalog());
            }
            statement.execute("DROP SCHEMA IF EXISTS data CASCADE");
            statement.execute("DROP SCHEMA IF EXISTS platform CASCADE");
        }
        AuditSchema.migrate(dataSource);
        return dataSource;
    }

    /** 접속: POSTGRES_URL(기본 clips_h30), POSTGRES_USER·POSTGRES_PASSWORD. 비밀번호를 코드에 적지 않는다. */
    static DataSource connect() {
        return connect(DATABASE);
    }

    static DataSource connect(String database) {
        // POSTGRES_URL은 기본 DB(clips_h30)에만 쓴다 — 다른 작업의 DB를 가리키는 URL을 그대로 따라가지 않게.
        String url = DATABASE.equals(database)
                ? System.getenv().getOrDefault("POSTGRES_URL", "jdbc:postgresql://127.0.0.1:15432/" + database)
                : "jdbc:postgresql://127.0.0.1:15432/" + database;
        String user = System.getenv("POSTGRES_USER");
        String password = System.getenv("POSTGRES_PASSWORD");
        if (user == null || password == null) {
            throw new IllegalStateException("POSTGRES_USER·POSTGRES_PASSWORD 환경 변수가 없다 (deploy/compose/README.md)");
        }
        PGSimpleDataSource dataSource = new PGSimpleDataSource();
        dataSource.setUrl(url);
        dataSource.setUser(user);
        dataSource.setPassword(password);
        return dataSource;
    }

    /** 루프백 시험 수신기를 쓰려고 주소 규칙을 연다. 재시도 간격을 짧게 둔다. */
    static Alerting open(DataSource dataSource, Clock clock, ConsoleChannel console) {
        return Alerting.start(dataSource, new AuditLog(dataSource),
                new Alerting.Settings(BuiltinRules.parse(BUILTIN), SecretBox.ephemeral(), console,
                        OperatorDirectory.development(), Optional.of("https://console.example.test"))
                        // 룰 저장이 applies_to 이름을 코드표에서 확인한다(H36) — 시험 룰이 쓰는 NGFW·IPS를 안다.
                        .withDeviceTypeCodes(PeriodicFixture.CODES),
                clock, address -> true, List.of(Duration.ofMillis(100), Duration.ofMillis(100), Duration.ofMillis(100)));
    }

    /** 손으로 돌리는 시계(억제 창 15분을 기다리지 않으려고). */
    static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now;

        MutableClock(Instant start) {
            this.now = new AtomicReference<>(start);
        }

        void advance(Duration duration) {
            now.updateAndGet(instant -> instant.plus(duration));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    }

    /** 발동 하나(JSON). */
    static String firing(String id, String kind, String ruleId, String scopeId, String groupValue, long count,
            Instant at) {
        String groups = groupValue == null ? "[]"
                : "[{\"field\":\"src_ip\",\"value\":\"" + groupValue + "\"}]";
        return "{\"firing_id\":\"" + id + "\",\"kind\":\"" + kind + "\",\"rule_id\":\"" + ruleId + "\","
                + "\"rule_version\":1,\"tenant_id\":0,\"scope_id\":\"" + scopeId + "\",\"group_values\":" + groups
                + ",\"count\":" + count + ",\"first_recv_time\":\"" + at + "\",\"last_recv_time\":\"" + at + "\","
                + "\"evaluated_at\":\"" + at + "\"}";
    }

    static String batch(String... firings) {
        return "{\"process\":\"realtime\",\"sent_at\":\"2026-12-21T00:00:00Z\",\"rule_revision\":1,\"firings\":["
                + String.join(",", firings) + "]}";
    }

    /** 응답 본문 JSON. */
    static JsonObject json(AlertingApi.Response response) {
        try {
            return (JsonObject) Json.parse(response.body());
        } catch (dev.clipsplatform.data.query.json.JsonParseException e) {
            throw new AssertionError("응답이 JSON이 아니다: " + response.body(), e);
        }
    }

    static List<String> outcomes(AlertingApi.Response response) {
        JsonArray results = Fields.array(json(response), "results").orElseThrow();
        return results.items().stream().map(item -> Fields.text((JsonObject) item, "outcome").orElseThrow()).toList();
    }

    static Optional<String> alertId(AlertingApi.Response response, int index) {
        JsonArray results = Fields.array(json(response), "results").orElseThrow();
        return Fields.text((JsonObject) results.get(index), "alert_id");
    }

    static AlertingApi.Response call(Alerting alerting, String method, String path, String body) {
        return call(alerting, method, path, Map.of(), body, Operator.development());
    }

    static AlertingApi.Response call(Alerting alerting, String method, String path, Map<String, List<String>> query,
            String body, Operator operator) {
        return alerting.api().handle(method, path, query, Optional.of("req-test"), body, operator);
    }

    static AlertingApi.Response fire(Alerting alerting, String... firings) {
        return alerting.api().handleInternal("POST", "/internal/alerting/firings", Optional.empty(), batch(firings));
    }
}
