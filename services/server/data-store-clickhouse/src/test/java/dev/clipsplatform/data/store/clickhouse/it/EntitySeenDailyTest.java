package dev.clipsplatform.data.store.clickhouse.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.schema.FieldIds;
import dev.clipsplatform.data.schema.Modules;
import dev.clipsplatform.data.store.StoredRecord;
import dev.clipsplatform.data.store.WriteResult;
import dev.clipsplatform.data.store.WriteStatus;
import dev.clipsplatform.data.store.clickhouse.ddl.ClickHouseDdl;
import dev.clipsplatform.data.store.clickhouse.ddl.DdlStatements;
import dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout;
import dev.clipsplatform.data.store.clickhouse.http.ClickHouseConnection;
import dev.clipsplatform.data.store.clickhouse.writer.ClickHouseStoreSettings;
import dev.clipsplatform.data.store.clickhouse.writer.ClickHouseStoreWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/**
 * 개체 상태 표 {@code entity_seen_daily}와 읽는 뷰 {@code entity_seen}(F13, spec/ir/README.md §3.4). 공유 ClickHouse(clips_f).
 *
 * <p>기존 DB 채우기 절차(README §8)도 같이 본다: 개체 MV 없이 표를 만들고 레코드 묶음 A를 쓴 뒤, MV를 만들고 묶음 B를 쓰고,
 * 생성물 {@code entity-backfill.sql}을 {@code before} = 오늘 0시(A는 그 전에, B는 그 뒤에 받았다)로 돌린다. 결과는 처음부터 MV가 있던
 * 것과 같아야 한다 — 날마다 건수·처음·마지막이 원본과 같다.
 */
