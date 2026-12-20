package dev.clipsplatform.data.store.clickhouse.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.AggregationOutcome;
import dev.clipsplatform.data.query.ExecutionContext;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.schema.FieldIds;
import dev.clipsplatform.data.store.FieldCursor;
import dev.clipsplatform.data.store.StoredRecord;
import dev.clipsplatform.data.store.WriteResult;
import dev.clipsplatform.data.store.WriteStatus;
import dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout;
import dev.clipsplatform.data.store.clickhouse.http.ClickHouseConnection;
import dev.clipsplatform.data.store.clickhouse.query.ClickHouseEngine;
import dev.clipsplatform.data.store.clickhouse.writer.ClickHouseStoreSettings;
import dev.clipsplatform.data.store.clickhouse.writer.ClickHouseStoreWriter;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/**
 * 카운터 저장(F11, spec/journal/expand.md §6): 펼친 레코드의 {@code expand_index}·원문 연결, counter 롤업의 합(존별 = 합계 행,
 * 두 번 세지 않음, 모듈 가르기), 자원 min·max·avg 상태, DDoS 공격 단위 상태 표({@code ddos_attacks})를 공유 ClickHouse(clips_f)에서 본다.
 *
 * <p>데이터는 bridgePort 모양을 흉내 낸 결정적 레코드다: 존 3개(summary = false, ipv4)와 그 합인 TotalZone(summary = true, all)을
 * 10분 동안 1분마다 한 줄씩, 줄마다 (방향, 결과, 프로토콜) 3개로 편다. physicalPort는 같은 칸 조합(합계 행, inbound rx)을 다른
 * 값으로 낸다 — 모듈로 가르지 않으면 두 번 센다.
 */
