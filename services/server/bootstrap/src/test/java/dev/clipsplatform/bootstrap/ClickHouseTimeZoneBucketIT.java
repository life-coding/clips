package dev.clipsplatform.bootstrap;

// FX12: ClickHouse 엔진의 시계열 버킷 시간대(spec/ir README §3.8 3.8a). 기준 구현(TimeBuckets)과 같은 경계를 SQL로 내는지
// 실제 저장소에서 본다 — 서울 하루의 00:30·23:30 행이 시간대를 주면 한 버킷(서울 자정), 안 주면 UTC 날 두 버킷이다.
// 태그 clickhouse라 `integrationTest`에서만 돈다. DB는 clips_fx12만 쓴다(AGENTS.md §6). 접속 정보는 환경 변수로만 받는다.

import static org.junit.jupiter.api.Assertions.assertEquals;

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
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("clickhouse")
class ClickHouseTimeZoneBucketIT {

    private static final String DATABASE = "clips_fx12";
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    private static ClickHouseConnection connection;
    private static ServerApplication application;
    /** 어제(서울) 자정. 보관 기간(TTL)에 걸리지 않게 지금 기준으로 잡는다. */
    private static Instant midnight;
    private final HttpClient client = HttpClient.newHttpClient();

    @BeforeAll
    static void setUp() throws IOException {
        String url = System.getenv().getOrDefault("CLICKHOUSE_URL", "http://127.0.0.1:18123");
        String user = System.getenv("CLICKHOUSE_USER");
        String password = System.getenv("CLICKHOUSE_PASSWORD");
        if (user == null || password == null) {
            throw new IllegalStateException("CLICKHOUSE_USER·CLICKHOUSE_PASSWORD 환경 변수가 없다 (README.md §6)");
        }
        // 이 흐름의 DB가 없으면 만든다(공유 ClickHouse의 default에 붙어 — 다른 흐름의 DB는 건드리지 않는다).
        new ClickHouseConnection(url, "default", user, password, Duration.ofSeconds(5), Duration.ofSeconds(60))
                .execute("CREATE DATABASE IF NOT EXISTS " + DATABASE);
        connection = new ClickHouseConnection(url, DATABASE, user, password, Duration.ofSeconds(5),
                Duration.ofSeconds(60));
        ClickHouseDdl ddl = new ClickHouseDdl(StorageLayout.load());
        for (String statement : ddl.dropStatements()) {
            connection.execute(statement);
        }
        for (String statement : ddl.createStatements()) {
            connection.execute(statement);
        }
        midnight = LocalDate.now(SEOUL).minusDays(1).atStartOfDay(SEOUL).toInstant();
        // 표본 3행(상수, 외부 입력 없음): 서울 00:30에 둘, 23:30에 하나. 모두 deny.
        long base = midnight.getEpochSecond();
        connection.execute("""
                INSERT INTO log_traffic (journal_stream, journal_offset, event_time, recv_time, tenant_id, site_id,
                    device_id, device_type, module_id, schema_version, flags, action, user, raw)
                SELECT 'fx12-it', number, toDateTime64(%d + if(number < 2, 1800, 84600), 6, 'UTC'),
                    toDateTime64(%d + if(number < 2, 1800, 84600), 6, 'UTC'), 0, 1, 11, 0, 0, 1, 0, 'deny', 'alice', 'fx12'
                FROM numbers(3)""".formatted(base, base));

        ServerConfig config = ServerConfig.from(Map.of(
                ServerConfig.HTTP_PORT, "0",
                ServerConfig.ENGINES, "clickhouse,memory",
                "data.store.clickhouse.url", url,
                "data.store.clickhouse.database", DATABASE,
                "data.store.clickhouse.user", user,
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
    @DisplayName("time_zone=Asia/Seoul 1d: 서울 하루가 버킷 하나(서울 자정에서 시작)")
    void localDay() throws Exception {
        JsonObject body = series("1d", ",\"time_zone\":\"Asia/Seoul\"", "");
        assertEquals(1, Fixture.size(body, "/result/rows"), body.toJson());
        assertEquals(midnight.toString(), Fixture.text(body, "/result/rows/0/0"));
        assertEquals(3, Fixture.number(body, "/result/rows/0/1"));
    }

    @Test
    @DisplayName("time_zone=Asia/Seoul 6h: 서울 00시·18시 버킷")
    void localSixHours() throws Exception {
        JsonObject body = series("6h", ",\"time_zone\":\"Asia/Seoul\"", "");
        assertEquals(2, Fixture.size(body, "/result/rows"), body.toJson());
        assertEquals(midnight.toString(), Fixture.text(body, "/result/rows/0/0"));
        assertEquals(2, Fixture.number(body, "/result/rows/0/1"));
        assertEquals(midnight.plus(Duration.ofHours(18)).toString(), Fixture.text(body, "/result/rows/1/0"));
    }

    @Test
    @DisplayName("롤업 경로(action 조건 — 1h 롤업)도 서울 자정 버킷")
    void localDayFromRollup() throws Exception {
        JsonObject body = series("1d", ",\"time_zone\":\"Asia/Seoul\"",
                ",\"filter\":{\"op\":\"eq\",\"field\":\"action\",\"value\":{\"type\":\"string\",\"value\":\"deny\"}}");
        assertEquals(1, Fixture.size(body, "/result/rows"), body.toJson());
        assertEquals(midnight.toString(), Fixture.text(body, "/result/rows/0/0"));
        assertEquals(3, Fixture.number(body, "/result/rows/0/1"));
        assertEquals("1h", Fixture.text(body, "/meta/rollup_interval"), "서울 날은 1d 롤업이 아니라 1h 롤업으로 답한다");
    }

    @Test
    @DisplayName("time_zone이 없으면 옛 뜻(UTC 날) — 같은 행이 두 버킷")
    void utcDays() throws Exception {
        JsonObject body = series("1d", "", "");
        assertEquals(2, Fixture.size(body, "/result/rows"), body.toJson());
    }

    private JsonObject series(String interval, String zone, String filter) throws Exception {
        String ir = "{\"version\":\"v0\",\"time_range\":{\"from\":\"" + midnight + "\",\"to\":\""
                + midnight.plus(Duration.ofDays(1)) + "\"}" + filter
                + ",\"aggregation\":{\"kind\":\"time_series\",\"interval\":\"" + interval + "\"" + zone
                + ",\"metrics\":[{\"op\":\"count\"}]}}";
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + application.port() + "/api/v1/stats/query"))
                .POST(HttpRequest.BodyPublishers.ofString("{\"ir\":" + ir + ",\"engine\":\"clickhouse\"}")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
        return Fixture.parse(response.body());
    }
}
