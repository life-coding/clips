package dev.clipsplatform.data.store.clickhouse.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.schema.FieldIds;
import dev.clipsplatform.data.schema.Modules;
import dev.clipsplatform.data.store.StoredRecord;
import dev.clipsplatform.data.store.WriteResult;
import dev.clipsplatform.data.store.WriteStatus;
import dev.clipsplatform.data.store.clickhouse.ddl.ClickHouseDdl;
import dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout;
import dev.clipsplatform.data.store.clickhouse.http.ClickHouseConnection;
import dev.clipsplatform.data.store.clickhouse.writer.ClickHouseStoreSettings;
import dev.clipsplatform.data.store.clickhouse.writer.ClickHouseStoreWriter;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/**
 * 공격 행 최고 속도를 연결된 탐지 레코드까지(F12, S9 — spec/ir/README.md §3.3). 공유 ClickHouse(clips_f)에서
 * {@code ddos_attacks.peak_rate} = max(ddos {@code rate}, 같은 장비·같은 공격 ID의 threat {@code threat_rate})이고, 탐지 레코드가
 * 행을 만들거나 시각·단계·건수를 바꾸지 않는지 본다.
 *
 * <p>표는 F11 모양으로 먼저 만들고 지금 생성기의 문을 돌린다 — 기존 DB의 이행(칸 추가·TTL 변경·뷰 교체)이 함께 검증된다.
 * 탐지 레코드를 ddos 레코드보다 먼저 쓴다(탐지 로그가 시작 로그보다 먼저 올 수 있다).
 */
