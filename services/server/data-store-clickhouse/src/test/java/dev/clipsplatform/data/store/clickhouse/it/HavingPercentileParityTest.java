package dev.clipsplatform.data.store.clickhouse.it;

// H19: S13 집계 뒤 조건(having, spec/ir/README.md §3.6)과 백분위(percentile, §3.5)를 ClickHouse가 기준 구현과 같게 답하는지 공유
// ClickHouse에서 본다. 레코드 3천 건 남짓(한 묶음) — dev 프로필의 질의 메모리 상한 1 GiB와 무관한 크기. 근사 백분위가 t-digest의
// 압축을 실제로 거치도록 한 그룹의 값 수를 2천 개로 둔다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.AggregationOutcome;
import dev.clipsplatform.data.query.ExecutionContext;
import dev.clipsplatform.data.query.ResultColumn;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import dev.clipsplatform.data.query.memory.MemoryRecord;
import dev.clipsplatform.data.schema.FieldIds;
import dev.clipsplatform.data.schema.Modules;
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
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("clickhouse")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HavingPercentileParityTest {

    private static final int TENANT = 0;
    private static final long SECOND = 1_000_000L;

    private ClickHouseConnection connection;
    private ClickHouseEngine engine;
    private InMemoryQueryEngine memory;
    /** 기간 시작(정시). 기간은 [t0, t0 + 6h) — 롤업(1h)을 고를 수 있는 롤업을 고를 수 있는 기간에서도 percentile은 원본이다. */
    private Instant t0;
    private long offset;

    @BeforeAll
    void load() throws Exception {
        connection = ClickHouseIt.connection();
        ClickHouseIt.recreate(connection);
        t0 = Instant.now().truncatedTo(ChronoUnit.HOURS).minus(Duration.ofHours(8));
        Random random = new Random(19);
        List<TestRecords.Rec> records = new ArrayList<>();
        // 느린 스캐너 10.0.0.5: 기록 25건, 포트 25개(1000~1024) — 건수 순위로는 하위지만 고유 포트 ≥ 20.
        for (int i = 0; i < 25; i++) {
            records.add(traffic(i * 60L, "10.0.0.5", "192.0.2.1", 1000 + i, "ssh", 100L + i));
        }
        // 시끄러운 출발지 10.0.0.6: 2,000건, 포트 5개. 바이트는 치우친 분포(대부분 작고 가끔 아주 큼) — http 앱.
        for (int i = 0; i < 2000; i++) {
            long bytes = random.nextInt(20) == 0 ? 1_000_000L + random.nextInt(9_000_000) : random.nextInt(5_000);
            records.add(traffic(i * 7L, "10.0.0.6", "192.0.2." + (2 + i % 3), 80 + i % 5, "http", bytes));
        }
        // 넓게 두드리는 10.0.0.7: 목적지 30곳, 포트 하나 — 고유 목적지 ≥ 20.
        for (int i = 0; i < 30; i++) {
            records.add(traffic(i * 90L, "10.0.0.7", "198.51.100." + i, 443, "https", 1000L * i));
        }
        // 바이트 값이 없는 dns 레코드: percentile·avg 입력이 없어 null(3.31) — having은 거짓(3.38).
        for (int i = 0; i < 5; i++) {
            records.add(traffic(600 + i * 30L, "10.0.0.8", "192.0.2.53", 53, "dns", null));
        }
        StorageLayout layout = StorageLayout.load();
        WriteResult result = new ClickHouseStoreWriter(connection, ClickHouseStoreSettings.from(ClickHouseIt.properties()),
                layout, Clock.systemUTC()).write(TestRecords.batch(records));
        assertEquals(WriteStatus.OK, result.status(), () -> "거절: " + result.rejected());
        engine = new ClickHouseEngine(connection, layout);
        List<MemoryRecord> memoryRecords = new ArrayList<>();
        records.forEach(r -> memoryRecords.add(TestRecords.memory(r)));
        memory = new InMemoryQueryEngine(memoryRecords);
    }

    @AfterAll
    void cleanUp() throws Exception {
        ClickHouseIt.drop(connection);
    }

    static Stream<String[]> exactQueries() {
        String traffic = "{\"op\":\"eq\",\"field\":\"category\",\"value\":{\"type\":\"string\",\"value\":\"traffic\"}}";
        return Stream.of(
                new String[] {"q20 느린 스캔(고유 포트 ≥ 20)", traffic, "{\"kind\":\"group_by\",\"fields\":[\"src_ip\"],"
                        + "\"metrics\":[{\"op\":\"distinct_count\",\"field\":\"dst_port\",\"alias\":\"ports\","
                        + "\"approximate\":false},{\"op\":\"count\"}],\"having\":[{\"key\":\"ports\",\"op\":\"gte\","
                        + "\"value\":{\"type\":\"int64\",\"value\":20}}],\"sort\":[{\"key\":\"ports\",\"order\":\"desc\"}],"
                        + "\"limit\":1}"},
                new String[] {"조건 둘(and)·double 리터럴·limit은 조건 뒤", traffic, "{\"kind\":\"group_by\",\"fields\":["
                        + "\"src_ip\"],\"metrics\":[{\"op\":\"count\"},{\"op\":\"avg\",\"field\":\"bytes\",\"alias\":\"avg_b\"}],"
                        + "\"having\":[{\"key\":\"count\",\"op\":\"lt\",\"value\":{\"type\":\"int64\",\"value\":1000}},"
                        + "{\"key\":\"avg_b\",\"op\":\"gte\",\"value\":{\"type\":\"double\",\"value\":100.5}}],\"limit\":10}"},
                new String[] {"null 지표는 ne도 거짓", traffic, "{\"kind\":\"group_by\",\"fields\":[\"app\"],"
                        + "\"metrics\":[{\"op\":\"max\",\"field\":\"bytes\",\"alias\":\"top\"}],\"having\":[{\"key\":\"top\","
                        + "\"op\":\"ne\",\"value\":{\"type\":\"int64\",\"value\":-1}}],\"limit\":10}"},
                new String[] {"시각 지표 having(timestamp 리터럴)", traffic, "{\"kind\":\"group_by\",\"fields\":[\"src_ip\"],"
                        + "\"metrics\":[{\"op\":\"min\",\"field\":\"event_time\",\"alias\":\"first\"}],\"having\":[{\"key\":"
                        + "\"first\",\"op\":\"gt\",\"value\":{\"type\":\"timestamp\",\"value\":\"%T0+60s%\"}}],\"limit\":10}"},
                new String[] {"정확 백분위 p1·p50·p99(int64), 값 없는 그룹 null", traffic, "{\"kind\":\"group_by\","
                        + "\"fields\":[\"app\"],\"metrics\":[{\"op\":\"percentile\",\"field\":\"bytes\",\"p\":1,"
                        + "\"approximate\":false},{\"op\":\"percentile\",\"field\":\"bytes\",\"p\":50,\"approximate\":false},"
                        + "{\"op\":\"percentile\",\"field\":\"bytes\",\"p\":99,\"approximate\":false,\"alias\":\"tail\"}],"
                        + "\"sort\":[{\"key\":\"tail\",\"order\":\"desc\"}],\"limit\":10}"},
                new String[] {"정확 백분위에 having, int32 필드", traffic, "{\"kind\":\"group_by\",\"fields\":[\"src_ip\"],"
                        + "\"metrics\":[{\"op\":\"percentile\",\"field\":\"dst_port\",\"p\":90,\"approximate\":false}],"
                        + "\"having\":[{\"key\":\"p90_dst_port\",\"op\":\"gte\",\"value\":{\"type\":\"int64\",\"value\":84}}],"
                        + "\"limit\":10}"},
                new String[] {"top_n 순위 지표가 정확 백분위", traffic, "{\"kind\":\"top_n\",\"field\":\"app\",\"limit\":3,"
                        + "\"metric\":{\"op\":\"percentile\",\"field\":\"bytes\",\"p\":95,\"approximate\":false}}"});
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("exactQueries")
    void exactMatchesInMemory(String name, String filter, String aggregation) throws Exception {
        AggregationQuery query = query(filter, aggregation);
        AggregationOutcome expected = memory.aggregate(query, ctx());
        AggregationOutcome actual = engine.aggregate(query, ctx());
        assertTrue(!expected.rows().isEmpty(), "데이터가 질의를 덮어야 대조가 뜻이 있다: " + name);
        assertEquals(columns(expected.columns()), columns(actual.columns()), name);
        assertEquals(expected.rows(), actual.rows(), name);
    }

    @Test
    void slowScannerIsFoundBeyondTheCountRanking() throws Exception {
        AggregationOutcome outcome = engine.aggregate(query(exactQueries().toList().get(0)[1],
                exactQueries().toList().get(0)[2]), ctx());
        // limit 1인데도 건수 2,000의 10.0.0.6이 아니라 조건에 맞는 10.0.0.5다(limit은 조건 뒤, 3.36).
        assertEquals(List.of(List.of("10.0.0.5", 25L, 25L)), outcome.rows());
    }

    @Test
    void approximatePercentileIsWithinOnePercentRank() throws Exception {
        String traffic = "{\"op\":\"eq\",\"field\":\"category\",\"value\":{\"type\":\"string\",\"value\":\"traffic\"}}";
        AggregationQuery q23 = query(traffic, "{\"kind\":\"group_by\",\"fields\":[\"app\"],\"metrics\":["
                + "{\"op\":\"percentile\",\"field\":\"bytes\",\"p\":50},{\"op\":\"percentile\",\"field\":\"bytes\",\"p\":95},"
                + "{\"op\":\"percentile\",\"field\":\"bytes\",\"p\":99,\"approximate\":false},{\"op\":\"count\"}],"
                + "\"sort\":[{\"key\":\"count\",\"order\":\"desc\"}],\"limit\":20}");
        int checked = PercentileParity.assertWithinRankError(memory, engine, q23, ctx());
        assertTrue(checked >= 6, "근사 칸 2개 × 값 있는 그룹 3개 이상: " + checked);
        // 백분위는 롤업 상태가 없어 원본에서 답한다(3.34).
        assertEquals(Optional.of(false), engine.aggregate(q23, ctx()).fromRollup());
    }

    // ------------------------------------------------------------------ 도우미

    private AggregationQuery query(String filter, String aggregation) throws Exception {
        String json = "{\"version\":\"v0\",\"time_range\":{\"from\":\"" + t0 + "\",\"to\":\"" + t0.plus(Duration.ofHours(6))
                + "\"},\"filter\":" + filter + ",\"aggregation\":" + aggregation.replace("%T0+60s%",
                        t0.plusSeconds(60).toString()) + "}";
        return IrReader.readAggregationQuery(Json.parse(json), "/ir");
    }

    private static ExecutionContext ctx() {
        return new ExecutionContext(TENANT, Set.of(), 100_000, 0, 0, Duration.ofSeconds(60), "it");
    }

    private static List<String> columns(List<ResultColumn> columns) {
        List<String> out = new ArrayList<>();
        for (ResultColumn c : columns) {
            out.add(c.name() + ":" + c.role() + ":" + c.type());
        }
        return out;
    }

    private TestRecords.Rec traffic(long seconds, String src, String dst, long port, String app, Long bytes) {
        TreeMap<Integer, Object> fields = new TreeMap<>();
        fields.put(FieldIds.CATEGORY, "traffic");
        fields.put(FieldIds.ACTION, "allow");
        fields.put(FieldIds.SRC_IP, TestRecords.ip(src));
        fields.put(FieldIds.DST_IP, TestRecords.ip(dst));
        fields.put(FieldIds.DST_PORT, port);
        fields.put(FieldIds.TRAFFIC_APP, app);
        if (bytes != null) {
            fields.put(FieldIds.BYTES, bytes);
        }
        // 정시 + 5초부터: 1h 롤업 버킷 안. 같은 초에 둘 이상이면 µs로 가른다.
        long micros = (t0.getEpochSecond() + 5 + seconds) * SECOND + offset;
        TestRecords.Rec rec = new TestRecords.Rec(offset, micros, micros + 1000, TENANT, 0, 41, 3,
                Modules.MODULE_TRAFFIC_ALLOW, fields, ("raw-" + offset).getBytes(StandardCharsets.UTF_8));
        offset++;
        return rec;
    }
}