@Tag("clickhouse")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CounterRollupTest {

    private static final int BRIDGE_PORT = 3014;
    private static final int PHYSICAL_PORT = 3013;
    private static final int DPX_STATUS = 3011;
    private static final int ATTACK_START = 3170;
    private static final int DDOS_TYPE = 3;
    private static final long DEVICE = 21;
    private static final List<String> ZONES = List.of("zone-a", "zone-b", "zone-c");
    private static final int MINUTES = 10;

    /** (방향, 결과, 프로토콜) — 줄 하나가 펴지는 행. */
    private record Row(String direction, String outcome, int proto) {
    }

    private static final List<Row> ROWS = List.of(new Row("inbound", "rx", 6), new Row("inbound", "rx", 17),
            new Row("outbound", "rx", 6));

    private ClickHouseConnection connection;
    private ClickHouseEngine engine;
    private Instant start;
    private long expectedBridgeBytes;
    private long expectedZoneABytes;

    /** 펼치기 칸을 가진 저장 레코드. 원문은 머리에만 있다(expand.md §3.1). */
    private record Expanded(TestRecords.Rec rec, int expandIndex) implements StoredRecord {
        @Override
        public long offset() {
            return rec.offset();
        }

        @Override
        public long eventTimeMicros() {
            return rec.eventTimeMicros();
        }

        @Override
        public long recvTimeMicros() {
            return rec.recvTimeMicros();
        }

        @Override
        public int tenantId() {
            return rec.tenantId();
        }

        @Override
        public int siteId() {
            return rec.siteId();
        }

        @Override
        public long deviceId() {
            return rec.deviceId();
        }

        @Override
        public int deviceType() {
            return rec.deviceType();
        }

        @Override
        public int moduleId() {
            return rec.moduleId();
        }

        @Override
        public int schemaVersion() {
            return rec.schemaVersion();
        }

        @Override
        public int flags() {
            return rec.flags();
        }

        @Override
        public int expandIndex() {
            return expandIndex;
        }

        @Override
        public byte[] raw() {
            return rec.raw();
        }

        @Override
        public FieldCursor fields() {
            return rec.fields();
        }
    }

    @BeforeAll
    void load() throws Exception {
        connection = ClickHouseIt.connection();
        ClickHouseIt.recreate(connection);
        // 지금 가까이 둔다: metrics 원본 보관이 30일이라 오래된 시각은 TTL에 걸린다.
        start = Instant.now().truncatedTo(ChronoUnit.HOURS).minus(Duration.ofHours(2));
        List<StoredRecord> records = new ArrayList<>();
        long offset = 0;
        for (int minute = 0; minute < MINUTES; minute++) {
            long micros = (start.getEpochSecond() + minute * 60L) * 1_000_000L + 5_000_000L;
            long[] total = new long[ROWS.size()];
            for (int z = 0; z < ZONES.size(); z++) {
                long[] bytes = new long[ROWS.size()];
                for (int r = 0; r < ROWS.size(); r++) {
                    bytes[r] = 1_000L * (z + 1) + 10L * r + minute;
                    total[r] += bytes[r];
                    expectedBridgeBytes += bytes[r];
                    if (z == 0) {
                        expectedZoneABytes += bytes[r];
                    }
                }
                offset = line(records, offset, BRIDGE_PORT, micros, ZONES.get(z), false, "ipv4", bytes);
            }
            offset = line(records, offset, BRIDGE_PORT, micros, "TotalZone", true, "all", total);
            // physicalPort: 같은 칸 조합(합계 행, inbound rx tcp)을 다른 값으로. 모듈로 갈라야 bridgePort 합과 섞이지 않는다.
            offset = line(records, offset, PHYSICAL_PORT, micros, null, true, "all", new long[] {777_777L});
            // dpxStatus: 자원. 3분마다 cpu 값이 비어 있다(값 없는 레코드는 평균에서 빠진다, IR 3.21).
            TreeMap<Integer, Object> status = new TreeMap<>();
            status.put(FieldIds.CATEGORY, "metrics");
            status.put(FieldIds.METRICS_SUMMARY, false);
            if (minute % 3 != 0) {
                status.put(FieldIds.METRICS_CPU_USAGE, (double) (10 * minute));
            }
            status.put(FieldIds.METRICS_SESSION_COUNT, 100L + minute);
            records.add(new Expanded(rec(offset++, DPX_STATUS, micros, status, "status-" + minute), 0));
        }
        // DDoS 공격: a-open = 시작·계속(끝 없음 → 진행 중), a-closed = 시작·끝, 식별자 없는 레코드 하나(모으지 않는다).
        long t0 = start.getEpochSecond() * 1_000_000L;
        records.add(new Expanded(rec(offset++, ATTACK_START, t0 + 1, attack("a-open", "start", "zone-a", 5L), "o1"), 0));
        records.add(new Expanded(rec(offset++, ATTACK_START, t0 + 60_000_000L, attack("a-open", "continue", "zone-a", 9L),
                "o2"), 0));
        records.add(new Expanded(rec(offset++, ATTACK_START, t0 + 2, attack("a-closed", "start", "zone-b", 3L), "c1"), 0));
        records.add(new Expanded(rec(offset++, ATTACK_START, t0 + 120_000_000L, attack("a-closed", "end", null, null),
                "c2"), 0));
        records.add(new Expanded(rec(offset++, ATTACK_START, t0 + 3, attack(null, "start", "zone-c", 1L), "x"), 0));

        StorageLayout layout = StorageLayout.load();
        WriteResult result = new ClickHouseStoreWriter(connection, ClickHouseStoreSettings.from(ClickHouseIt.properties()),
                layout, Clock.systemUTC()).write(new TestRecords.Batch("received", 0, offset, records));
        assertEquals(WriteStatus.OK, result.status(), () -> "거절: " + result.rejected());
        engine = new ClickHouseEngine(connection, layout);
    }

    private static TreeMap<Integer, Object> attack(String id, String phase, String zone, Long rate) {
        TreeMap<Integer, Object> fields = new TreeMap<>();
        fields.put(FieldIds.CATEGORY, "ddos");
        if (id != null) {
            fields.put(FieldIds.DDOS_ATTACK_ID, id);
        }
        fields.put(FieldIds.DDOS_ATTACK_PHASE, phase);
        if (zone != null) {
            fields.put(FieldIds.DDOS_ZONE, zone);
        }
        if (rate != null) {
            fields.put(FieldIds.DDOS_RATE, rate);
        }
        return fields;
    }

    // 줄 하나를 ROWS 순서로 편다. physicalPort처럼 값이 하나뿐이면 첫 행만 낸다.
    private static long line(List<StoredRecord> out, long offset, int module, long micros, String zone, boolean summary,
            String ipVersion, long[] bytes) {
        for (int r = 0; r < bytes.length; r++) {
            TreeMap<Integer, Object> fields = new TreeMap<>();
            fields.put(FieldIds.CATEGORY, "metrics");
            fields.put(FieldIds.PROTO, (long) ROWS.get(r).proto());
            fields.put(FieldIds.BYTES, bytes[r]);
            fields.put(FieldIds.PKTS, bytes[r] / 10);
            if (zone != null) {
                fields.put(FieldIds.METRICS_STAT_ZONE, zone);
            }
            fields.put(FieldIds.METRICS_STAT_DIRECTION, ROWS.get(r).direction());
            fields.put(FieldIds.METRICS_OUTCOME, ROWS.get(r).outcome());
            fields.put(FieldIds.METRICS_SUMMARY, summary);
            fields.put(FieldIds.METRICS_STAT_IP_VERSION, ipVersion);
            String raw = r == 0 ? "line-" + module + "-" + zone + "-" + micros : "";
            out.add(new Expanded(rec(offset++, module, micros, fields, raw), r));
        }
        return offset;
    }

    private static TestRecords.Rec rec(long offset, int module, long micros, TreeMap<Integer, Object> fields,
            String raw) {
        return new TestRecords.Rec(offset, micros, micros + 1000, 0, 0, DEVICE, DDOS_TYPE, module, fields,
                raw.getBytes(StandardCharsets.UTF_8));
    }

    @AfterAll
    void cleanUp() throws Exception {
        ClickHouseIt.drop(connection);
    }

    private String sql(String query) throws Exception {
        return connection.execute(query).strip();
    }

    @Test
    void expandIndexFindsTheHeadRaw() throws Exception {
        // 머리만 원문을 가진다. 펼친 행마다 journal_offset − expand_index로 머리를 찾으면 원문이 나온다(expand.md §4.2).
        assertEquals("0\t3", sql("SELECT min(expand_index), max(expand_index) + 1 FROM log_metrics WHERE module_id = "
                + BRIDGE_PORT).replace("\n", ""));
        assertEquals(String.valueOf(MINUTES * (ZONES.size() + 1)), sql("SELECT countIf(raw != '') FROM log_metrics "
                + "WHERE module_id = " + BRIDGE_PORT));
        assertEquals("0", sql("SELECT count() FROM log_metrics AS r LEFT JOIN log_metrics AS h "
                + "ON h.journal_stream = r.journal_stream AND h.journal_generation = r.journal_generation "
                + "AND h.journal_offset = r.journal_offset - r.expand_index "
                + "WHERE r.module_id = " + BRIDGE_PORT + " AND (h.raw = '' OR h.expand_index != 0)"));
        // 펼치지 않은 테이블은 0이다.
        assertEquals("0", sql("SELECT max(expand_index) FROM log_ddos"));
    }

    @Test
    void zoneRowsAndSummaryRowsAgreeWithoutDoubleCounting() throws Exception {
        String bridge = "FROM rollup_counter_1m WHERE module_id = " + BRIDGE_PORT;
        long zones = Long.parseLong(sql("SELECT sum(sum_bytes) " + bridge + " AND summary = false"));
        long totals = Long.parseLong(sql("SELECT sum(sum_bytes) " + bridge + " AND summary AND stat_ip_version = 'all'"));
        long raw = Long.parseLong(sql("SELECT sum(bytes) FROM log_metrics WHERE module_id = " + BRIDGE_PORT
                + " AND summary = false"));
        assertEquals(expectedBridgeBytes, zones, "존별 합");
        assertEquals(expectedBridgeBytes, totals, "합계 행 = 존별 합");
        assertEquals(expectedBridgeBytes, raw, "원본 = 롤업");
        // 원본 레코드 수 = 롤업 event_count (한 번만 셌다).
        assertEquals(sql("SELECT count() FROM log_metrics"), sql("SELECT sum(event_count) FROM rollup_counter_1m"));
        assertEquals(sql("SELECT count() FROM log_metrics"), sql("SELECT sum(event_count) FROM rollup_counter_1d"));
        // 이벤트 롤업에는 카운터 레코드가 없다(expand.md §6).
        assertEquals("0", sql("SELECT count() FROM rollup_stats_1m WHERE category = 'metrics'"));
    }

    private ExecutionContext ctx() {
        return new ExecutionContext(0, Set.of(), 200_000, 0, 0, Duration.ofSeconds(60), "it-counter");
    }

    private String range() {
        return "\"time_range\":{\"from\":\"" + start + "\",\"to\":\"" + start.plus(Duration.ofHours(1)) + "\"}";
    }

    private static String eq(String field, String type, String value) {
        return "{\"op\":\"eq\",\"field\":\"" + field + "\",\"value\":{\"type\":\"" + type + "\",\"value\":" + value + "}}";
    }

    @Test
    void engineAnswersCounterWidgetFromTheRollup() throws Exception {
        // M-DD5 모양: 합계 행만 + 모듈 하나. 방향별 합.
        String filter = "{\"op\":\"and\",\"nodes\":[" + eq("category", "string", "\"metrics\"") + ","
                + eq("summary", "bool", "true") + "," + eq("stat_ip_version", "string", "\"all\"") + ","
                + eq("module_id", "int64", String.valueOf(BRIDGE_PORT)) + "]}";
        AggregationQuery query = IrReader.readAggregationQuery(Json.parse("{\"version\":\"v0\"," + range()
                + ",\"filter\":" + filter + ",\"aggregation\":{\"kind\":\"group_by\",\"fields\":[\"stat_direction\"],"
                + "\"metrics\":[{\"op\":\"sum\",\"field\":\"bytes\"}],\"limit\":10}}"), "/ir");
        AggregationOutcome outcome = engine.aggregate(query, ctx());
        assertEquals(java.util.Optional.of(true), outcome.fromRollup());
        long sum = outcome.rows().stream().mapToLong(r -> ((Number) r.get(1)).longValue()).sum();
        assertEquals(expectedBridgeBytes, sum);
        // 존별(summary = false) 한 존.
        String zoneFilter = "{\"op\":\"and\",\"nodes\":[" + eq("category", "string", "\"metrics\"") + ","
                + eq("summary", "bool", "false") + "]}";
        AggregationQuery byZone = IrReader.readAggregationQuery(Json.parse("{\"version\":\"v0\"," + range()
                + ",\"filter\":" + zoneFilter + ",\"aggregation\":{\"kind\":\"group_by\",\"fields\":[\"stat_zone\"],"
                + "\"metrics\":[{\"op\":\"sum\",\"field\":\"bytes\"}],\"limit\":10}}"), "/ir");
        AggregationOutcome zones = engine.aggregate(byZone, ctx());
        assertEquals(java.util.Optional.of(true), zones.fromRollup());
        assertTrue(zones.rows().stream().anyMatch(r -> "zone-a".equals(r.get(0))
                && ((Number) r.get(1)).longValue() == expectedZoneABytes), zones.rows().toString());
    }

    @Test
    void resourceStatesGiveMinMaxAndAvgOverRecordsWithValues() throws Exception {
        // cpu: 분 1,2,4,5,7,8의 10×분 — 0·3·6·9분은 값이 없다. avg = 합 ÷ 값 있는 수(평균의 평균 아님, IR 3.29).
        String row = sql("SELECT min(min_cpu_usage), max(max_cpu_usage), sum(sum_cpu_usage) / sum(count_cpu_usage), "
                + "sum(count_cpu_usage), sum(event_count) FROM rollup_counter_1h WHERE module_id = " + DPX_STATUS);
        assertEquals("10\t80\t45\t6\t" + MINUTES, row);
        assertEquals("100\t109", sql("SELECT min(min_session_count), max(max_session_count) FROM rollup_counter_1m "
                + "WHERE module_id = " + DPX_STATUS));
        // 값이 하나도 없는 그룹은 NULL이다(0이 아니다, IR 3.22): bridgePort 행에는 cpu가 없다.
        assertEquals("\\N\t0", sql("SELECT max(max_cpu_usage), sum(count_cpu_usage) FROM rollup_counter_1h "
                + "WHERE module_id = " + BRIDGE_PORT));
    }

    /**
     * H14: 엔진이 IR min·max·avg를 롤업 상태(min_·max_·sum_·count_, F11)로 답하고, 원본으로 답한 값과 같다(3.29).
     * 범위를 1초 어긋나게 하면 롤업을 고를 수 없어 원본으로 간다 — 그 결과가 기준이다.
     */
    @Test
    void engineAnswersMinMaxAvgFromRollupLikeRaw() throws Exception {
        String filter = "{\"op\":\"and\",\"nodes\":[" + eq("category", "string", "\"metrics\"") + ","
                + eq("module_id", "int64", String.valueOf(DPX_STATUS)) + "]}";
        String aggregation = ",\"filter\":" + filter + ",\"aggregation\":{\"kind\":\"group_by\",\"fields\":"
                + "[\"device_id\"],\"metrics\":[{\"op\":\"min\",\"field\":\"cpu_usage\"},{\"op\":\"max\",\"field\":"
                + "\"cpu_usage\"},{\"op\":\"avg\",\"field\":\"cpu_usage\"},{\"op\":\"max\",\"field\":\"session_count\"}],"
                + "\"limit\":10}}";
        AggregationQuery rollup = IrReader.readAggregationQuery(Json.parse("{\"version\":\"v0\"," + range()
                + aggregation), "/ir");
        AggregationOutcome fromRollup = engine.aggregate(rollup, ctx());
        assertEquals(java.util.Optional.of(true), fromRollup.fromRollup());
        // 값 있는 분(6개)만: min 10, max 80, avg = 270 ÷ 6 = 45(평균의 평균·전체 10분 나누기가 아니다).
        assertEquals(List.of(List.of(DEVICE, 10.0, 80.0, 45.0, 109L)), fromRollup.rows());
        String shifted = "\"time_range\":{\"from\":\"" + start.minusSeconds(1) + "\",\"to\":\""
                + start.plus(Duration.ofHours(1)) + "\"}";
        AggregationOutcome raw = engine.aggregate(IrReader.readAggregationQuery(Json.parse("{\"version\":\"v0\","
                + shifted + aggregation), "/ir"), ctx());
        assertEquals(java.util.Optional.of(false), raw.fromRollup());
        assertEquals(fromRollup.rows(), raw.rows());
        assertEquals(fromRollup.columns(), raw.columns());
        // 값이 하나도 없는 그룹은 null이다(3.22): bridgePort 행에는 cpu가 없다.
        String bridge = "{\"op\":\"and\",\"nodes\":[" + eq("category", "string", "\"metrics\"") + ","
                + eq("module_id", "int64", String.valueOf(BRIDGE_PORT)) + "]}";
        AggregationOutcome empty = engine.aggregate(IrReader.readAggregationQuery(Json.parse("{\"version\":\"v0\","
                + range() + ",\"filter\":" + bridge + ",\"aggregation\":{\"kind\":\"top_n\",\"field\":\"device_id\","
                + "\"metric\":{\"op\":\"avg\",\"field\":\"cpu_usage\"},\"limit\":5}}"), "/ir"), ctx());
        assertEquals(java.util.Optional.of(true), empty.fromRollup());
        assertEquals(1, empty.rows().size());
        assertEquals(null, empty.rows().get(0).get(1));
    }

    @Test
    void attackStateViewSeparatesOpenAndClosedAttacks() throws Exception {
        String rows = sql("SELECT attack_id, zone, phases, attack_state, peak_rate, events, "
                + "dateDiff('second', started_at, last_seen) FROM ddos_attacks ORDER BY attack_id");
        // a-closed: 시작·끝(끝 로그에 존·속도 없음 → 시작의 값), a-open: 시작·계속 = 단계 2개여도 끝이 없으니 진행 중.
        // 지속 시간은 초 경계 차이다(시작이 정각 + 몇 µs).
        assertEquals("a-closed\tzone-b\t2\tclosed\t3\t2\t120\n"
                + "a-open\tzone-a\t2\topen\t9\t2\t60", rows);
        // 식별자 없는 레코드는 모으지 않았다.
        assertEquals("2", sql("SELECT count() FROM ddos_attacks"));
    }
}