@Tag("clickhouse")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AttackPeakFromThreatTest {

    private static final int ATTACK_START = Modules.MODULE_ATTACK_START;
    private static final int DPX_IPS = Modules.MODULE_DPXIPS;
    private static final int DDOS_TYPE = 3;
    private static final long DEVICE = 31;
    private static final long OTHER_DEVICE = 32;

    /** F11(#160)이 만든 상태 표 — 이행 전 모양. */
    private static final String F11_TABLE = """
            CREATE TABLE ddos_attack_state
            (
                tenant_id UInt32, site_id UInt32, device_type UInt32, device_id UInt64, attack_id String,
                min_event_time SimpleAggregateFunction(min, DateTime64(6, 'UTC')),
                max_event_time SimpleAggregateFunction(max, DateTime64(6, 'UTC')),
                max_zone SimpleAggregateFunction(max, Nullable(String)),
                max_rate SimpleAggregateFunction(max, Nullable(Int64)),
                phase_bits_state SimpleAggregateFunction(groupBitOr, UInt8),
                event_count SimpleAggregateFunction(sum, UInt64)
            )
            ENGINE = AggregatingMergeTree
            ORDER BY (tenant_id, site_id, device_type, device_id, attack_id)
            TTL toDateTime(max_event_time) + INTERVAL 180 DAY""";

    private ClickHouseConnection connection;
    private long t0;

    @BeforeAll
    void load() throws Exception {
        connection = ClickHouseIt.connection();
        ClickHouseDdl ddl = new ClickHouseDdl(StorageLayout.load());
        for (String statement : ddl.dropStatements()) {
            connection.execute(statement);
        }
        connection.execute(F11_TABLE);
        for (String statement : ddl.createStatements()) {
            connection.execute(statement);
        }
        // 공격 시작 = 지금 − 2시간(보관 기간 안).
        t0 = Instant.now().truncatedTo(ChronoUnit.HOURS).minus(Duration.ofHours(2)).getEpochSecond() * 1_000_000L;
        long minute = 60_000_000L;

        List<StoredRecord> records = new ArrayList<>();
        long offset = 0;
        // 탐지 레코드 먼저.
        // a-both: 공격 구간 안, ddos 최고치(3)보다 크다.
        records.add(threat(offset++, DEVICE, t0 + 30 * 1_000_000L, "a-both", 50L));
        records.add(threat(offset++, DEVICE, t0 + 40 * 1_000_000L, "a-both", 20L));
        // a-outside: 공격 시작 1시간 전과 끝 1시간 뒤. 구간 밖이어도 센다.
        records.add(threat(offset++, DEVICE, t0 - 60 * minute, "a-outside", 70L));
        records.add(threat(offset++, DEVICE, t0 + 120 * minute, "a-outside", 10L));
        // a-threat-only: ddos 레코드가 없다 → 행 없음.
        records.add(threat(offset++, DEVICE, t0, "a-threat-only", 999L));
        // a-dev: 다른 장비의 같은 ID → 섞이지 않는다.
        records.add(threat(offset++, OTHER_DEVICE, t0, "a-dev", 888L));
        // a-lower: 탐지 속도가 ddos 최고치보다 작다 → ddos 값.
        records.add(threat(offset++, DEVICE, t0, "a-lower", 1L));
        // 공격 ID가 없는 탐지 레코드는 연결하지 않는다.
        records.add(threat(offset++, DEVICE, t0, null, 777L));

        records.add(ddos(offset++, DEVICE, t0, "a-ddos", "start", "zone-a", 5L));
        records.add(ddos(offset++, DEVICE, t0 + minute, "a-ddos", "end", null, 7L));
        records.add(ddos(offset++, DEVICE, t0 + 1, "a-both", "start", "zone-b", 3L));
        records.add(ddos(offset++, DEVICE, t0 + 2 * minute, "a-both", "end", null, null));
        records.add(ddos(offset++, DEVICE, t0 + 2, "a-outside", "start", "zone-c", null));
        records.add(ddos(offset++, DEVICE, t0 + minute, "a-outside", "end", null, null));
        records.add(ddos(offset++, DEVICE, t0 + 3, "a-dev", "start", "zone-d", 4L));
        records.add(ddos(offset++, DEVICE, t0 + 4, "a-lower", "start", "zone-e", 6L));

        WriteResult result = new ClickHouseStoreWriter(connection, ClickHouseStoreSettings.from(ClickHouseIt.properties()),
                StorageLayout.load(), Clock.systemUTC()).write(new TestRecords.Batch("received", 0, offset, records));
        assertEquals(WriteStatus.OK, result.status(), () -> "거절: " + result.rejected());
    }

    private static StoredRecord threat(long offset, long device, long micros, String attackId, Long rate) {
        TreeMap<Integer, Object> fields = new TreeMap<>();
        fields.put(FieldIds.CATEGORY, "threat");
        if (attackId != null) {
            fields.put(FieldIds.THREAT_THREAT_ATTACK_ID, attackId);
        }
        if (rate != null) {
            fields.put(FieldIds.THREAT_THREAT_RATE, rate);
        }
        return rec(offset, DPX_IPS, device, micros, fields);
    }

    private static StoredRecord ddos(long offset, long device, long micros, String attackId, String phase, String zone,
            Long rate) {
        TreeMap<Integer, Object> fields = new TreeMap<>();
        fields.put(FieldIds.CATEGORY, "ddos");
        fields.put(FieldIds.DDOS_ATTACK_ID, attackId);
        fields.put(FieldIds.DDOS_ATTACK_PHASE, phase);
        if (zone != null) {
            fields.put(FieldIds.DDOS_ZONE, zone);
        }
        if (rate != null) {
            fields.put(FieldIds.DDOS_RATE, rate);
        }
        return rec(offset, ATTACK_START, device, micros, fields);
    }

    private static TestRecords.Rec rec(long offset, int module, long device, long micros,
            TreeMap<Integer, Object> fields) {
        return new TestRecords.Rec(offset, micros, micros + 1000, 0, 0, device, DDOS_TYPE, module, fields,
                ("raw-" + offset).getBytes(StandardCharsets.UTF_8));
    }

    @AfterAll
    void cleanUp() throws Exception {
        ClickHouseIt.drop(connection);
    }

    private String sql(String query) throws Exception {
        return connection.execute(query).strip();
    }

    // 공격 행: ID, 장비, 존, 최고치, 단계 수, 상태, 건수, 처음·마지막 시각(t0 기준 µs).
    private String attacks() throws Exception {
        return sql("SELECT attack_id, device_id, zone, peak_rate, phases, attack_state, events, "
                + "toUnixTimestamp64Micro(started_at) - " + t0 + ", toUnixTimestamp64Micro(last_seen) - " + t0
                + " FROM ddos_attacks ORDER BY attack_id, device_id");
    }

    private static final String EXPECTED =
            // ddos 레코드의 값 + 탐지 50(구간 안). 시각·존·단계·건수는 ddos 레코드만의 값.
            "a-both\t31\tzone-b\t50\t2\tclosed\t2\t1\t120000000\n"
            // 탐지 레코드가 없다 → ddos 최고치 7(끝 로그의 값도 센다).
            + "a-ddos\t31\tzone-a\t7\t2\tclosed\t2\t0\t60000000\n"
            // 장비 32의 같은 ID(888)는 섞이지 않는다. 장비 32에는 행이 없다.
            + "a-dev\t31\tzone-d\t4\t1\topen\t1\t3\t3\n"
            // 탐지 속도(1)가 ddos(6)보다 작다.
            + "a-lower\t31\tzone-e\t6\t1\topen\t1\t4\t4\n"
            // ddos 속도 없음 → 구간 밖 탐지 레코드의 최고치 70. 처음·마지막 시각은 구간 밖 탐지 레코드로 넓어지지 않는다.
            + "a-outside\t31\tzone-c\t70\t2\tclosed\t2\t2\t60000000";

    @Test
    void peakRateIncludesLinkedThreatRecordsOnly() throws Exception {
        // a-threat-only(탐지만)와 장비 32는 행이 없다.
        assertEquals(EXPECTED, attacks());
    }

    @Test
    void mergedStateGivesTheSameRows() throws Exception {
        // 병합 뒤에도 같다: 탐지 행의 중립값이 ddos 행의 시각·단계·건수를 바꾸지 않고, 탐지만 있는 키는 TTL에 지워지지 않고
        // (연결 마지막 시각을 본다) 뷰가 거른다.
        sql("OPTIMIZE TABLE ddos_attack_state FINAL");
        assertEquals(EXPECTED, attacks());
        assertEquals("7", sql("SELECT count() FROM ddos_attack_state"),
                "ddos 공격 5개 + 탐지만 있는 키 2개(a-threat-only, 장비 32의 a-dev)");
        assertEquals("999", sql("SELECT linked_max_rate FROM ddos_attack_state WHERE attack_id = 'a-threat-only'"));
    }

    @Test
    void migratedTableHasTheLinkColumnsAndTtl() throws Exception {
        String create = sql("SELECT create_table_query FROM system.tables WHERE database = currentDatabase() "
                + "AND name = 'ddos_attack_state'");
        assertTrue(create.contains("linked_max_rate"), create);
        assertTrue(create.contains("greatest(max_event_time, linked_max_event_time)"), create);
    }
}
