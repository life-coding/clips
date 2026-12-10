package dev.clipsplatform.data.store.clickhouse.it;

// H15: IR 원천 attacks(spec/ir/README.md §3.3, S8·S9)를 ClickHouse(공격 상태 표·뷰)가 기준 구현과 같은 표·행으로 답하는지,
// 그리고 카운터 롤업의 avg가 "합 ÷ 값 있는 수"(평균의 평균이 아님, 3.29)인지 공유 ClickHouse에서 본다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.AggregationOutcome;
import dev.clipsplatform.data.query.ExecutionContext;
import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryEngine;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.ResultColumn;
import dev.clipsplatform.data.query.ResultFieldCursor;
import dev.clipsplatform.data.query.SearchOutcome;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.ir.Source;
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
class AttackSourceParityTest {

    private static final int TENANT = 0;
    private static final int OTHER_TENANT = 7;
    private static final int DDOS_TYPE = 3;
    private static final long RESOURCE_DEVICE = 23;

    private ClickHouseConnection connection;
    private ClickHouseEngine engine;
    private InMemoryQueryEngine memory;
    /** 기간 시작. 정시라 롤업(1h)을 고를 수 있다. */
    private Instant t0;
    private long offset;

    @BeforeAll
    void load() throws Exception {
        connection = ClickHouseIt.connection();
        ClickHouseIt.recreate(connection);
        // 지금 가까이: 보관 기간(metrics 30일, ddos·threat 180일) 안. 기간 [t0, t0 + 24h)의 끝도 지금보다 앞이다.
        t0 = Instant.now().truncatedTo(ChronoUnit.HOURS).minus(Duration.ofHours(26));
        List<TestRecords.Rec> records = new ArrayList<>();
        // A-1(장비 21): 시작·계속 — 진행 중, 존 철자 둘(코드 포인트 최대 Zone-B).
        records.add(ddos(TENANT, 21, 9 * 60, "A-1", "start", 100L, "Zone-A"));
        records.add(ddos(TENANT, 21, 9 * 60 + 30, "A-1", "continue", 300L, "Zone-B"));
        // A-2: 기간 앞에서 시작해 걸친 끝난 공격. ddos 속도 없음, 연결된 탐지 레코드(구간 밖 5000 포함)가 최고치.
        records.add(ddos(TENANT, 21, -60, "A-2", "start", null, "zone-a"));
        records.add(ddos(TENANT, 21, 60, "A-2", "end", null, "zone-a"));
        records.add(threat(TENANT, 21, -7 * 24 * 60, "A-2", 5000L));
        records.add(threat(TENANT, 21, 30, "A-2", 700L));
        // A-3: 기간과 겹치지 않는다.
        records.add(ddos(TENANT, 21, -3 * 24 * 60, "A-3", "start", 50L, "zone-a"));
        records.add(ddos(TENANT, 21, -3 * 24 * 60 + 60, "A-3", "end", 60L, "zone-a"));
        // a-1: A-1과 다른 공격(cs). 라벨과 철자가 다른 단계는 세지 않는다 → 진행 중, 단계 0개.
        records.add(ddos(TENANT, 21, 5 * 60, "a-1", "START", null, null));
        // 장비 22의 A-1은 다른 공격이다.
        records.add(ddos(TENANT, 22, 10 * 60, "A-1", "start", 10L, "Zone-C"));
        // 탐지 레코드만 있는 A-9는 행이 아니다. 다른 장비의 A-2 탐지는 장비 21의 A-2에 붙지 않는다.
        records.add(threat(TENANT, 21, 3 * 60, "A-9", 9999L));
        records.add(threat(TENANT, 22, 3 * 60, "A-2", 8888L));
        // 다른 테넌트.
        records.add(ddos(OTHER_TENANT, 21, 9 * 60, "A-1", "start", 1L, "zone-a"));
        // 카운터 자원(dpxStatus): t0+2h에 cpu 100 한 번, t0+3h에 0 세 번. 시간 롤업 둘의 평균의 평균은 50, 정답은 25.
        records.add(status(2 * 60, 100.0));
        records.add(status(3 * 60, 0.0));
        records.add(status(3 * 60 + 1, 0.0));
        records.add(status(3 * 60 + 2, 0.0));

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

    // ------------------------------------------------------------------ 집계

    static Stream<String[]> aggregations() {
        String phases = "{\"op\":\"eq\",\"field\":\"attack_phases\",\"value\":{\"type\":\"string\",\"value\":\"end\"}}";
        return Stream.of(
                new String[] {"건수", null, "{\"kind\":\"count\"}"},
                new String[] {"진행 중(ci)", "{\"op\":\"eq\",\"field\":\"attack_state\",\"value\":{\"type\":\"string\","
                        + "\"value\":\"OPEN\"}}", "{\"kind\":\"count\"}"},
                new String[] {"공격 표(q17 모양)", null, "{\"kind\":\"group_by\",\"fields\":[\"device_id\",\"attack_id\","
                        + "\"zone\",\"attack_state\"],\"metrics\":[{\"op\":\"min\",\"field\":\"attack_started_at\","
                        + "\"alias\":\"s\"},{\"op\":\"max\",\"field\":\"attack_last_seen\",\"alias\":\"l\"},"
                        + "{\"op\":\"max\",\"field\":\"attack_peak_rate\",\"alias\":\"p\"},"
                        + "{\"op\":\"max\",\"field\":\"attack_phase_count\",\"alias\":\"n\"},"
                        + "{\"op\":\"sum\",\"field\":\"attack_events\",\"alias\":\"e\"}],\"sort\":[{\"key\":\"device_id\","
                        + "\"order\":\"asc\"},{\"key\":\"attack_id\",\"order\":\"asc\"}],\"limit\":100}"},
                new String[] {"존 top_n(ci 묶음)", null, "{\"kind\":\"top_n\",\"field\":\"zone\",\"limit\":10}"},
                new String[] {"공격 ID 고유 수", null, "{\"kind\":\"distinct_count\",\"field\":\"attack_id\","
                        + "\"approximate\":false}"},
                new String[] {"상태별 속도", null, "{\"kind\":\"group_by\",\"fields\":[\"attack_state\"],\"metrics\":["
                        + "{\"op\":\"avg\",\"field\":\"attack_peak_rate\"},{\"op\":\"min\",\"field\":\"attack_peak_rate\"},"
                        + "{\"op\":\"count\"}],\"limit\":10}"},
                new String[] {"장비 유형(int32 차원)", null, "{\"kind\":\"group_by\",\"fields\":[\"device_type\","
                        + "\"attack_phase_count\"],\"metrics\":[{\"op\":\"count\"}],\"limit\":10}"},
                new String[] {"단계 목록 원소", phases, "{\"kind\":\"count\"}"},
                new String[] {"존 eq(ci)", "{\"op\":\"eq\",\"field\":\"zone\",\"value\":{\"type\":\"string\","
                        + "\"value\":\"ZONE-A\"}}", "{\"kind\":\"count\"}"},
                new String[] {"속도 범위·존 있음", "{\"op\":\"and\",\"nodes\":[{\"op\":\"range\",\"field\":"
                        + "\"attack_peak_rate\",\"from\":{\"type\":\"int64\",\"value\":100}},{\"op\":\"exists\","
                        + "\"field\":\"zone\"}]}", "{\"kind\":\"count\"}"},
                new String[] {"속도 없음", "{\"op\":\"not\",\"node\":{\"op\":\"exists\",\"field\":\"attack_peak_rate\"}}",
                        "{\"kind\":\"count\"}"},
                new String[] {"부분 일치·in", "{\"op\":\"or\",\"nodes\":[{\"op\":\"contains\",\"field\":\"attack_id\","
                        + "\"value\":\"-2\"},{\"op\":\"in\",\"field\":\"attack_id\",\"values\":[{\"type\":\"string\","
                        + "\"value\":\"a-1\"}]}]}", "{\"kind\":\"group_by\",\"fields\":[\"attack_id\"],\"metrics\":["
                        + "{\"op\":\"count\"}],\"limit\":10}"},
                new String[] {"대소문자 구분 시작 일치", "{\"op\":\"starts_with\",\"field\":\"attack_id\",\"value\":\"A\","
                        + "\"case_sensitive\":true}", "{\"kind\":\"count\"}"});
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("aggregations")
    void aggregationMatchesInMemory(String name, String filter, String aggregation) throws Exception {
        AggregationQuery query = aggregation(filter, aggregation);
        AggregationOutcome expected = memory.aggregate(query, ctx(TENANT));
        AggregationOutcome actual = engine.aggregate(query, ctx(TENANT));
        assertEquals(columns(expected.columns()), columns(actual.columns()), name);
        assertEquals(rows(expected.rows()), rows(actual.rows()), name);
        assertTrue(actual.fromRollup().isEmpty(), "공격 행은 롤업을 쓰지 않는다 — from_rollup을 비운다");
    }

    @Test
    void attackRowsHaveTheSpecValues() throws Exception {
        AggregationOutcome table = engine.aggregate(aggregation(null, aggregations().toList().get(2)[2]),
                ctx(TENANT));
        List<String> rows = new ArrayList<>();
        for (List<Object> row : table.rows()) {
            // 시각 칸(4·5)은 기준 구현 대조(aggregationMatchesInMemory)가 본다. 여기서는 공격마다의 값을 본다.
            List<Object> values = new ArrayList<>(row);
            values.remove(5);
            values.remove(4);
            rows.add(rows(List.of(values)).get(0));
        }
        assertEquals(List.of("21 | A-1 | Zone-B | open | 300 | 2 | 2",
                // 연결된 탐지 레코드(S9): 공격 구간 밖의 5000까지, 다른 장비의 8888은 아니다.
                "21 | A-2 | zone-a | closed | 5000 | 2 | 2",
                // 라벨과 철자가 다른 단계(START)는 세지 않는다 → 진행 중, 단계 0개, 존·속도 없음.
                "21 | a-1 | null | open | null | 0 | 1",
                "22 | A-1 | Zone-C | open | 10 | 1 | 1"), rows);
        // 다른 테넌트의 공격은 보이지 않는다.
        assertEquals(List.of("1"), rows(engine.aggregate(aggregation(null, "{\"kind\":\"count\"}"),
                ctx(OTHER_TENANT)).rows()));
    }

    @Test
    void countAndTimeSeries() throws Exception {
        SearchQuery all = search("", 100);
        assertEquals(memory.count(all.toCountQuery(), ctx(TENANT)).count(),
                engine.count(all.toCountQuery(), ctx(TENANT)).count());
        assertEquals(4, engine.count(all.toCountQuery(), ctx(TENANT)).count());
        assertTrue(engine.capabilities().supportsSource(Source.ATTACKS));
        // S13 시계열: 버킷 = 공격 시작 시각, 기간 안에 시작한 공격만(§3.3). 기간 앞에서 시작한 A-2는 없다.
        for (String series : List.of(
                "{\"kind\":\"time_series\",\"interval\":\"1h\",\"metrics\":[{\"op\":\"count\"},"
                        + "{\"op\":\"max\",\"field\":\"attack_peak_rate\",\"alias\":\"peak\"}]}",
                "{\"kind\":\"time_series\",\"interval\":\"1d\",\"group_by\":[\"zone\"],\"limit\":5,"
                        + "\"metrics\":[{\"op\":\"count\"},{\"op\":\"sum\",\"field\":\"attack_events\"}]}")) {
            AggregationQuery query = aggregation(null, series);
            AggregationOutcome expected = memory.aggregate(query, ctx(TENANT));
            AggregationOutcome actual = engine.aggregate(query, ctx(TENANT));
            assertEquals(columns(expected.columns()), columns(actual.columns()), series);
            assertEquals(rows(expected.rows()), rows(actual.rows()), series);
            assertTrue(!actual.rows().isEmpty(), series);
        }
    }

    // ------------------------------------------------------------------ 검색

    static Stream<String> searches() {
        return Stream.of(
                // q18 모양: 기본 정렬(시작 시각 내림차순), 투영.
                "\"fields\":[\"attack_id\",\"zone\"]",
                // 값 없는 키를 가진 정렬(속도 오름차순: 값 없음이 앞) + 필터.
                "\"filter\":{\"op\":\"ne\",\"field\":\"attack_state\",\"value\":{\"type\":\"string\",\"value\":\"x\"}},"
                        + "\"sort\":[{\"field\":\"attack_peak_rate\",\"order\":\"asc\"}]",
                // 같은 값(공격 상태)만으로 정렬 — 나머지 순서는 tiebreaker(공격 키)가 정한다.
                "\"sort\":[{\"field\":\"attack_state\",\"order\":\"desc\"}]");
    }

    @ParameterizedTest
    @MethodSource("searches")
    void searchWalksTheSameRowsAsInMemory(String rest) throws Exception {
        List<String> expected = walk(memory, search(rest, 1));
        List<String> actual = walk(engine, search(rest, 1));
        assertEquals(expected, actual);
        assertEquals(4, actual.size());
        assertEquals(walk(memory, search(rest, 100)), actual, "한 페이지로 읽어도 같은 순서다");
        // 투영과 무관하게 시작·마지막 시각이 있고 원본은 없다.
        assertTrue(actual.get(0).contains("attack_started_at=") && actual.get(0).contains("attack_last_seen=")
                && actual.get(0).endsWith("raw=-"), actual.get(0));
    }

    @Test
    void recordCursorIsNotAnAttackCursor() throws Exception {
        SearchQuery records = IrReader.readSearchQuery(Json.parse("{\"version\":\"v0\"," + range() + ",\"limit\":1}"),
                "/ir");
        String cursor = engine.search(records, ctx(TENANT), row -> true).nextCursor().orElseThrow();
        SearchQuery attacks = new SearchQuery(Optional.empty(), records.timeRange(), Optional.empty(), List.of(),
                Optional.of(cursor), Optional.of(1), List.of(), Source.ATTACKS);
        QueryException e = assertThrows(QueryException.class, () -> engine.search(attacks, ctx(TENANT), row -> true));
        assertEquals(ProblemTypes.INVALID_CURSOR, e.problemType());
    }

    // ------------------------------------------------------------------ 카운터 롤업 avg (3.29)

    @Test
    void counterRollupAverageIsSumOverValuedCountNotAverageOfAverages() throws Exception {
        String filter = "{\"op\":\"and\",\"nodes\":[{\"op\":\"eq\",\"field\":\"category\",\"value\":{\"type\":\"string\","
                + "\"value\":\"metrics\"}},{\"op\":\"eq\",\"field\":\"device_id\",\"value\":{\"type\":\"int64\",\"value\":"
                + RESOURCE_DEVICE + "}}]}";
        String aggregation = ",\"filter\":" + filter + ",\"aggregation\":{\"kind\":\"group_by\",\"fields\":[\"device_id\"],"
                + "\"metrics\":[{\"op\":\"avg\",\"field\":\"cpu_usage\"},{\"op\":\"min\",\"field\":\"cpu_usage\"},"
                + "{\"op\":\"max\",\"field\":\"cpu_usage\"}],\"limit\":10}}";
        String aligned = "\"time_range\":{\"from\":\"" + t0.plus(Duration.ofHours(2)) + "\",\"to\":\""
                + t0.plus(Duration.ofHours(4)) + "\"}";
        AggregationQuery query = IrReader.readAggregationQuery(Json.parse("{\"version\":\"v0\"," + aligned
                + aggregation), "/ir");
        AggregationOutcome fromRollup = engine.aggregate(query, ctx(TENANT));
        assertEquals(Optional.of(true), fromRollup.fromRollup());
        assertEquals(List.of(List.of(RESOURCE_DEVICE, 25.0, 0.0, 100.0)), fromRollup.rows(),
                "(100 + 0 + 0 + 0) ÷ 4 — 시간 버킷 평균의 평균(50)이 아니다");
        assertNotEquals(50.0, fromRollup.rows().get(0).get(1));
        // 범위를 1초 어긋나게 하면 원본에서 답한다 — 같은 표.
        String shifted = "\"time_range\":{\"from\":\"" + t0.plus(Duration.ofHours(2)).minusSeconds(1) + "\",\"to\":\""
                + t0.plus(Duration.ofHours(4)) + "\"}";
        AggregationOutcome raw = engine.aggregate(IrReader.readAggregationQuery(Json.parse("{\"version\":\"v0\","
                + shifted + aggregation), "/ir"), ctx(TENANT));
        assertEquals(Optional.of(false), raw.fromRollup());
        assertEquals(fromRollup.rows(), raw.rows());
        assertEquals(columns(fromRollup.columns()), columns(raw.columns()));
        // 기준 구현과도 같다.
        assertEquals(rows(memory.aggregate(query, ctx(TENANT)).rows()), rows(fromRollup.rows()));
    }

    // ------------------------------------------------------------------ 도우미

    private String range() {
        return "\"time_range\":{\"from\":\"" + t0 + "\",\"to\":\"" + t0.plus(Duration.ofHours(24)) + "\"}";
    }

    private AggregationQuery aggregation(String filter, String aggregation) throws Exception {
        return IrReader.readAggregationQuery(Json.parse("{\"version\":\"v0\",\"source\":\"attacks\"," + range()
                + (filter == null ? "" : ",\"filter\":" + filter) + ",\"aggregation\":" + aggregation + "}"), "/ir");
    }

    private SearchQuery search(String rest, int limit) throws Exception {
        return IrReader.readSearchQuery(Json.parse("{\"version\":\"v0\",\"source\":\"attacks\"," + range()
                + (rest.isEmpty() ? "" : "," + rest) + ",\"limit\":" + limit + "}"), "/ir");
    }

    private static ExecutionContext ctx(int tenant) {
        return new ExecutionContext(tenant, Set.of(), 100_000, 0, 0, Duration.ofSeconds(60), "it");
    }

    /** 커서로 끝까지 읽은 행들(시각 + 이름순 필드 + 원본). */
    private static List<String> walk(QueryEngine engine, SearchQuery first) throws QueryException {
        List<String> out = new ArrayList<>();
        SearchQuery query = first;
        for (int page = 0; page < 50; page++) {
            SearchOutcome outcome = engine.search(query, ctx(TENANT), row -> {
                out.add(render(row));
                return true;
            });
            if (outcome.nextCursor().isEmpty()) {
                return out;
            }
            query = new SearchQuery(query.comment(), query.timeRange(), query.filter(), query.sort(),
                    outcome.nextCursor(), query.limit(), query.fields(), query.source());
        }
        throw new AssertionError("페이지가 끝나지 않는다");
    }

    private static String render(dev.clipsplatform.data.query.ResultRow row) {
        TreeMap<String, String> fields = new TreeMap<>();
        ResultFieldCursor cursor = row.fields();
        while (cursor.next()) {
            String value = switch (cursor.type()) {
                case STRING, COUNTRY -> cursor.stringValue().toString();
                case INT32, INT64 -> Long.toString(cursor.longValue());
                case TIMESTAMP -> Long.toString(cursor.timestampMicrosValue());
                case STRING_LIST -> cursor.stringListValue().toString();
                default -> cursor.type().toString();
            };
            fields.put(cursor.name(), cursor.type() + ":" + value);
        }
        StringBuilder text = new StringBuilder().append(row.timeMicros()).append(' ');
        fields.forEach((name, value) -> text.append(name).append('=').append(value).append(' '));
        return text.append("raw=").append(row.raw().map(b -> new String(b, StandardCharsets.UTF_8)).orElse("-"))
                .toString();
    }

    private static List<String> columns(List<ResultColumn> columns) {
        List<String> out = new ArrayList<>();
        for (ResultColumn c : columns) {
            out.add(c.name() + ":" + c.role() + ":" + c.type());
        }
        return out;
    }

    private static List<String> rows(List<List<Object>> rows) {
        List<String> out = new ArrayList<>();
        for (List<Object> row : rows) {
            List<String> cells = new ArrayList<>();
            for (Object cell : row) {
                cells.add(cell instanceof Number n ? new java.math.BigDecimal(n.toString()).stripTrailingZeros()
                        .toPlainString() : String.valueOf(cell));
            }
            out.add(String.join(" | ", cells));
        }
        return out;
    }

    private TestRecords.Rec ddos(int tenant, long device, long minutes, String attack, String phase, Long rate,
            String zone) {
        TreeMap<Integer, Object> fields = new TreeMap<>();
        fields.put(FieldIds.CATEGORY, "ddos");
        fields.put(FieldIds.DDOS_ATTACK_ID, attack);
        fields.put(FieldIds.DDOS_ATTACK_PHASE, phase);
        if (rate != null) {
            fields.put(FieldIds.DDOS_RATE, rate);
        }
        if (zone != null) {
            fields.put(FieldIds.DDOS_ZONE, zone);
        }
        return rec(tenant, device, minutes, Modules.MODULE_ATTACK_START, fields);
    }

    private TestRecords.Rec threat(int tenant, long device, long minutes, String attack, long rate) {
        TreeMap<Integer, Object> fields = new TreeMap<>();
        fields.put(FieldIds.CATEGORY, "threat");
        fields.put(FieldIds.THREAT_THREAT_ATTACK_ID, attack);
        fields.put(FieldIds.THREAT_THREAT_RATE, rate);
        return rec(tenant, device, minutes, Modules.MODULE_DPXIPS, fields);
    }

    private TestRecords.Rec status(long minutes, double cpu) {
        TreeMap<Integer, Object> fields = new TreeMap<>();
        fields.put(FieldIds.CATEGORY, "metrics");
        fields.put(FieldIds.METRICS_SUMMARY, false);
        fields.put(FieldIds.METRICS_CPU_USAGE, cpu);
        return rec(TENANT, RESOURCE_DEVICE, minutes, Modules.MODULE_DPXSTATUS, fields);
    }

    private TestRecords.Rec rec(int tenant, long device, long minutes, int module, TreeMap<Integer, Object> fields) {
        // 같은 분에 둘 이상이면 µs로 가른다(오프셋 = 순서). 정시 + 5초: 1h 롤업 버킷 안.
        long micros = (t0.getEpochSecond() + minutes * 60L + 5) * 1_000_000L + offset;
        TestRecords.Rec rec = new TestRecords.Rec(offset, micros, micros + 1000, tenant, 0, device, DDOS_TYPE, module,
                fields, ("raw-" + offset).getBytes(StandardCharsets.UTF_8));
        offset++;
        return rec;
    }
}
