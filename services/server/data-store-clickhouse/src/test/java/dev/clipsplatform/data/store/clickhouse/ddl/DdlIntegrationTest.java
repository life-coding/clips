package dev.clipsplatform.data.store.clickhouse.ddl;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout.Rollup;
import dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout.RollupColumn;
import dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout.Table;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/**
 * 공유 ClickHouse(deploy/compose)에 DDL을 실제로 적용한다. {@code ./gradlew ...:integrationTest}로만 돈다.
 *
 * <p>접속: 환경 변수 {@code CLICKHOUSE_URL}(기본 {@code http://127.0.0.1:18123}), {@code CLICKHOUSE_USER},
 * {@code CLICKHOUSE_PASSWORD}. DB는 {@code clips_f}로 고정한다 — 다른 흐름의 DB를 건드리지 않는다(AGENTS.md §6).
 */
@Tag("clickhouse")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DdlIntegrationTest {

    private static final String DATABASE = "clips_f";
    /** 넣는 날짜. 오늘(UTC)이라 보관 기간(TTL)에 걸려 지워지지 않는다. */
    private static final String DAY = java.time.LocalDate.now(java.time.ZoneOffset.UTC).toString();

    private final ClickHouseDdl ddl = new ClickHouseDdl(StorageLayout.load());
    private final StorageLayout layout = StorageLayout.load();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @BeforeAll
    void createTwice() throws Exception {
        runAll(ddl.dropStatements());
        runAll(ddl.createStatements());
        // IF NOT EXISTS: 다시 돌려도 실패하지 않아야 한다(D·E·F가 시작할 때마다 적용할 수 있게).
        runAll(ddl.createStatements());
    }

    @AfterAll
    void dropAll() throws Exception {
        runAll(ddl.dropStatements());
        assertEquals("0", query("SELECT count() FROM system.tables WHERE database = currentDatabase()").strip(),
                "drop.sql 후 남은 테이블이 있다");
    }

    @Test
    void tablesAndViewsExist() throws Exception {
        int views = layout.rollups().stream().mapToInt(r -> r.sources().size()).sum();
        // 공격 단위 상태 표(F11): AggregatingMergeTree 하나 + MV 하나 + 읽는 뷰 하나.
        int attack = layout.attackState().isPresent() ? 1 : 0;
        // 연결된 레코드(F12, S9)의 MV 하나.
        int link = layout.attackState().flatMap(StorageLayout.AttackStateTable::link).isPresent() ? 1 : 0;
        // 개체 상태 표(F13): AggregatingMergeTree 하나 + 종류마다 MV 하나 + 읽는 매개변수 뷰 하나.
        int entity = layout.entitySeen().isPresent() ? 1 : 0;
        int entityKinds = layout.entitySeen().map(e -> e.kinds().size()).orElse(0);
        String expected = "AggregatingMergeTree\t" + (layout.rollups().size() + attack + entity) + "\n"
                + "MaterializedView\t" + (views + attack + link + entityKinds) + "\n"
                + "MergeTree\t" + layout.tables().size() + "\n"
                + (attack + entity > 0 ? "View\t" + (attack + entity) + "\n" : "");
        assertEquals(expected, query("SELECT engine, count() FROM system.tables WHERE database = currentDatabase() "
                + "GROUP BY engine ORDER BY engine"));
    }

    @Test
    void columnsMatchTheLayout() throws Exception {
        for (Table table : layout.tables()) {
            StringBuilder expected = new StringBuilder();
            for (StoredColumn column : table.columns()) {
                expected.append(column.name()).append('\t').append(column.type()).append('\n');
            }
            assertEquals(expected.toString(), columnsOf(table.name()), table.name());
        }
        for (Rollup rollup : layout.rollups()) {
            StringBuilder expected = new StringBuilder();
            List<RollupColumn> columns = new ArrayList<>(rollup.keyColumns());
            columns.addAll(rollup.metricColumns());
            for (RollupColumn column : columns) {
                expected.append(column.name()).append('\t').append(column.type()).append('\n');
            }
            assertEquals(expected.toString(), columnsOf(rollup.name()), rollup.name());
        }
    }

    @Test
    void sameTokenInsertIsStoredOnceInTableAndRollups() throws Exception {
        String insert = "INSERT INTO log_threat (journal_stream, journal_offset, event_time, recv_time, tenant_id, "
                + "site_id, device_id, device_type, module_id, schema_version, flags, action, src_ip, bytes, signature, "
                + "dev_i64, dev_str, raw) VALUES "
                + "('received', 1, '" + DAY + " 00:00:01', '" + DAY + " 00:00:02', 7, 0, 11, 1, 2201, 1, 0, 'deny', "
                + "'192.0.2.1', 100, 'SQL Injection', {'reason': 5}, {}, 'raw-1'), "
                + "('received', 2, '" + DAY + " 00:00:03', '" + DAY + " 00:00:04', 7, 0, 11, 1, 2201, 1, 0, NULL, NULL, "
                + "NULL, NULL, {}, {'reason': 'abc'}, 'raw-2')";
        // writer와 같은 방식: 중복 제거 설정은 URL 매개변수로 보낸다.
        Map<String, String> dedup = Map.of("insert_deduplication_token", "it-received-1-3",
                "deduplicate_blocks_in_dependent_materialized_views", "1");
        query(insert, dedup);
        query(insert, dedup);
        assertEquals("2\n", query("SELECT count() FROM log_threat"));
        assertEquals("threat\t2\t100\t1\n", query("SELECT category, sum(event_count), sum(sum_bytes), "
                + "uniqMerge(distinct_src_ip) FROM rollup_stats_1m GROUP BY category"));
        assertEquals("SQL Injection\t1\n\\N\t1\n", query("SELECT signature, sum(event_count) FROM rollup_threat_1d "
                + "GROUP BY signature ORDER BY signature NULLS LAST"));
        // 같은 이름의 장비 칸이 레코드마다 다른 타입이면 다른 Map에 들어간다.
        assertEquals("1\t5\t0\t\n2\t0\t1\tabc\n", query("SELECT journal_offset, dev_i64['reason'], "
                + "mapContains(dev_str, 'reason'), dev_str['reason'] FROM log_threat ORDER BY journal_offset"));
    }

    private String columnsOf(String table) throws Exception {
        // 서버는 집계 상태 타입에 상태 형식 버전을 붙여 돌려준다(AggregateFunction(1, uniq, ...)). 뜻은 같다.
        return query("SELECT name, type FROM system.columns WHERE database = currentDatabase() AND table = '"
                + table + "' ORDER BY position FORMAT TSVRaw")
                .replace("AggregateFunction(1, ", "AggregateFunction(");
    }

    private void runAll(List<String> statements) throws Exception {
        for (String statement : statements) {
            execute(statement);
        }
    }

    private void execute(String sql) throws Exception {
        query(sql);
    }

    private String query(String sql) throws IOException, InterruptedException {
        return query(sql, Map.of());
    }

    private String query(String sql, Map<String, String> settings) throws IOException, InterruptedException {
        String base = System.getenv().getOrDefault("CLICKHOUSE_URL", "http://127.0.0.1:18123");
        String user = System.getenv("CLICKHOUSE_USER");
        String password = System.getenv("CLICKHOUSE_PASSWORD");
        if (user == null || password == null) {
            throw new IllegalStateException("CLICKHOUSE_USER·CLICKHOUSE_PASSWORD 환경 변수가 없다 (README.md)");
        }
        StringBuilder url = new StringBuilder(base).append("/?database=")
                .append(URLEncoder.encode(DATABASE, StandardCharsets.UTF_8));
        for (Map.Entry<String, String> setting : settings.entrySet()) {
            url.append('&').append(URLEncoder.encode(setting.getKey(), StandardCharsets.UTF_8)).append('=')
                    .append(URLEncoder.encode(setting.getValue(), StandardCharsets.UTF_8));
        }
        URI uri = URI.create(url.toString());
        // 자격 증명은 URL이 아니라 헤더로 보낸다. URL은 서버·프록시 로그에 남는다.
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(60))
                .header("X-ClickHouse-User", user)
                .header("X-ClickHouse-Key", password)
                .POST(HttpRequest.BodyPublishers.ofString(sql, StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() != 200) {
            throw new IllegalStateException("ClickHouse " + response.statusCode() + ": " + response.body());
        }
        return response.body();
    }
}
