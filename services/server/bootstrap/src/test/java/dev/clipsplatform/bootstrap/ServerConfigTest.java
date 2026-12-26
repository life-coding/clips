package dev.clipsplatform.bootstrap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.app.visibility.ops.OpsSettings;
import dev.clipsplatform.data.query.QueryLimits;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ServerConfigTest {

    /** 명백한 가짜 값이다(docs/coding-rules.md §3.4). */
    private static final String FAKE_PASSWORD = "dev-not-a-real-password";

    @Test
    @DisplayName("기본값: 루프백 8080, clickhouse·lucene 순서, 기본 상한")
    void defaults() {
        ServerConfig config = ServerConfig.from(Map.of(), Map.of());
        assertEquals("127.0.0.1", config.http().host());
        assertEquals(8080, config.http().port());
        assertEquals(List.of("clickhouse", "lucene"), config.engines());
        assertEquals(QueryLimits.defaults(), config.limits());
    }

    @Test
    @DisplayName("환경 변수가 파일보다 우선한다")
    void environmentOverridesFile() {
        ServerConfig config = ServerConfig.from(
                Map.of(ServerConfig.HTTP_PORT, "9000", ServerConfig.ENGINES, "lucene"),
                Map.of("PLATFORM_HTTP_PORT", "9100", "DATA_QUERY_LIMITS_TIMEOUT", "30s"));
        assertEquals(9100, config.http().port());
        assertEquals(List.of("lucene"), config.engines());
        assertEquals(Duration.ofSeconds(30), config.limits().timeout());
    }

    @Test
    @DisplayName("비밀번호는 파일에 있으면 시작을 거절하고, 환경 변수로만 받는다")
    void passwordOnlyFromEnvironment() {
        IllegalArgumentException rejected = assertThrows(IllegalArgumentException.class, () -> ServerConfig.from(
                Map.of(ServerConfig.CLICKHOUSE_PASSWORD_KEY, FAKE_PASSWORD), Map.of()));
        assertFalse(rejected.getMessage().contains(FAKE_PASSWORD));
        assertTrue(rejected.getMessage().contains("DATA_STORE_CLICKHOUSE_PASSWORD"));

        ServerConfig config = ServerConfig.from(Map.of(), Map.of("DATA_STORE_CLICKHOUSE_PASSWORD", FAKE_PASSWORD));
        assertEquals(FAKE_PASSWORD, config.storeProperties().get(ServerConfig.CLICKHOUSE_PASSWORD_KEY));
        assertFalse(config.toString().contains(FAKE_PASSWORD), "설정 요약에 비밀값이 나온다");
    }

    @Test
    @DisplayName("감사 관리 계정(보관 기간·표 만들기)은 server가 받지 않는다 — 파일 키도 환경 변수도 거절한다(FX5)")
    void auditAdminAccountIsRefused() {
        IllegalArgumentException fromFile = assertThrows(IllegalArgumentException.class, () -> ServerConfig.from(
                Map.of("platform.audit.clickhouse.admin_user", "audit_admin"), Map.of()));
        assertTrue(fromFile.getMessage().contains("clips-audit-upkeep"), fromFile.getMessage());
        IllegalArgumentException fromEnv = assertThrows(IllegalArgumentException.class, () -> ServerConfig.from(
                Map.of(), Map.of("PLATFORM_AUDIT_CLICKHOUSE_ADMIN_PASSWORD", FAKE_PASSWORD)));
        assertFalse(fromEnv.getMessage().contains(FAKE_PASSWORD));
        assertTrue(fromEnv.getMessage().contains("clips-audit-upkeep"), fromEnv.getMessage());
    }

    @Test
    @DisplayName("알람 비밀 값 키(H30)는 환경 변수로만, 32바이트 Base64만 받고 메시지에 키를 넣지 않는다")
    void alertingSecretKey() {
        String key = java.util.Base64.getEncoder().encodeToString(new byte[32]);
        assertThrows(IllegalArgumentException.class,
                () -> ServerConfig.from(Map.of(ServerConfig.ALERTING_SECRET_KEY, key), Map.of()));
        ServerConfig config = ServerConfig.from(Map.of(ServerConfig.HTTP_PUBLIC_URL, "https://console.example.test/"),
                Map.of("DATA_ALERTING_SECRET_KEY", key));
        assertEquals(java.util.Optional.of(key), config.alerting().secretKey());
        assertEquals(java.util.Optional.of("https://console.example.test"), config.alerting().publicUrl());
        assertFalse(config.alerting().toString().contains(key));
        String shortKey = java.util.Base64.getEncoder().encodeToString(new byte[16]);
        IllegalArgumentException rejected = assertThrows(IllegalArgumentException.class,
                () -> ServerConfig.from(Map.of(), Map.of("DATA_ALERTING_SECRET_KEY", shortKey)));
        assertFalse(rejected.getMessage().contains(shortKey));
        assertThrows(IllegalArgumentException.class,
                () -> ServerConfig.from(Map.of(ServerConfig.HTTP_PUBLIC_URL, "ftp://x"), Map.of()));
    }

    @Test
    @DisplayName("파일의 저장소 키도 환경 변수로 덮어쓴다")
    void storeKeysFromFileCanBeOverridden() {
        ServerConfig config = ServerConfig.from(Map.of("data.store.clickhouse.database", "clips_h"),
                Map.of("DATA_STORE_CLICKHOUSE_DATABASE", "clips_x"));
        assertEquals("clips_x", config.storeProperties().get("data.store.clickhouse.database"));
    }

    @Test
    @DisplayName("bootstrap이 아는 접두어 밑의 모르는 키와 모르는 접두어는 거절한다(오타가 기본값이 되지 않게)")
    void unknownKeysRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> ServerConfig.from(Map.of("platform.http.prot", "1"), Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> ServerConfig.from(Map.of("data.query.limit.max-rows", "1"), Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> ServerConfig.from(Map.of("clips.port", "1"), Map.of()));
    }

    @Test
    @DisplayName("값 검사: 엔진 이름, 중복, 포트 범위, 본문 상한 범위, 기간 꼴, 상한을 끄는 값")
    void valuesValidated() {
        assertThrows(IllegalArgumentException.class,
                () -> ServerConfig.from(Map.of(ServerConfig.ENGINES, "ClickHouse"), Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> ServerConfig.from(Map.of(ServerConfig.ENGINES, "memory,memory"), Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> ServerConfig.from(Map.of(ServerConfig.ENGINES, ""), Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> ServerConfig.from(Map.of(ServerConfig.HTTP_PORT, "70000"), Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> ServerConfig.from(Map.of(ServerConfig.HTTP_MAX_REQUEST_BYTES, "999999999"), Map.of()));
        // 1 MiB 미만은 기동 때 거절한다(data-query.yaml "1 MiB 미만으로 내리지 않는다"). 1 MiB는 받는다.
        assertThrows(IllegalArgumentException.class,
                () -> ServerConfig.from(Map.of(ServerConfig.HTTP_MAX_REQUEST_BYTES, "1048575"), Map.of()));
        assertEquals(1_048_576, ServerConfig.from(Map.of(ServerConfig.HTTP_MAX_REQUEST_BYTES, "1048576"), Map.of())
                .http().maxRequestBytes());
        // S5: 리스너 위임이 없어져 그 시간 상한 키도 없다 — 남은 설정 파일의 옛 키는 오타처럼 거절한다.
        assertThrows(IllegalArgumentException.class,
                () -> ServerConfig.from(Map.of("app.visibility.ops.listeners.timeout", "3s"), Map.of()));
        // 설정 저장소(H9): URL이 없으면 쓰지 않는다. 비밀번호는 파일에 두지 않는다. 상한은 spec 값을 넘지 못한다.
        assertTrue(ServerConfig.from(Map.of(), Map.of()).database().isEmpty());
        ServerConfig withDb = ServerConfig.from(Map.of(ServerConfig.DB_URL, "jdbc:postgresql://127.0.0.1:15432/clips_h9"),
                Map.of("PLATFORM_DB_POSTGRESQL_PASSWORD", "dev-not-a-real-password"));
        ServerConfig.DatabaseSettings database = withDb.database().orElseThrow();
        assertEquals(8081, database.internalPort());
        assertEquals(10_000, database.maxDevices());
        assertEquals(java.time.Duration.ofSeconds(300), database.deviceStaleAfter());
        assertFalse(withDb.toString().contains("dev-not-a-real-password"));
        assertFalse(database.toString().contains("15432"), "접속 정보를 찍지 않는다");
        assertThrows(IllegalArgumentException.class, () -> ServerConfig.from(Map.of(ServerConfig.DB_URL,
                "jdbc:postgresql://x/y", ServerConfig.DB_PASSWORD_KEY, "dev-not-a-real-password"), Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> ServerConfig.from(Map.of(ServerConfig.DB_URL, "postgres://x/y"), Map.of()));
        assertThrows(IllegalArgumentException.class, () -> ServerConfig.from(Map.of(ServerConfig.DB_URL,
                "jdbc:postgresql://x/y", ServerConfig.MAX_DEVICES, "10001"), Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> ServerConfig.from(Map.of(ServerConfig.LIMIT_TIMEOUT, "10 seconds"), Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> ServerConfig.from(Map.of(ServerConfig.LIMIT_MAX_ROWS, "0"), Map.of()));
    }

    @Test
    @DisplayName("설정 파일을 UTF-8 Properties로 읽는다")
    void loadsFile(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("server.properties");
        Files.writeString(file, "# 주석\nplatform.http.port = 8181\ndata.query.engines=memory\n",
                StandardCharsets.UTF_8);
        ServerConfig config = ServerConfig.load(Optional.of(file), Map.of());
        assertEquals(8181, config.http().port());
        assertEquals(List.of("memory"), config.engines());
    }

    @Test
    @DisplayName("저장소의 개발용 설정 파일은 그대로 읽히고 비밀값이 없다")
    void devConfigIsValid() throws IOException {
        ServerConfig config = ServerConfig.load(Optional.of(Path.of("config/server.properties")), Map.of());
        assertEquals("127.0.0.1", config.http().host());
        assertFalse(config.storeProperties().containsKey(ServerConfig.CLICKHOUSE_PASSWORD_KEY));
    }

    @Test
    @DisplayName("운영 API 기본값: ingest·store-lucene 대상, 1초 주기, loggen 9900")
    void opsDefaults() {
        OpsSettings ops = ServerConfig.from(Map.of(), Map.of()).ops();
        assertEquals("[ingest=http://127.0.0.1:9101, store-lucene=http://127.0.0.1:9201]",
                ops.targets().stream().map(t -> t.label() + "=" + t.baseUrl().orElseThrow()).toList().toString());
        assertEquals(Duration.ofSeconds(1), ops.interval());
        assertEquals(Duration.ofMillis(800), ops.scrapeTimeout());
        assertEquals(Optional.of(OpsSettings.DEFAULT_LOADGEN_URL), ops.loadgenUrl());
        assertFalse(ops.loadgenEnabled(), "제품 기본값에서 부하 생성 경로가 켜져 있다(IC-R20)");
    }

    @Test
    @DisplayName("부하 생성 경로는 기본으로 꺼져 있고, 개발 설정 true로만 켜진다. 저장소의 개발 설정 파일도 꺼 둔다")
    void loadgenSwitch() throws IOException {
        assertFalse(ServerConfig.from(Map.of(), Map.of()).ops().loadgenEnabled());
        assertTrue(ServerConfig.from(Map.of(ServerConfig.OPS_LOADGEN_ENABLED, "true"), Map.of()).ops()
                .loadgenEnabled());
        assertTrue(ServerConfig.from(Map.of(), Map.of("APP_VISIBILITY_OPS_LOADGEN_ENABLED", "true")).ops()
                .loadgenEnabled());
        assertFalse(ServerConfig.from(Map.of(ServerConfig.OPS_LOADGEN_ENABLED, "false"), Map.of()).ops()
                .loadgenEnabled());
        assertFalse(ServerConfig.load(Optional.of(Path.of("config/server.properties")), Map.of()).ops()
                .loadgenEnabled());
        for (String wrong : List.of("ture", "TRUE", "1", "yes", "")) {
            assertThrows(IllegalArgumentException.class,
                    () -> ServerConfig.from(Map.of(ServerConfig.OPS_LOADGEN_ENABLED, wrong), Map.of()), wrong);
        }
    }

    @Test
    @DisplayName("운영 API 대상: process/instance=url, 빈 url은 미구성, 빈 loggen 주소는 끔")
    void opsTargets() {
        OpsSettings ops = ServerConfig.from(Map.of(
                ServerConfig.OPS_TARGETS, "ingest/go=http://127.0.0.1:9101, ingest/java=http://127.0.0.1:9102,store-lucene=",
                ServerConfig.OPS_LOADGEN_URL, "",
                ServerConfig.OPS_INTERVAL, "2s"), Map.of("APP_VISIBILITY_OPS_STREAM_MAX_CLIENTS", "3")).ops();
        assertEquals(List.of("ingest/go", "ingest/java", "store-lucene"),
                ops.targets().stream().map(t -> t.label()).toList());
        assertTrue(ops.targets().get(2).baseUrl().isEmpty());
        assertEquals(Optional.empty(), ops.loadgenUrl());
        assertEquals(Duration.ofSeconds(2), ops.interval());
        assertEquals(3, ops.streamMaxClients());
    }

    @Test
    @DisplayName("운영 API 설정 오류는 기동을 거절한다(server 대상, 겹친 이름, http 아닌 주소·경로, 주기보다 긴 상한, 모르는 키)")
    void opsRejects() {
        List<Map<String, String>> wrong = List.of(
                Map.of(ServerConfig.OPS_TARGETS, "server=http://127.0.0.1:8080"),
                Map.of(ServerConfig.OPS_TARGETS, "ingest=http://127.0.0.1:1,ingest=http://127.0.0.1:2"),
                Map.of(ServerConfig.OPS_TARGETS, "ingest=https://127.0.0.1:9101"),
                Map.of(ServerConfig.OPS_TARGETS, "ingest=http://user:pw@127.0.0.1:9101"),
                Map.of(ServerConfig.OPS_TARGETS, "ingest=http://127.0.0.1:9101/x"),
                Map.of(ServerConfig.OPS_TARGETS, "Ingest=http://127.0.0.1:9101"),
                Map.of(ServerConfig.OPS_SCRAPE_TIMEOUT, "2s"),
                Map.of(ServerConfig.OPS_LOADGEN_URL, "ftp://127.0.0.1:21"),
                Map.of("app.visibility.ops.no-such", "1"));
        for (Map<String, String> values : wrong) {
            IllegalArgumentException rejected =
                    assertThrows(IllegalArgumentException.class, () -> ServerConfig.from(values, Map.of()), values.toString());
            assertFalse(rejected.getMessage().contains("pw@"), "주소의 사용자 정보가 오류 문장에 나온다");
        }
    }

    @Test
    @DisplayName("보고서(H38): 기본 영역·시간대 Asia/Seoul, 지역 이름이 아닌 시간대·범위 밖 상한은 거절")
    void reportSettings() {
        ServerConfig.ReportConfig defaults = ServerConfig.from(Map.of(), Map.of()).report();
        assertEquals(java.nio.file.Path.of("./data/report"), defaults.dir());
        assertEquals(java.time.ZoneId.of("Asia/Seoul"), defaults.zone());
        assertEquals(365, defaults.keepDays());
        assertEquals(10L << 20, defaults.attachmentMaxBytes());
        ServerConfig.ReportConfig custom = ServerConfig.from(Map.of("platform.time.zone", "Europe/Berlin",
                "data.report.attachment-max-bytes", "0"), Map.of()).report();
        assertEquals("Europe/Berlin", custom.zone().getId());
        assertEquals(0, custom.attachmentMaxBytes(), "0이면 늘 링크만");
        assertThrows(IllegalArgumentException.class,
                () -> ServerConfig.from(Map.of("platform.time.zone", "+09:00"), Map.of()), "고정 오프셋은 받지 않는다");
        assertThrows(IllegalArgumentException.class,
                () -> ServerConfig.from(Map.of("platform.time.zone", "Mars/Olympus"), Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> ServerConfig.from(Map.of("data.report.attachment-max-bytes", "999999999"), Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> ServerConfig.from(Map.of("data.report.dirr", "x"), Map.of()), "모르는 보고서 키");
    }

    // FX10: 내부 토큰은 환경 변수로만 받고, 설치물(REQUIRED)은 없거나 개발 기본값이면 기동하지 않는다.
    @Test
    void internalTokenComesOnlyFromEnvironment() {
        String token = "dev-not-a-real-internal-test-token-0123"; // gitleaks:allow — 명백한 가짜 값
        assertTrue(ServerConfig.from(Map.of(), Map.of()).internalToken().development());
        ServerConfig given = ServerConfig.from(Map.of(), Map.of("PLATFORM_INTERNAL_TOKEN", token));
        assertTrue(given.internalToken().matches(java.util.Optional.of(token)));
        assertFalse(given.toString().contains(token), "설정 문자열에 토큰이 나왔다");
        assertThrows(IllegalArgumentException.class,
                () -> ServerConfig.from(Map.of("platform.internal.token", token), Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> ServerConfig.from(Map.of(), Map.of("PLATFORM_INTERNAL_TOKEN_REQUIRED", "true")));
        assertThrows(IllegalArgumentException.class, () -> ServerConfig.from(Map.of(), Map.of(
                "PLATFORM_INTERNAL_TOKEN_REQUIRED", "true", "PLATFORM_INTERNAL_TOKEN", "dev-not-a-real-internal-api-token")));
    }
}
