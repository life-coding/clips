package dev.clipsplatform.bootstrap;

// 침해 확인 흐름의 끝에서 끝(작업 H34, core-flow CORE): 로그 적재(ClickHouse) → 룰 발동(주기 룰은 서버가 ClickHouse에 묻고, 실시간 룰은
// realtime 대신 내부 경로로 발동을 넣는다) → 알람 목록·상세 → 근거 로그 통계·검색 → 맥락(같은 출발지의 허용) → 앞뒤 로그.
// 알람 화면(web poc-console alerts/AlertPanel·LogPanel)이 부르는 API를 그 순서·그 본문 모양으로 부르고 결과가 비지 않음을 본다.
// 고치기 전에는 근거 조건의 src_ip·dst_port가 string 리터럴이라 근거 통계·검색이 400(field-type-mismatch)이었다(#342).
//
// DB는 ClickHouse·PostgreSQL 모두 clips_h34만 쓴다(AGENTS.md §6). 표·스키마를 지우고 만든다. 접속 정보는 환경 변수로만 받는다.
// 태그 alerting-e2e라 `test`·다른 통합 태스크에서는 빠지고 `alertingE2eTest`에서만 돈다.
//
// H35: 장비 유형(applies_to)이 운영 조립에서 실제로 이어지는지 — 방화벽 전용 룰이 IPS 로그로 발동하지 않고(주기), 실시간 룰 스냅샷이
// 장비 유형 코드를 싣고, 근거 건수가 발동 건수와 같다. 장비 유형 코드는 콘텐츠 코드표(schema/dictionaries/device-type.json)의 값이다.
//
// H36: 사용자 정의 장비 유형을 폐기·다시 등록하면 알람 룰 리비전이 올라 스냅샷이 바로 바뀐다(수신 설정 캐시 → 알람 리비전). 코드표에 없는
// 이름의 룰은 저장부터 422다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import dev.clipsplatform.platform.internalauth.InternalToken;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.store.clickhouse.ddl.ClickHouseDdl;
import dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout;
import dev.clipsplatform.data.store.clickhouse.http.ClickHouseConnection;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("alerting-e2e")
class AlertEvidenceE2eIT {

    private static final String DATABASE = "clips_h34";

    /** 주기 평가(10초 간격) + 작업 실행기 폴링이 여러 번 돌 시간. */
    private static final Duration WAIT = Duration.ofSeconds(60);

    /**
     * 장비 7에서 10.0.0.1 → 192.0.2.10:443 차단 4건(발동할 키)과 같은 키의 허용 1건(맥락의 "드문 처분"), 임계 아래의 다른 키들:
     * 10.0.0.2(2건), 10.0.0.1 → :80(1건), 장비 8의 10.0.0.1 → :443(1건). 값은 상수이고 외부 입력이 없다. 수신 시각은 지금 기준 몇 분 전이다.
     */
    private static final String INSERT = """
            INSERT INTO log_traffic (journal_stream, journal_offset, event_time, recv_time, tenant_id, site_id,
                device_id, device_type, module_id, schema_version, flags, action, src_ip, dst_ip, dst_port, raw)
            SELECT 'h34-e2e', number, now64(6) - INTERVAL (180 - number) SECOND,
                now64(6) - INTERVAL (180 - number) SECOND, 0, 1,
                if(number = 8, 8, 7), 0, 0, 1, 0,
                if(number = 4, 'allow', 'deny'),
                toIPv6(if(number IN (5, 6), '10.0.0.2', '10.0.0.1')),
                toIPv6('192.0.2.10'),
                if(number = 7, 80, 443),
                concat('h34 e2e row ', toString(number))
            FROM numbers(9)""";

    /** 콘텐츠 코드표의 방화벽·침입방지 코드(schema/dictionaries/device-type.json). 시험이 기대하는 값이다. */
    private static final long NGFW = 1;
    private static final long IPS = 5;

