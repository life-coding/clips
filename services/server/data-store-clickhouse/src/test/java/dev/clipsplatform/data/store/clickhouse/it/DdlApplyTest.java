package dev.clipsplatform.data.store.clickhouse.it;

// B9: data.store.clickhouse.apply-ddl=true면 연결을 만들 때 빠진 테이블이 생긴다 — 스키마에 카테고리가 더해진 빌드로 바꾼 뒤
// 운영 중인 DB가 따라오지 않아 질의가 모두 실패하던 일(H20, 실제 스택의 log_auth_vpn)을 막는다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.clipsplatform.data.store.clickhouse.http.ClickHouseConnection;
import dev.clipsplatform.data.store.clickhouse.query.ClickHouseEngine;
import dev.clipsplatform.data.store.clickhouse.writer.ClickHouseStoreSettings;
import dev.clipsplatform.data.store.clickhouse.writer.ClickHouseStoreWriter;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

@Tag("clickhouse")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DdlApplyTest {

    private final ClickHouseConnection connection = ClickHouseIt.connection();

    @AfterAll
    void cleanUp() throws Exception {
        ClickHouseIt.drop(connection);
    }

    @Test
    void startupCreatesMissingTablesOnlyWhenAsked() throws Exception {
        // "옛 DB": 지금 DDL에서 카테고리 표 하나(log_system, A23에서 생긴 것)가 없다. 끄면 그대로, 켜면 생긴다.
        ClickHouseIt.recreate(connection);
        String full = tables();
        connection.execute("INSERT INTO log_traffic (tenant_id, event_time) VALUES (0, now64(6))");
        connection.execute("DROP TABLE log_system SYNC");
        ClickHouseEngine.create(ClickHouseIt.properties());
        assertEquals(Long.parseLong(full) - 1, Long.parseLong(tables()));

        Map<String, String> on = new HashMap<>(ClickHouseIt.properties());
        on.put(ClickHouseStoreSettings.PREFIX + "apply-ddl", "true");
        ClickHouseStoreWriter.create(on);
        assertEquals(full, tables());
        // 있던 표와 그 데이터는 그대로다(IF NOT EXISTS).
        assertEquals("1", connection.execute("SELECT count() FROM log_traffic").strip());
        // 같은 프로세스·같은 DB는 한 번만 돈다(server는 저장·조회가 각각 연결을 만든다) — 두 번째는 아무것도 하지 않는다.
        connection.execute("DROP TABLE log_system SYNC");
        ClickHouseEngine.create(on);
        assertEquals(Long.parseLong(full) - 1, Long.parseLong(tables()));
    }

    @Test
    void badFlagValueIsRejected() {
        Map<String, String> bad = new HashMap<>(ClickHouseIt.properties());
        bad.put(ClickHouseStoreSettings.PREFIX + "apply-ddl", "yes");
        assertThrows(IllegalArgumentException.class, () -> ClickHouseStoreSettings.from(bad));
    }

    private String tables() throws Exception {
        return connection.execute("SELECT count() FROM system.tables WHERE database = currentDatabase()").strip();
    }
}
