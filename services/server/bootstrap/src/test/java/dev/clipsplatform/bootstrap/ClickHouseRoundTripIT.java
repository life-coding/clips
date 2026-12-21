package dev.clipsplatform.bootstrap;

// 공유 ClickHouse(deploy/compose)가 있을 때만 도는 통합 테스트 (H4 완료 기준 3): 설정 → 엔진 조립 → HTTP → engine=clickhouse.
// 태그 clickhouse라 `test`(./gradlew build, CI)에서는 빠지고 `integrationTest`에서만 돈다.
// DB는 clips_h만 쓴다(AGENTS.md §6). 접속 정보는 환경 변수로만 받는다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.store.clickhouse.ddl.ClickHouseDdl;
import dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout;
import dev.clipsplatform.data.store.clickhouse.http.ClickHouseConnection;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("clickhouse")
class ClickHouseRoundTripIT {

    /** 흐름 H의 DB. 다른 흐름의 DB를 건드리지 않는다. */
    private static final String DATABASE = "clips_h";

    /**
     * 표본 4행: 테넌트 0의 deny 2·allow 1, 다른 테넌트의 1행. 값은 모두 상수이고 외부 입력이 없다.
     * event_time은 지금 기준 1시간 전이다 — 보관 기간(TTL)에 걸리지 않게.
     */
    private static final String INSERT = """
            INSERT INTO log_traffic (journal_stream, journal_offset, event_time, recv_time, tenant_id, site_id,
                device_id, device_type, module_id, schema_version, flags, action, user, raw)
            SELECT 'h4-it', number, now64(6) - INTERVAL 1 HOUR, now64(6) - INTERVAL 1 HOUR, if(number = 3, 1, 0), 1,
                11, 0, 0, 1, 0, if(number % 2 = 0, 'deny', 'allow'), if(number = 3, 'intruder', 'alice'), 'h4 it row'
            FROM numbers(4)""";

    private static ClickHouseConnection connection;
    private static ServerApplication application;
    private static String timeRange;
    private final HttpClient client = HttpClient.newHttpClient();

    @BeforeAll
    static void setUp() throws IOException {
        String url = System.getenv().getOrDefault("CLICKHOUSE_URL", "http://127.0.0.1:18123");
        String user = System.getenv("CLICKHOUSE_USER");
        String password = System.getenv("CLICKHOUSE_PASSWORD");
        if (user == null || password == null) {
            throw new IllegalStateException("CLICKHOUSE_USER·CLICKHOUSE_PASSWORD 환경 변수가 없다 (README.md §6)");
        }
        connection = new ClickHouseConnection(url, DATABASE, user, password, Duration.ofSeconds(5),
                Duration.ofSeconds(60));
        ClickHouseDdl ddl = new ClickHouseDdl(StorageLayout.load());
        for (String statement : ddl.dropStatements()) {
            connection.execute(statement);
        }
        for (String statement : ddl.createStatements()) {
            connection.execute(statement);
        }
        connection.execute(INSERT);

        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        timeRange = "{\"from\":\"" + now.minus(Duration.ofHours(3)) + "\",\"to\":\"" + now.plusSeconds(60) + "\"}";

        // 운영 진입점과 같은 길: 설정 → 엔진 조립 → HTTP. 비밀번호는 환경 변수 쪽으로만 넘긴다.
        ServerConfig config = ServerConfig.from(Map.of(
                ServerConfig.HTTP_PORT, "0",
                ServerConfig.ENGINES, "clickhouse,memory",
                "data.store.clickhouse.url", url,
                "data.store.clickhouse.database", DATABASE,
                "data.store.clickhouse.user", user,
                // 검색 왕복만 본다. 인증은 AccessHttpIT가 본다(작업 P3).
                ServerConfig.IAM_DEVELOPMENT_NO_AUTH, "true"),
                Map.of("DATA_STORE_CLICKHOUSE_PASSWORD", password));
        application = ServerApplication.start(config, List.of(), System.nanoTime());
    }

    @AfterAll
    static void tearDown() throws IOException {
        if (application != null) {
            application.close();
        }
        if (connection != null) {
            for (String statement : new ClickHouseDdl(StorageLayout.load()).dropStatements()) {
                connection.execute(statement);
            }
        }
    }

    @Test
    @DisplayName("engine=clickhouse 검색 왕복: 테넌트 0의 deny 2행만, meta.engine=clickhouse")
    void search() throws Exception {
        HttpResponse<String> response = post("/api/v1/logs/search",
                "{\"dsl\":\"action = deny\",\"time_range\":" + timeRange + ",\"engine\":\"clickhouse\"}");
        assertEquals(200, response.statusCode(), response.body());
        JsonObject body = Fixture.parse(response.body());
        assertEquals(2, Fixture.size(body, "/rows"));
        assertEquals("clickhouse", Fixture.text(body, "/meta/engine"));
        assertFalse(response.body().contains(Fixture.INTRUDER), "다른 테넌트의 행이 보인다");
    }

    @Test
    @DisplayName("기본 엔진은 설정의 첫 번째(clickhouse)다")
    void defaultEngine() throws Exception {
        HttpResponse<String> response = post("/api/v1/logs/search",
                "{\"dsl\":\"\",\"time_range\":" + timeRange + "}");
        assertEquals(200, response.statusCode(), response.body());
        JsonObject body = Fixture.parse(response.body());
        assertEquals("clickhouse", Fixture.text(body, "/meta/engine"));
        assertEquals("true", Fixture.at(body, "/meta/engine_default_used").toJson());
        assertEquals(3, Fixture.size(body, "/rows"));
    }

    @Test
    @DisplayName("engine=clickhouse 통계 왕복: 건수")
    void stats() throws Exception {
        HttpResponse<String> response = post("/api/v1/stats/query",
                "{\"dsl\":\"action = deny\",\"time_range\":" + timeRange
                        + ",\"engine\":\"clickhouse\",\"aggregation\":{\"kind\":\"count\"}}");
        assertEquals(200, response.statusCode(), response.body());
        JsonObject body = Fixture.parse(response.body());
        assertEquals(2, Fixture.number(body, "/result/rows/0/0"));
        assertTrue(response.body().contains("\"engine\":\"clickhouse\""));
    }

    private HttpResponse<String> post(String path, String body) throws IOException, InterruptedException {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + application.port() + path))
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }
}