@Tag("clickhouse")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EntitySeenDailyTest {

    private static final int IPS = Modules.MODULE_DPXIPS;
    private static final int ALLOW = Modules.MODULE_TRAFFIC_ALLOW;
    private static final int DENY = Modules.MODULE_TRAFFIC_DENY;
    private static final int TYPE = 7;
    private static final long DEVICE = 41;
    private static final long OTHER_DEVICE = 42;
    private static final long HOUR = 3_600_000_000L;

    private ClickHouseConnection connection;
    private LocalDate today;
    private long todayMicros;
    // 묶음 B(MV 뒤)를 만드는 동안 참. 받은 시각을 지금으로 둔다.
    private boolean receivedNow;

    @BeforeAll
    void load() throws Exception {
        connection = ClickHouseIt.connection();
        ClickHouseDdl ddl = new ClickHouseDdl(StorageLayout.load());
        for (String statement : ddl.dropStatements()) {
            connection.execute(statement);
        }
        // 개체 MV는 묶음 A 뒤에 만든다(MV 전에 쌓인 원본 = 채우기 대상).
        List<String> entityViews = new ArrayList<>();
        for (String statement : ddl.createStatements()) {
            if (statement.startsWith("CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_entity_seen_daily_")) {
                entityViews.add(statement);
            } else {
                connection.execute(statement);
            }
        }
        today = LocalDate.now(ZoneOffset.UTC);
        todayMicros = today.atStartOfDay(ZoneOffset.UTC).toEpochSecond() * 1_000_000L;

        long offset = 0;
        List<StoredRecord> before = new ArrayList<>();
        // threat: 같은 출발지를 5일 전 두 번, 2일 전 한 번. 목적지·공격명도 함께.
        before.add(threat(offset++, DEVICE, day(-5) + 10 * HOUR, "10.0.0.1", "192.0.2.10", "SQL Injection"));
        before.add(threat(offset++, DEVICE, day(-5) + 12 * HOUR, "10.0.0.1", "192.0.2.10", "SQL Injection"));
        before.add(threat(offset++, DEVICE, day(-2) + 8 * HOUR, "10.0.0.1", "192.0.2.11", "XSS"));
        // 다른 장비의 같은 IP는 따로 센다.
        before.add(threat(offset++, OTHER_DEVICE, day(-1) + 3 * HOUR, "10.0.0.1", null, null));
        // 지정되지 않은 주소·빈 값은 모으지 않는다. IPv6는 소문자 축약 표기.
        before.add(threat(offset++, DEVICE, day(-1) + 4 * HOUR, "0.0.0.0", "::", ""));
        before.add(threat(offset++, DEVICE, day(-1) + 5 * HOUR, "2001:DB8::1", null, null));
        // traffic: 막은 출발지만(대문자 라벨 Deny도 비교 키로 고른다), 허용한 목적지 포트만, 앱은 값 그대로(대소문자 따로).
        before.add(traffic(offset++, DENY, day(-3) + HOUR, "Deny", "198.51.100.7", "203.0.113.5", 22, "ssh"));
        before.add(traffic(offset++, ALLOW, day(-3) + 2 * HOUR, "allow", "198.51.100.8", "203.0.113.5", 443, "HTTP"));
        before.add(traffic(offset++, ALLOW, day(-3) + 3 * HOUR, "allow", "198.51.100.8", "203.0.113.6", 443, "http"));
        write(before, 0, offset);
        assertEquals("0", sql("SELECT count() FROM entity_seen_daily"), "MV 전에는 비어 있다");

        for (String statement : entityViews) {
            connection.execute(statement);
        }
        long first = offset;
        receivedNow = true;
        List<StoredRecord> after = new ArrayList<>();
        // MV 뒤에 받은 레코드: 오늘 하나, 그리고 5일 전 시각의 늦게 온 레코드 하나(받은 시각은 지금 — 채우기가 다시 세지 않는다).
        after.add(threat(offset++, DEVICE, todayMicros + 1, "10.0.0.1", null, null));
        after.add(threat(offset++, DEVICE, day(-5) + 9 * HOUR, "10.0.0.1", null, null));
        write(after, first, offset);

        String backfill = Files.readString(ddlDir().resolve(ClickHouseDdl.ENTITY_BACKFILL_FILE), StandardCharsets.UTF_8);
        for (String statement : DdlStatements.split(backfill)) {
            connection.execute(statement, Map.of(ClickHouseDdl.BACKFILL_BEFORE_PARAM, today + " 00:00:00"), Map.of(),
                    Duration.ofSeconds(60));
        }
    }

    private static java.nio.file.Path ddlDir() {
        return java.nio.file.Path.of(System.getProperty("clips.ddlDir"));
    }

    private long day(int delta) {
        return todayMicros + delta * 24 * HOUR;
    }

    private void write(List<StoredRecord> records, long firstOffset, long nextOffset) throws Exception {
        WriteResult result = new ClickHouseStoreWriter(connection, ClickHouseStoreSettings.from(ClickHouseIt.properties()),
                StorageLayout.load(), Clock.systemUTC()).write(new TestRecords.Batch("received", firstOffset, nextOffset,
                        records));
        assertEquals(WriteStatus.OK, result.status(), () -> "거절: " + result.rejected());
    }

    // 받은 시각: 묶음 A는 사건 시각 + 1ms(모두 오늘 0시 전 — 채우기 대상), 묶음 B는 지금(채우기가 다시 세지 않는다).
    private TestRecords.Rec rec(long offset, int module, long device, long micros, TreeMap<Integer, Object> fields) {
        long received = receivedNow ? Instant.now().getEpochSecond() * 1_000_000L : micros + 1000;
        return new TestRecords.Rec(offset, micros, received, 0, 0, device, TYPE, module, fields,
                ("raw-" + offset).getBytes(StandardCharsets.UTF_8));
    }

    private TestRecords.Rec threat(long offset, long device, long micros, String src, String dst, String signature) {
        TreeMap<Integer, Object> fields = new TreeMap<>();
        fields.put(FieldIds.CATEGORY, "threat");
        fields.put(FieldIds.ACTION, "deny");
        fields.put(FieldIds.SRC_IP, TestRecords.ip(src));
        if (dst != null) {
            fields.put(FieldIds.DST_IP, TestRecords.ip(dst));
        }
        if (signature != null) {
            fields.put(FieldIds.THREAT_SIGNATURE, signature);
        }
        return rec(offset, IPS, device, micros, fields);
    }

    private TestRecords.Rec traffic(long offset, int module, long micros, String action, String src, String dst,
            long port, String app) {
        TreeMap<Integer, Object> fields = new TreeMap<>();
        fields.put(FieldIds.CATEGORY, "traffic");
        fields.put(FieldIds.ACTION, action);
        fields.put(FieldIds.SRC_IP, TestRecords.ip(src));
        fields.put(FieldIds.DST_IP, TestRecords.ip(dst));
        fields.put(FieldIds.DST_PORT, port);
        fields.put(FieldIds.TRAFFIC_APP, app);
        return rec(offset, module, DEVICE, micros, fields);
    }

    @AfterAll
    void cleanUp() throws Exception {
        ClickHouseIt.drop(connection);
    }

    private String sql(String query) throws Exception {
        return connection.execute(query).strip();
    }

    // 날마다 합친 상태 표: 종류, 값, 카테고리, 장비, 날(오늘 기준), 건수, 처음·마지막(그날 0시 기준 시), 타입 칸.
    private String daily() throws Exception {
        return sql("SELECT category, entity_kind, entity_value, device_id, dateDiff('day', today(), day), sum(events), "
                + "intDiv(toUnixTimestamp64Micro(min(first_time)) - toUnixTimestamp(toDateTime(day)) * 1000000, 3600000000), "
                + "intDiv(toUnixTimestamp64Micro(max(last_time)) - toUnixTimestamp(toDateTime(day)) * 1000000, 3600000000), "
                + "entity_ip, entity_port FROM entity_seen_daily "
                + "GROUP BY tenant_id, site_id, device_type, device_id, category, entity_kind, entity_value, day, "
                + "entity_ip, entity_port ORDER BY category, entity_kind, entity_value, device_id, day");
    }

    private static final String DAILY = String.join("\n",
            "threat\tdst_ip\t192.0.2.10\t41\t-5\t2\t10\t12\t::ffff:192.0.2.10\t\\N",
            "threat\tdst_ip\t192.0.2.11\t41\t-2\t1\t8\t8\t::ffff:192.0.2.11\t\\N",
            "threat\tsignature\tSQL Injection\t41\t-5\t2\t10\t12\t\\N\t\\N",
            "threat\tsignature\tXSS\t41\t-2\t1\t8\t8\t\\N\t\\N",
            // 늦게 온 9시 레코드는 MV가, 10·12시는 채우기가 셌다 — 두 번 세지 않는다.
            "threat\tsrc_ip\t10.0.0.1\t41\t-5\t3\t9\t12\t::ffff:10.0.0.1\t\\N",
            "threat\tsrc_ip\t10.0.0.1\t41\t-2\t1\t8\t8\t::ffff:10.0.0.1\t\\N",
            "threat\tsrc_ip\t10.0.0.1\t41\t0\t1\t0\t0\t::ffff:10.0.0.1\t\\N",
            // 다른 장비는 따로.
            "threat\tsrc_ip\t10.0.0.1\t42\t-1\t1\t3\t3\t::ffff:10.0.0.1\t\\N",
            "threat\tsrc_ip\t2001:db8::1\t41\t-1\t1\t5\t5\t2001:db8::1\t\\N",
            "traffic\tapp\tHTTP\t41\t-3\t1\t2\t2\t\\N\t\\N",
            "traffic\tapp\thttp\t41\t-3\t1\t3\t3\t\\N\t\\N",
            "traffic\tapp\tssh\t41\t-3\t1\t1\t1\t\\N\t\\N",
            // 허용한 포트만(막은 22는 없다).
            "traffic\tdst_port\t443\t41\t-3\t2\t2\t3\t\\N\t443",
            // 막은 출발지만(허용한 198.51.100.8은 없다).
            "traffic\tsrc_ip\t198.51.100.7\t41\t-3\t1\t1\t1\t::ffff:198.51.100.7\t\\N");

    @Test
    void dailyStateMatchesTheRecords() throws Exception {
        // 0.0.0.0·::·빈 공격명은 없다. traffic dst_ip는 종류 목록에 없어 행이 없다.
        assertEquals(DAILY, daily());
    }

    @Test
    void dailyStateMatchesRawPerDay() throws Exception {
        // 원본과 대조: threat 출발지 IP의 장비·날별 건수·처음·마지막이 log_threat에서 직접 센 것과 같다.
        String raw = sql("SELECT device_id, toDate(event_time, 'UTC') AS d, count(), min(event_time), max(event_time) "
                + "FROM log_threat WHERE src_ip IS NOT NULL AND src_ip NOT IN (toIPv6('::ffff:0.0.0.0'), toIPv6('::')) "
                + "GROUP BY device_id, src_ip, d ORDER BY device_id, src_ip, d");
        String state = sql("SELECT device_id, day, sum(events), min(first_time), max(last_time) FROM entity_seen_daily "
                + "WHERE category = 'threat' AND entity_kind = 'src_ip' "
                + "GROUP BY device_id, entity_ip, day ORDER BY device_id, entity_ip, day");
        assertEquals(raw, state);
    }

    @Test
    void mergedStateGivesTheSameRows() throws Exception {
        sql("OPTIMIZE TABLE entity_seen_daily FINAL");
        assertEquals(DAILY, daily());
        // 병합 뒤 (키, 날)마다 한 행.
        assertEquals(sql("SELECT count() FROM (SELECT DISTINCT tenant_id, site_id, device_type, device_id, category, "
                + "entity_kind, entity_value, day FROM entity_seen_daily)"), sql("SELECT count() FROM entity_seen_daily"));
    }

    // 읽는 뷰: [from_day, to_day) 날 범위. 테넌트 조건은 바깥에서 붙인다.
    private String view(int fromDay, int toDay, String where) throws Exception {
        return connection.execute("SELECT category, entity_kind, entity_value, device_id, "
                + "dateDiff('day', today(), toDate(entity_first_seen, 'UTC')), dateDiff('day', today(), "
                + "toDate(entity_last_seen, 'UTC')), entity_events, entity_days, toTypeName(entity_events), "
                + "toTypeName(entity_days) FROM entity_seen(from_day = {f:Date}, to_day = {t:Date}) WHERE tenant_id = 0 AND "
                + where + " ORDER BY category, entity_kind, entity_value, device_id",
                Map.of("f", today.plusDays(fromDay).toString(), "t", today.plusDays(toDay).toString()), Map.of(),
                Duration.ofSeconds(30)).strip();
    }

    @Test
    void viewKeepsFirstSeenBeforeTheRange() throws Exception {
        // 기간 [−2일, 내일): 10.0.0.1(장비 41)의 처음 본 날은 기간 앞(−5일)이다 — entity_first_seen은 기간 시작으로 자르지 않는다.
        // 건수·날 수·마지막은 기간 안의 날(−2일, 오늘)만. 장비 42는 −1일에만 있다 → 기간 안에서 처음.
        assertEquals("threat\tsrc_ip\t10.0.0.1\t41\t-5\t0\t2\t2\tInt64\tInt32\n"
                + "threat\tsrc_ip\t10.0.0.1\t42\t-1\t-1\t1\t1\tInt64\tInt32",
                view(-2, 1, "entity_kind = 'src_ip' AND entity_value = '10.0.0.1'"));
        // 기간 안 날에 레코드가 없는 값은 행이 없다(192.0.2.10은 −5일에만).
        assertEquals("threat\tdst_ip\t192.0.2.11\t41\t-2\t-2\t1\t1\tInt64\tInt32",
                view(-2, 1, "entity_kind = 'dst_ip'"));
        // 기간 끝 이후의 날은 처음 본 날에도 들지 않는다: [−5일, −4일)이면 10.0.0.1은 −5일 9시가 처음, 건수 3.
        assertEquals("threat\tsrc_ip\t10.0.0.1\t41\t-5\t-5\t3\t1\tInt64\tInt32",
                view(-5, -4, "entity_kind = 'src_ip'"));
    }

    @Test
    void retentionIsConfigured() throws Exception {
        String create = sql("SELECT create_table_query FROM system.tables WHERE database = currentDatabase() "
                + "AND name = 'entity_seen_daily'");
        int days = StorageLayout.load().entitySeen().orElseThrow().retentionDays();
        assertTrue(create.contains("TTL day + toIntervalDay(" + days + ")"), create);
        assertTrue(create.contains("ttl_only_drop_parts = 1"), create);
    }
}
