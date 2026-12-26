package dev.clipsplatform.data.store.clickhouse.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout;
import dev.clipsplatform.data.store.clickhouse.http.ClickHouseConnection;
import dev.clipsplatform.data.store.clickhouse.retention.ClickHouseRetentionStore;
import dev.clipsplatform.data.store.clickhouse.retention.LogRetention;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * 원본 보관 기간(FX11, system.yaml §7)을 실제 ClickHouse 표에서 읽고 바꾼다. 생성 DDL의 TTL을 읽는지, 바꾼 TTL을 다시 읽는지,
 * 생성 DDL을 다시 돌려도(ingest 기동) 바꾼 TTL이 되돌아가지 않는지, 날 파티션 크기를 읽는지 본다.
 */
@Tag("clickhouse")
class RetentionStoreTest {

    private ClickHouseConnection connection;

    @BeforeEach
    void setUp() throws Exception {
        connection = ClickHouseIt.connection();
        ClickHouseIt.recreate(connection);
    }

    @AfterEach
    void tearDown() throws Exception {
        ClickHouseIt.drop(connection);
    }

    @Test
    void readsAndChangesTableTtl() throws Exception {
        connection.execute("INSERT INTO log_traffic (tenant_id, event_time) VALUES (0, now64(6) - INTERVAL 20 DAY), "
                + "(0, now64(6))");
        LogRetention retention = new LogRetention(StorageLayout.load(), new ClickHouseRetentionStore(connection),
                Clock.systemUTC());
        LocalDate today = LocalDate.now(ZoneOffset.UTC);

        LogRetention.Group traffic = group(retention.snapshot(), "traffic");
        assertEquals(OptionalInt.of(90), traffic.retentionDays(), "생성 DDL의 TTL");
        assertEquals(today.minusDays(20), traffic.oldestDay().orElseThrow());
        assertEquals(2, traffic.rows());
        assertTrue(traffic.bytes() > 0);

        LogRetention.Preview preview = retention.preview(Map.of("traffic", 10));
        assertEquals(1, preview.deleteDays(), "20일 전 날이 지워진다");

        retention.update(Map.of("traffic", 120), false, ignored -> { });
        assertEquals(OptionalInt.of(120), group(retention.snapshot(), "traffic").retentionDays());

        // ingest가 기동 때 생성 DDL(CREATE TABLE IF NOT EXISTS)을 다시 돌려도 바꾼 값이 남는다.
        for (String statement : new dev.clipsplatform.data.store.clickhouse.ddl.ClickHouseDdl(StorageLayout.load())
                .createStatements()) {
            connection.execute(statement);
        }
        assertEquals(OptionalInt.of(120), group(retention.snapshot(), "traffic").retentionDays());
        assertEquals(OptionalInt.of(180), group(retention.snapshot(), "threat").retentionDays(), "다른 묶음은 그대로");
    }

    private static LogRetention.Group group(LogRetention.Snapshot snapshot, String name) {
        List<LogRetention.Group> found = snapshot.logs().stream().filter(g -> g.group().equals(name)).toList();
        assertEquals(1, found.size());
        return found.get(0);
    }
}
