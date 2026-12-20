package dev.clipsplatform.data.store.clickhouse.query;

// 원천 entities(H18): 기준 구현의 기본 종류·보관이 저장소 설정(storage.properties entity.*)과 같은지, 엔진이 원천을 알리는지,
// 행 SQL이 테넌트·지평·날 범위를 매개변수로 거는지. ClickHouse 없이 돈다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.ExecutionContext;
import dev.clipsplatform.data.query.ir.Source;
import dev.clipsplatform.data.query.ir.TimeRange;
import dev.clipsplatform.data.query.source.EntitySource;
import dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout;
import dev.clipsplatform.data.store.clickhouse.http.ClickHouseConnection;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class EntityRowsTest {

    private static final StorageLayout.EntitySeenTable TABLE = StorageLayout.load().entitySeen().orElseThrow();

    @Test
    void referenceDefaultsMatchTheStorageSettings() {
        List<EntitySource.Kind> stored = new ArrayList<>();
        for (StorageLayout.EntityKindView kind : TABLE.kinds()) {
            stored.add(new EntitySource.Kind(kind.category(), kind.field(),
                    EntitySource.Shape.valueOf(kind.shape().name()), kind.actions()));
        }
        assertEquals(EntitySource.DEFAULT_KINDS, stored, "기준 구현의 기본 종류 = storage.properties entity.kinds");
        assertEquals(EntitySource.DEFAULT_RETENTION_DAYS, TABLE.retentionDays());
    }

    @Test
    void engineAnnouncesTheSourceWhenTheTableExists() {
        ClickHouseEngine engine = new ClickHouseEngine(new ClickHouseConnection("http://127.0.0.1:1", "clips_h", "u", "p",
                Duration.ofSeconds(1), Duration.ofSeconds(1)), StorageLayout.load());
        assertTrue(engine.capabilities().supportsSource(Source.ENTITIES));
        assertTrue(engine.capabilities().supportsSource(Source.ATTACKS));
    }

    @Test
    void rowsBindTenantHorizonAndWidenedDays() {
        Clock today = Clock.fixed(Instant.parse("2026-12-10T12:00:00Z"), ZoneOffset.UTC);
        EntityRows rows = new EntityRows(TABLE, today);
        SqlParams params = new SqlParams();
        String sql = rows.rows(TimeRange.of(Instant.parse("2026-12-08T10:00:00Z"), Instant.parse("2026-12-08T10:30:00Z")),
                new ExecutionContext(7, Set.of(), 100, 0, 0, Duration.ofSeconds(1), "t"), params);
        // 날: from ⌊12-08⌋, 지평 12-10 − 90 = 09-11, to ⌈10:30⌉ = 12-09. 값은 모두 매개변수로(SQL에 이어 붙이지 않는다).
        assertEquals(List.of("2026-12-08", "7", "2026-09-11", "2026-12-09"), List.copyOf(params.values().values()));
        assertFalse(sql.contains("2026"), sql);
        assertTrue(sql.contains("FROM `" + TABLE.table() + "` WHERE `tenant_id` = {p1:UInt32}"), sql);
        // 기간 시작이 지평보다 앞이면 지평부터.
        SqlParams old = new SqlParams();
        rows.rows(TimeRange.of(Instant.parse("2026-01-01T00:00:00Z"), Instant.parse("2026-12-10T00:00:00Z")),
                new ExecutionContext(0, Set.of(), 100, 0, 0, Duration.ofSeconds(1), "t"), old);
        assertEquals("2026-09-11", old.values().get("p0"));
    }
}