    /**
     * H35 행: 같은 출발지 10.0.5.1의 {@code drop} — 방화벽 장비 20에서 2건, IPS 장비 21에서 3건. H34 룰은 {@code deny}만 세므로 겹치지
     * 않는다. 값은 상수다.
     */
    private static final String INSERT_DEVICE_TYPES = """
            INSERT INTO log_traffic (journal_stream, journal_offset, event_time, recv_time, tenant_id, site_id,
                device_id, device_type, module_id, schema_version, flags, action, src_ip, dst_ip, dst_port, raw)
            SELECT 'h35-e2e', number, now64(6) - INTERVAL (170 - number) SECOND,
                now64(6) - INTERVAL (170 - number) SECOND, 0, 1,
                if(number < 2, 20, 21), if(number < 2, %d, %d), 0, 1, 0,
                'drop', toIPv6('10.0.5.1'), toIPv6('192.0.2.20'), 8443,
                concat('h35 e2e row ', toString(number))
            FROM numbers(5)""".formatted(NGFW, IPS);

    private static ClickHouseConnection clickhouse;
    private static ServerApplication server;
    /** 기동 직후, 어떤 시험도 룰을 바꾸기 전의 알람 룰 리비전(새 DB라 기동 전은 0이다). */
    private static long startupRevision;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null) {
            throw new IllegalStateException(name + " 환경 변수가 없다 (deploy/compose/README.md)");
        }
        return value;
    }

    private static String postgresUrl() {
        return System.getenv().getOrDefault("POSTGRES_URL", "jdbc:postgresql://127.0.0.1:15432/" + DATABASE);
    }

    @BeforeAll
    static void setUp() throws Exception {
        String chUrl = System.getenv().getOrDefault("CLICKHOUSE_URL", "http://127.0.0.1:18123");
        clickhouse = new ClickHouseConnection(chUrl, DATABASE, required("CLICKHOUSE_USER"),
                required("CLICKHOUSE_PASSWORD"), Duration.ofSeconds(5), Duration.ofSeconds(60));
        ClickHouseDdl ddl = new ClickHouseDdl(StorageLayout.load());
        for (String statement : ddl.dropStatements()) {
            clickhouse.execute(statement);
        }
        for (String statement : ddl.createStatements()) {
            clickhouse.execute(statement);
        }
        clickhouse.execute(INSERT);
        clickhouse.execute(INSERT_DEVICE_TYPES);

        try (Connection connection = DriverManager.getConnection(postgresUrl(), required("POSTGRES_USER"),
                required("POSTGRES_PASSWORD")); Statement statement = connection.createStatement()) {
            if (!DATABASE.equals(connection.getCatalog())) {
                throw new IllegalStateException("통합 테스트는 " + DATABASE + "에만 붙는다: " + connection.getCatalog());
            }
            for (String schema : List.of("platform", "data", "device")) {
                statement.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            }
        }

        Map<String, String> values = new HashMap<>();
        values.put(ServerConfig.HTTP_PORT, "0");
        values.put(ServerConfig.HTTP_INTERNAL_PORT, "0");
        values.put(ServerConfig.ENGINES, "clickhouse");
        values.put("data.store.clickhouse.url", chUrl);
        values.put("data.store.clickhouse.database", DATABASE);
        values.put("data.store.clickhouse.user", required("CLICKHOUSE_USER"));
        values.put(ServerConfig.OPS_TARGETS, "");
        values.put(ServerConfig.OPS_LOADGEN_URL, "");
        values.put(ServerConfig.DB_URL, postgresUrl());
        values.put(ServerConfig.DB_USER, required("POSTGRES_USER"));
        // 근거 흐름만 본다. 인증은 AccessHttpIT가 본다(작업 P3). 1회용 비밀번호 파일은 작업 디렉터리에 남기지 않는다.
        values.put(ServerConfig.IAM_DEVELOPMENT_NO_AUTH, "true");
        values.put(ServerConfig.IAM_INITIAL_PASSWORD_FILE, Files.createTempDirectory("iam").resolve("initial")
                .toString());
        server = ServerApplication.start(ServerConfig.from(values, Map.of(
                "DATA_STORE_CLICKHOUSE_PASSWORD", required("CLICKHOUSE_PASSWORD"),
                "PLATFORM_DB_POSTGRESQL_PASSWORD", required("POSTGRES_PASSWORD"))), List.of(), System.nanoTime());
        startupRevision = awaitStartupRevision();
    }

    /** 기동 통지(장비 유형 코드표 → 알람 룰 리비전)는 감시 스레드가 하므로 잠시 기다린다. 오지 않으면 0이다. */
    private static long awaitStartupRevision() throws Exception {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        HttpResponse<String> snapshot = client.send(HttpRequest.newBuilder(
                internal("/internal/alerting/rules/snapshot?since=0&wait=10")).header(InternalToken.HEADER, InternalToken.DEVELOPMENT_DEFAULT).timeout(Duration.ofSeconds(20)).build(),
                HttpResponse.BodyHandlers.ofString());
        return snapshot.statusCode() == 200 ? Fixture.number(Fixture.parse(snapshot.body()), "/revision") : 0;
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (server != null) {
            server.close();
        }
        if (clickhouse != null) {
            for (String statement : new ClickHouseDdl(StorageLayout.load()).dropStatements()) {
                clickhouse.execute(statement);
            }
        }
    }

    @Test
    void periodicAlarmEvidenceLogsAreNotEmptyAlongTheScreenFlow() throws Exception {
        // 창 20분 → 주기 룰(AL-D22). 대상 장비, 묶음 키 = 출발지 IP(ip) + 목적지 포트(int32).
        String ruleId = createRule("{\"title\":\"H34 주기 대량 차단\",\"applies_to\":\"*\",\"scope\":\"device\","
                + "\"severity\":\"high\",\"filter\":" + DENY + ",\"threshold\":{\"window\":\"20m\",\"count_gte\":3},"
                + "\"group_by\":[\"src_ip\",\"dst_port\"],\"evaluate_every\":\"10s\"}", "periodic");

        JsonObject alert = waitForAlert(ruleId);
        assertEquals("7", Fixture.text(alert, "/scope_id"));
        assertEquals(4, Fixture.number(alert, "/count"));
        checkScreenFlow(Fixture.text(alert, "/id"));
    }

    @Test
    void realtimeAlarmEvidenceLogsAreNotEmptyAlongTheScreenFlow() throws Exception {
        // 창 1분 → 실시간 룰. realtime 엔진 대신 내부 경로로 발동을 넣는다 — 묶음 키 값은 realtime-alerting.md대로 문자열이다.
        String ruleId = createRule("{\"title\":\"H34 실시간 대량 차단\",\"applies_to\":\"*\",\"scope\":\"device\","
                + "\"severity\":\"high\",\"filter\":" + DENY + ",\"threshold\":{\"window\":\"1m\",\"count_gte\":3},"
                + "\"group_by\":[\"src_ip\",\"dst_port\"]}", "realtime");
        Instant last = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        Instant first = last.minus(Duration.ofMinutes(5));
        String firing = "{\"firing_id\":\"h34-rt-1\",\"kind\":\"fire\",\"rule_id\":\"" + ruleId + "\","
                + "\"rule_version\":1,\"tenant_id\":0,\"scope_id\":\"7\",\"group_values\":["
                + "{\"field\":\"src_ip\",\"value\":\"10.0.0.1\"},{\"field\":\"dst_port\",\"value\":\"443\"}],"
                + "\"count\":4,\"first_recv_time\":\"" + first + "\",\"last_recv_time\":\"" + last + "\","
                + "\"evaluated_at\":\"" + last + "\"}";
        HttpResponse<String> fired = send("POST", internal("/internal/alerting/firings"),
                "{\"process\":\"realtime\",\"sent_at\":\"" + last + "\",\"rule_revision\":1,\"firings\":[" + firing
                        + "]}");
        assertEquals(200, fired.statusCode(), fired.body());

        JsonObject alert = waitForAlert(ruleId);
        checkScreenFlow(Fixture.text(alert, "/id"));
    }

    @Test
    void periodicFirewallOnlyRuleIgnoresIpsLogsAndEvidenceMatchesCount() throws Exception {
        // 장비별로 세는 방화벽 전용 주기 룰: IPS 장비 21(3건)은 대상이 아니다 — 장비 유형이 질의에 빠지면 장비 21 알람도 생긴다.
        String ruleId = createRule("{\"title\":\"H35 방화벽 전용 주기\",\"applies_to\":[\"NGFW\"],\"scope\":\"device\","
                + "\"severity\":\"high\",\"filter\":" + DROP + ",\"threshold\":{\"window\":\"20m\",\"count_gte\":2},"
                + "\"group_by\":[\"src_ip\"],\"evaluate_every\":\"10s\"}", "periodic");
        JsonObject alert = waitForAlert(ruleId);
        assertEquals("20", Fixture.text(alert, "/scope_id"), "방화벽 장비만 발동한다");
        assertEquals(2, Fixture.number(alert, "/count"));
        assertEvidenceCount(Fixture.text(alert, "/id"), 2);
    }

    @Test
    void realtimeSnapshotCarriesDeviceTypeCodesAndEvidenceMatchesCount() throws Exception {
        // 실시간 룰 스냅샷(R1)이 applies_to를 코드로 싣는다 — 전에는 조립이 코드표를 잇지 않아 이 룰이 빠졌다(excluded).
        String ruleId = createRule("{\"title\":\"H35 방화벽 전용 실시간\",\"applies_to\":[\"NGFW\"],"
                + "\"scope\":\"tenant\",\"severity\":\"high\",\"filter\":" + DROP + ",\"threshold\":{\"window\":\"1m\","
                + "\"count_gte\":2},\"group_by\":[\"src_ip\"]}", "realtime");
        JsonObject snapshot = snapshotWith(ruleId);
        assertEquals(List.of(NGFW), deviceTypeCodes(snapshot, ruleId), snapshot.toJson());
        assertEquals(List.of(IPS), deviceTypeCodes(snapshot, "ips.high_severity_attack"), "기본 IPS 룰도 코드로 실린다");

        // realtime이 방화벽 2건을 셌다고 발동을 넣는다. 테넌트 대상이라 근거에 장비 유형이 빠지면 IPS 3건까지 5건이 보인다.
        Instant last = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        Instant first = last.minus(Duration.ofMinutes(5));
        String firing = "{\"firing_id\":\"h35-rt-1\",\"kind\":\"fire\",\"rule_id\":\"" + ruleId + "\","
                + "\"rule_version\":1,\"tenant_id\":0,\"scope_id\":\"0\",\"group_values\":["
                + "{\"field\":\"src_ip\",\"value\":\"10.0.5.1\"}],"
                + "\"count\":2,\"first_recv_time\":\"" + first + "\",\"last_recv_time\":\"" + last + "\","
                + "\"evaluated_at\":\"" + last + "\"}";
        HttpResponse<String> fired = send("POST", internal("/internal/alerting/firings"),
                "{\"process\":\"realtime\",\"sent_at\":\"" + last + "\",\"rule_revision\":1,\"firings\":[" + firing
                        + "]}");
        assertEquals(200, fired.statusCode(), fired.body());
        JsonObject alert = waitForAlert(ruleId);
        assertEvidenceCount(Fixture.text(alert, "/id"), 2);
    }

    @Test
    void serverStartupRaisesRuleRevisionOnce() {
        // lead 2026-12-22: 장비 유형 저장 직후·리비전 올리기 전에 죽은 틈을 메우려 기동 때 한 번 올린다. 새 DB의 리비전은 0이고
        // 기동 중에 룰을 바꾸는 것은 없다 — 1이면 기동 통지다.
        assertEquals(1, startupRevision, "기동 때 알람 룰 리비전이 한 번 오른다");
    }

    @Test
    void customDeviceTypeChangesReachTheRealtimeSnapshot() throws Exception {
        HttpResponse<String> unknown = send("POST", api("/api/v1/alert-rules"), realtimeRule("[\"H36_GW\"]"));
        assertEquals(422, unknown.statusCode(), "코드표에 없는 이름은 저장하지 않는다: " + unknown.body());
        assertTrue(unknown.body().contains("data.alerting.rule-rejected"), unknown.body());

        long first = createDeviceType("h36-gw");
        String ruleId = createRule(realtimeRule("[\"H36_GW\"]"), "realtime");
        JsonObject loaded = snapshotWith(ruleId);
        assertEquals(List.of(first), deviceTypeCodes(loaded, ruleId), "이름은 -와 _를 같은 글자로 본다");

        // 폐기 → 리비전이 오르고 룰이 빠진다(다음 룰 변경을 기다리지 않는다). 스냅샷은 리비전으로 캐시하므로 내용이 바뀐 것 자체가
        // 리비전이 오른 증거다.
        long revision = Fixture.number(loaded, "/revision");
        assertEquals(204, send("DELETE", api("/api/v1/device-types/" + first), null).statusCode());
        JsonObject retired = snapshotUntil(revision, body -> ruleCodes(body, ruleId).isEmpty());
        assertTrue(Fixture.number(retired, "/revision") > revision);

        // 같은 이름을 다시 등록 → 새 코드로 다시 실린다(룰보다 나중에 생긴 유형 — H35 남은 문제 1).
        long second = createDeviceType("H36_GW");
        assertTrue(second != first, "코드는 다시 쓰지 않는다");
        snapshotUntil(Fixture.number(retired, "/revision"),
                body -> ruleCodes(body, ruleId).equals(Optional.of(List.of(second))));
    }

    private static String realtimeRule(String appliesTo) {
        return "{\"title\":\"H36 사용자 정의 유형 실시간\",\"applies_to\":" + appliesTo + ",\"scope\":\"tenant\","
                + "\"severity\":\"high\",\"filter\":" + DROP + ",\"threshold\":{\"window\":\"1m\",\"count_gte\":2}}";
    }

    private long createDeviceType(String name) throws Exception {
        HttpResponse<String> created = send("POST", api("/api/v1/device-types"),
                "{\"name\":\"" + name + "\",\"display_name\":\"H36 게이트웨이\"}");
        assertEquals(201, created.statusCode(), created.body());
        return Fixture.number(Fixture.parse(created.body()), "/code");
    }

    /**
     * 룰 {@code ruleId}가 실린 첫 스냅샷. 룰 저장 직후 {@code since} 없이 한 번만 읽으면 안 된다: server는 리비전 신호를 PostgreSQL
     * 알림(LISTEN/NOTIFY, RuleRevisionWatcher)으로 비동기로 올리고, 신호가 오르기 전에는 캐시한 옛 리비전의 스냅샷(이 룰이 없다)을
     * 준다 — CI에서 이 차이로 흔들렸다(run 51832683170). 그래서 이 룰이 보일 때까지 long-poll로 기다린다.
     */
    private JsonObject snapshotWith(String ruleId) throws Exception {
        return snapshotUntil(0, body -> ruleCodes(body, ruleId).isPresent());
    }

    /**
     * {@code since}보다 새 스냅샷 중 {@code expected}를 만족하는 것(long-poll을 되풀이한다). 장비 유형 변경 → 캐시 갱신 → 리비전 올림이
     * 비동기라 기다린다. 앞선 등록의 늦은 리비전 올림이 먼저 올 수 있어 첫 새 스냅샷만 보지 않는다.
     */
    private JsonObject snapshotUntil(long since, java.util.function.Predicate<JsonObject> expected) throws Exception {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(20));
        long known = since;
        while (Instant.now().isBefore(deadline)) {
            HttpResponse<String> next = send("GET",
                    internal("/internal/alerting/rules/snapshot?since=" + known + "&wait=5"), null);
            if (next.statusCode() == 200) {
                JsonObject body = Fixture.parse(next.body());
                if (expected.test(body)) {
                    return body;
                }
                known = Fixture.number(body, "/revision");
            } else {
                assertEquals(304, next.statusCode(), next.body());
            }
        }
        throw new AssertionError("기다린 변경(룰 저장·장비 유형 변경)이 스냅샷에 닿지 않았다(알람 룰 리비전 " + known + ")");
    }

    /** 스냅샷에서 그 룰의 코드. 룰이 없으면 빈 값. */
    private static Optional<List<Long>> ruleCodes(JsonObject snapshot, String ruleId) {
        for (Json item : ((JsonArray) Fixture.at(snapshot, "/rules")).items()) {
            if (ruleId.equals(Fixture.text((JsonObject) item, "/rule_id"))) {
                return Optional.of(deviceTypeCodes(snapshot, ruleId));
            }
        }
        return Optional.empty();
    }

    private static List<Long> deviceTypeCodes(JsonObject snapshot, String ruleId) {
        for (Json item : ((JsonArray) Fixture.at(snapshot, "/rules")).items()) {
            JsonObject rule = (JsonObject) item;
            if (ruleId.equals(Fixture.text(rule, "/rule_id"))) {
                JsonArray codes = (JsonArray) Fixture.at(rule, "/device_type_codes");
                return codes.items().stream().map(code -> Long.parseLong(code.toJson())).toList();
            }
        }
        throw new AssertionError("스냅샷에 룰이 없다(장비 유형을 풀지 못해 빠졌다): " + ruleId);
    }

    /** 상세의 근거 조건·기간으로 센 건수가 알람 건수와 같다(AlertEvidence, H35). */
    private void assertEvidenceCount(String alertId, long expected) throws Exception {
        HttpResponse<String> detailResponse = send("GET", api("/api/v1/alerts/" + alertId), null);
        assertEquals(200, detailResponse.statusCode(), detailResponse.body());
        JsonObject detail = Fixture.parse(detailResponse.body());
        String evidence = Fixture.at(detail, "/evidence/filter").toJson();
        assertTrue(evidence.contains("\"device_type\""), "근거 조건에 장비 유형이 있다: " + evidence);
        String range = "{\"from\":\"" + Fixture.text(detail, "/evidence/time_range/from") + "\",\"to\":\""
                + Fixture.text(detail, "/evidence/time_range/to") + "\",\"field\":\"recv_time\"}";
        JsonObject rows = search(evidence, range, "recv_time", "desc", 50);
        assertEquals(expected, Fixture.size(rows, "/rows"), rows.toJson());
        assertEquals(expected, Fixture.number(detail, "/count"), "근거 건수 = 발동 건수");
    }

    private static final String DROP = "{\"op\":\"eq\",\"field\":\"action\",\"value\":{\"type\":\"string\","
            + "\"value\":\"drop\"}}";

    private static final String DENY = "{\"op\":\"eq\",\"field\":\"action\",\"value\":{\"type\":\"string\","
            + "\"value\":\"deny\"}}";

    private String createRule(String body, String expectedKind) throws Exception {
        HttpResponse<String> created = send("POST", api("/api/v1/alert-rules"), body);
        assertEquals(201, created.statusCode(), created.body());
        JsonObject rule = Fixture.parse(created.body());
        assertEquals(expectedKind, Fixture.text(rule, "/kind"));
        return Fixture.text(rule, "/id");
    }

    /** 알람 목록(화면의 첫 칸)에서 이 룰의 알람 하나가 보일 때까지. */
    private JsonObject waitForAlert(String ruleId) throws Exception {
        Instant deadline = Instant.now().plus(WAIT);
        while (true) {
            HttpResponse<String> list = send("GET", api("/api/v1/alerts?rule_id=" + ruleId), null);
            assertEquals(200, list.statusCode(), list.body());
            JsonObject body = Fixture.parse(list.body());
            if (Fixture.size(body, "/alerts") > 0) {
                assertEquals(1, Fixture.size(body, "/alerts"), list.body());
                return (JsonObject) Fixture.at(body, "/alerts/0");
            }
            if (Instant.now().isAfter(deadline)) {
                throw new AssertionError("알람이 생기지 않았다: " + list.body());
            }
            Thread.sleep(500);
        }
    }

    /** 상세 → 근거(AlertPanel 요약·근거 탭) → 맥락(드문 처분) → 앞뒤(LogPanel 같은 장비). */
    private void checkScreenFlow(String alertId) throws Exception {
        HttpResponse<String> detailResponse = send("GET", api("/api/v1/alerts/" + alertId), null);
        assertEquals(200, detailResponse.statusCode(), detailResponse.body());
        JsonObject detail = Fixture.parse(detailResponse.body());
        Json evidence = Fixture.at(detail, "/evidence/filter");
        assertTrue(evidence instanceof JsonObject, "로그 룰 알람은 근거 조건이 있다: " + detailResponse.body());
        String from = Fixture.text(detail, "/evidence/time_range/from");
        String to = Fixture.text(detail, "/evidence/time_range/to");
        String range = "{\"from\":\"" + from + "\",\"to\":\"" + to + "\",\"field\":\"recv_time\"}";

        // 요약: 처분별 건수 — 발동한 키의 차단 4건만.
        JsonObject actions = stats(evidence.toJson(), range, "{\"kind\":\"group_by\",\"fields\":[\"action\"],"
                + "\"metrics\":[{\"op\":\"count\",\"alias\":\"n\"}],\"sort\":[{\"key\":\"n\",\"order\":\"desc\"}],"
                + "\"limit\":10}");
        assertEquals(1, Fixture.size(actions, "/result/rows"), actions.toJson());
        assertEquals("deny", Fixture.text(actions, "/result/rows/0/0"));
        assertEquals(4, Fixture.number(actions, "/result/rows/0/1"));
        // 요약: 목적지·포트, 분당 그림.
        JsonObject targets = stats(evidence.toJson(), range, "{\"kind\":\"group_by\",\"fields\":[\"dst_ip\","
                + "\"dst_port\"],\"metrics\":[{\"op\":\"count\",\"alias\":\"n\"}],\"limit\":200}");
        assertEquals(1, Fixture.size(targets, "/result/rows"), targets.toJson());
        JsonObject series = stats(evidence.toJson(), range, "{\"kind\":\"time_series\",\"interval\":\"1m\","
                + "\"metrics\":[{\"op\":\"count\",\"alias\":\"n\"}]}");
        assertEquals(4, sumLastColumn(series), series.toJson());

        // 근거 로그 줄.
        JsonObject evidenceRows = search(evidence.toJson(), range, "recv_time", "desc", 50);
        assertEquals(4, Fixture.size(evidenceRows, "/rows"), evidenceRows.toJson());

        // 맥락: 대상 + 묶음 키 값(룰 조건 없이) — 같은 출발지의 허용이 보여야 한다(model.ts contextFilter, 화면이 타입을 붙인다).
        String context = "{\"op\":\"and\",\"nodes\":[" + eq("device_id", "int64", "7") + "," + eq("src_ip", "ip",
                "\"10.0.0.1\"") + "," + eq("dst_port", "int64", "443") + "]}";
        JsonObject contextActions = stats(context, range, "{\"kind\":\"group_by\",\"fields\":[\"action\"],"
                + "\"metrics\":[{\"op\":\"count\",\"alias\":\"n\"}],\"limit\":10}");
        assertEquals(2, Fixture.size(contextActions, "/result/rows"), contextActions.toJson());
        JsonObject rare = search("{\"op\":\"and\",\"nodes\":[" + context + "," + eq("action", "string", "\"allow\"")
                + "]}", range, "recv_time", "desc", 2);
        assertEquals(1, Fixture.size(rare, "/rows"), rare.toJson());

        // 앞뒤 로그(같은 장비): 근거 줄 하나를 기준으로 앞 5건·뒤 8건(LogPanel AROUND + 여유).
        String at = Fixture.text(evidenceRows, "/rows/1/fields/event_time");
        Instant atInstant = Instant.parse(at);
        String sameDevice = eq("device_id", "int64", "7");
        JsonObject before = search(sameDevice, "{\"from\":\"" + atInstant.minus(Duration.ofHours(1)) + "\",\"to\":\""
                + at + "\"}", "event_time", "desc", 5);
        JsonObject after = search(sameDevice, "{\"from\":\"" + at + "\",\"to\":\"" + atInstant.plus(Duration.ofHours(1))
                + "\"}", "event_time", "asc", 8);
        assertTrue(Fixture.size(before, "/rows") > 0, before.toJson());
        assertTrue(Fixture.size(after, "/rows") > 0, after.toJson());
    }

    private static String eq(String field, String type, String jsonValue) {
        return "{\"op\":\"eq\",\"field\":\"" + field + "\",\"value\":{\"type\":\"" + type + "\",\"value\":" + jsonValue
                + "}}";
    }

    private JsonObject stats(String filter, String range, String aggregation) throws Exception {
        HttpResponse<String> response = send("POST", api("/api/v1/stats/query"), "{\"ir\":{\"version\":\"v0\","
                + "\"time_range\":" + range + ",\"filter\":" + filter + ",\"aggregation\":" + aggregation + "}}");
        assertEquals(200, response.statusCode(), response.body());
        return Fixture.parse(response.body());
    }

    private JsonObject search(String filter, String range, String sortField, String order, int limit)
            throws Exception {
        HttpResponse<String> response = send("POST", api("/api/v1/logs/search"), "{\"ir\":{\"version\":\"v0\","
                + "\"time_range\":" + range + ",\"filter\":" + filter + ",\"sort\":[{\"field\":\"" + sortField
                + "\",\"order\":\"" + order + "\"}],\"limit\":" + limit + "}}");
        assertEquals(200, response.statusCode(), response.body());
        return Fixture.parse(response.body());
    }

    private static long sumLastColumn(JsonObject stats) {
        long sum = 0;
        JsonArray rows = (JsonArray) Fixture.at(stats, "/result/rows");
        for (Json row : rows.items()) {
            JsonArray cells = (JsonArray) row;
            sum += Fixture.number(cells, "/" + (cells.size() - 1));
        }
        return sum;
    }

    private static URI api(String path) {
        return URI.create("http://127.0.0.1:" + server.port() + path);
    }

    private static URI internal(String path) {
        return URI.create("http://127.0.0.1:" + server.internalPort().orElseThrow() + path);
    }

    private HttpResponse<String> send(String method, URI uri, String body) throws Exception {
        // 내부 포트 호출에는 개발 기본 토큰을 붙인다(FX10). 공개 API는 이 헤더를 보지 않는다.
        HttpRequest.Builder request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json").header(InternalToken.HEADER, InternalToken.DEVELOPMENT_DEFAULT);
        request.method(method, Optional.ofNullable(body).map(HttpRequest.BodyPublishers::ofString)
                .orElse(HttpRequest.BodyPublishers.noBody()));
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
