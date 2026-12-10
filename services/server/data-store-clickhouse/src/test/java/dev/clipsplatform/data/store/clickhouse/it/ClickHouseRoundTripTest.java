package dev.clipsplatform.data.store.clickhouse.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.AggregationOutcome;
import dev.clipsplatform.data.query.ExecutionContext;
import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryEngine;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.QueryTimeoutException;
import dev.clipsplatform.data.query.ResultColumn;
import dev.clipsplatform.data.query.ResultFieldCursor;
import dev.clipsplatform.data.query.SearchOutcome;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import dev.clipsplatform.data.query.memory.MemoryRecord;
import dev.clipsplatform.data.store.RejectedRecord;
import dev.clipsplatform.data.store.WriteResult;
import dev.clipsplatform.data.store.WriteStatus;
import dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout;
import dev.clipsplatform.data.store.clickhouse.http.ClickHouseConnection;
import dev.clipsplatform.data.store.clickhouse.query.ClickHouseEngine;
import dev.clipsplatform.data.store.clickhouse.writer.ClickHouseStoreSettings;
import dev.clipsplatform.data.store.clickhouse.writer.ClickHouseStoreWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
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

/**
 * 공유 ClickHouse(clips_f)에서: writer → insert → ClickHouseEngine 조회 왕복, 중복 처리, 거절, 테넌트 격리,
 * 스캔 상한, 시간 상한 취소, 그리고 {@code spec/ir/examples/} 전부를 기준 구현과 같은 데이터로 돌려 대조한다.
 */
@Tag("clickhouse")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ClickHouseRoundTripTest {

    private static final int RECORDS = 3000;
    private static final int TENANT = 0;

    private ClickHouseConnection connection;
    private List<TestRecords.Rec> records;
    private ClickHouseEngine engine;
    private InMemoryQueryEngine memory;

    @BeforeAll
    void load() throws Exception {
        connection = ClickHouseIt.connection();
        ClickHouseIt.recreate(connection);
        records = TestRecords.generate(RECORDS, 20261202L);
        ClickHouseStoreWriter writer = writer();
        for (int from = 0; from < records.size(); from += 500) {
            WriteResult result = writer.write(TestRecords.batch(records.subList(from, Math.min(records.size(),
                    from + 500))));
            assertEquals(WriteStatus.OK, result.status(), () -> result.rejected().toString());
        }
        engine = new ClickHouseEngine(connection, StorageLayout.load());
        List<MemoryRecord> memoryRecords = new ArrayList<>();
        records.forEach(r -> memoryRecords.add(TestRecords.memory(r)));
        memory = new InMemoryQueryEngine(memoryRecords);
    }

    @AfterAll
    void cleanUp() throws Exception {
        ClickHouseIt.drop(connection);
    }

    private ClickHouseStoreWriter writer() {
        return new ClickHouseStoreWriter(connection, ClickHouseStoreSettings.from(ClickHouseIt.properties()),
                StorageLayout.load(), Clock.systemUTC());
    }

    private long storedRows() throws Exception {
        long total = 0;
        for (StorageLayout.Table table : StorageLayout.load().tables()) {
            total += Long.parseLong(connection.execute("SELECT count() FROM `" + table.name() + "`").strip());
        }
        return total;
    }

    private static ExecutionContext ctx(int tenant) {
        return new ExecutionContext(tenant, Set.of(), 200_000, 0, 0, Duration.ofSeconds(60), "it");
    }

    // ------------------------------------------------------------------ writer

    @Test
    void everyRecordIsStoredOnce() throws Exception {
        assertEquals(RECORDS, storedRows());
    }

    @Test
    void resendingTheSameBatchDoesNotDuplicate() throws Exception {
        ClickHouseStoreWriter writer = writer();
        // 첫 write는 재시작 확인을 한다. 이미 있는 offset이므로 전부 건너뛴다.
        writer.write(TestRecords.batch(records.subList(1000, 1500)));
        // 같은 배치를 다시(재시도 경로). 재시작 확인 결과가 아직 덮는 구간이라 다시 건너뛴다.
        // insert 토큰 경로(같은 배치 재전송)는 DdlIntegrationTest가 원본·롤업 모두에서 확인한다.
        writer.write(TestRecords.batch(records.subList(1000, 1500)));
        assertEquals(RECORDS, storedRows());
        assertEquals(1000, writer.metrics().duplicatesSkipped());
    }

    @Test
    void restartWithDifferentBatchBoundariesSkipsWhatIsStored() throws Exception {
        ClickHouseStoreWriter restarted = writer();
        // 앞 실행과 경계가 다른 배치(토큰이 다르다). 재시작 확인으로 거른다.
        WriteResult result = restarted.write(TestRecords.batch(records.subList(2950, 3000)));
        assertEquals(WriteStatus.OK, result.status());
        assertEquals(3000, result.durableNextOffset());
        assertEquals(0, result.written());
        assertEquals(50, restarted.metrics().duplicatesSkipped());
        assertEquals(RECORDS, storedRows());
    }

    @Test
    void permanentFailuresAreRejectedNotDropped() throws Exception {
        TestRecords.Rec base = records.get(0);
        TreeMap<Integer, Object> wrongType = new TreeMap<>(base.values());
        wrongType.put(dev.clipsplatform.data.schema.FieldIds.SEVERITY, "high");
        List<TestRecords.Rec> bad = List.of(
                new TestRecords.Rec(900_001, base.eventMicros(), base.recvMicros(), 0, 0, 1, 1, 999_999_999,
                        new TreeMap<>(), new byte[0]),
                new TestRecords.Rec(900_002, base.eventMicros(), base.recvMicros(), 0, 0, 1, 1, base.module(),
                        wrongType, new byte[0]),
                new TestRecords.Rec(900_003, base.recvMicros() + Duration.ofDays(3).toNanos() / 1000, base.recvMicros(),
                        0, 0, 1, 1, base.module(), new TreeMap<>(base.values()), new byte[0]));
        WriteResult result = writer().write(TestRecords.batch(bad));
        assertEquals(WriteStatus.PARTIAL, result.status());
        assertEquals(List.of(new RejectedRecord(900_001, ClickHouseStoreWriter.NO_TABLE),
                new RejectedRecord(900_002, "field_type_mismatch"),
                new RejectedRecord(900_003, "event_time_out_of_range")), result.rejected());
        assertEquals(900_004, result.durableNextOffset());
    }

    // ------------------------------------------------------------------ 기준 구현과 대조

    static Stream<Path> searchExamples() throws Exception {
        return examples("search");
    }

    static Stream<Path> statsExamples() throws Exception {
        return examples("stats");
    }

    private static Stream<Path> examples(String kind) throws Exception {
        Path dir = Path.of(System.getProperty("spec.dir"), "ir", "examples", kind);
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(p -> p.toString().endsWith(".json")).sorted().toList().stream();
        }
    }

    @ParameterizedTest
    @MethodSource("searchExamples")
    void searchMatchesInMemory(Path example) throws Exception {
        SearchQuery query = IrReader.readSearchQuery(Json.parse(TestRecords.shift(Files.readString(example, StandardCharsets.UTF_8))),
                "/ir");
        Result expected = search(memory, query, ctx(TENANT));
        Result actual = search(engine, query, ctx(TENANT));
        assertEquals(expected.problem(), actual.problem(), example.toString());
        assertEquals(expected.rows(), actual.rows(), example.toString());
        assertEquals(expected.truncated(), actual.truncated(), example.toString());
        assertEquals(expected.hasNext(), actual.hasNext(), example.toString());
    }

    @ParameterizedTest
    @MethodSource("statsExamples")
    void aggregationMatchesInMemory(Path example) throws Exception {
        AggregationQuery query = IrReader.readAggregationQuery(
                Json.parse(TestRecords.shift(Files.readString(example, StandardCharsets.UTF_8))), "/ir");
        AggregationOutcome expected = memory.aggregate(query, ctx(TENANT));
        AggregationOutcome actual = engine.aggregate(query, ctx(TENANT));
        assertEquals(columns(expected.columns()), columns(actual.columns()), example.toString());
        if (PercentileParity.applies(query)) {
            // S13 근사 백분위(q23): 값이 아니라 순위 오차 ≤ 1%로 같다(3.33).
            PercentileParity.assertWithinRankError(memory, engine, query, ctx(TENANT));
        } else {
            assertEquals(rows(expected.rows()), rows(actual.rows()), example.toString());
        }
        // 공격 행(원천 attacks)은 롤업 개념 밖이라 비운다(spec/ir §3.3). 레코드는 롤업 사용 여부를 알려야 한다.
        assertEquals(query.source() == dev.clipsplatform.data.query.ir.Source.RECORDS, actual.fromRollup().isPresent(),
                example.toString());
    }

    /**
     * S7 지표 min·max·avg(H14): 기준 구현과 같은 표. 범위 = 데이터 전체(11월), 원본에서 답한다(롤업에 상태가 없다, 3.29).
     * 값이 없는 그룹(null, 3.22)·null 정렬(3.26)·int32 결과 타입(3.23)·시각 지표(3.28)를 덮는다.
     */
    @ParameterizedTest
    @MethodSource("extremeAndAverageQueries")
    void extremeAndAverageMatchInMemory(String json) throws Exception {
        AggregationQuery query = IrReader.readAggregationQuery(Json.parse(TestRecords.shift(json)), "/ir");
        AggregationOutcome expected = memory.aggregate(query, ctx(TENANT));
        AggregationOutcome actual = engine.aggregate(query, ctx(TENANT));
        assertTrue(!expected.rows().isEmpty(), "데이터가 질의를 덮어야 대조가 뜻이 있다: " + json);
        assertEquals(columns(expected.columns()), columns(actual.columns()), json);
        assertEquals(rows(expected.rows()), rows(actual.rows()), json);
        assertEquals(Optional.of(false), actual.fromRollup(), "min·max·avg는 원본에서 답한다");
    }

    static Stream<String> extremeAndAverageQueries() {
        String range = "\"time_range\":{\"from\":\"2026-11-01T00:00:00Z\",\"to\":\"2026-12-01T00:00:00Z\"}";
        return Stream.of(
                // q13 모양: 공격별 처음·마지막 시각과 최고 속도
                "{\"version\":\"v0\"," + range + ",\"filter\":{\"op\":\"eq\",\"field\":\"category\",\"value\":"
                        + "{\"type\":\"string\",\"value\":\"ddos\"}},\"aggregation\":{\"kind\":\"group_by\","
                        + "\"fields\":[\"attack_id\"],\"metrics\":[{\"op\":\"min\",\"field\":\"event_time\","
                        + "\"alias\":\"started_at\"},{\"op\":\"max\",\"field\":\"event_time\",\"alias\":\"last_seen\"},"
                        + "{\"op\":\"max\",\"field\":\"rate\"},{\"op\":\"avg\",\"field\":\"rate\"}],"
                        + "\"sort\":[{\"key\":\"started_at\",\"order\":\"desc\"}],\"limit\":50}}",
                // rate는 ddos에만 있다: traffic·threat 그룹은 null이고 asc·desc 모두 맨 뒤다
                "{\"version\":\"v0\"," + range + ",\"aggregation\":{\"kind\":\"group_by\",\"fields\":[\"category\"],"
                        + "\"metrics\":[{\"op\":\"count\"},{\"op\":\"max\",\"field\":\"rate\"}],"
                        + "\"sort\":[{\"key\":\"max_rate\",\"order\":\"asc\"}],\"limit\":10}}",
                "{\"version\":\"v0\"," + range + ",\"aggregation\":{\"kind\":\"top_n\",\"field\":\"category\","
                        + "\"metric\":{\"op\":\"avg\",\"field\":\"rate\"},\"order\":\"desc\",\"limit\":10}}",
                // int32 필드의 min·max는 int32 칸이다. avg는 double이다
                "{\"version\":\"v0\"," + range + ",\"aggregation\":{\"kind\":\"top_n\",\"field\":\"src_country\","
                        + "\"metric\":{\"op\":\"avg\",\"field\":\"bytes\"},\"order\":\"asc\",\"limit\":5}}",
                "{\"version\":\"v0\"," + range + ",\"aggregation\":{\"kind\":\"time_series\",\"interval\":\"1d\","
                        + "\"group_by\":[\"action\"],\"metrics\":[{\"op\":\"avg\",\"field\":\"severity\"},"
                        + "{\"op\":\"min\",\"field\":\"severity\"},{\"op\":\"max\",\"field\":\"device_type\"},"
                        + "{\"op\":\"sum\",\"field\":\"bytes\"},{\"op\":\"sum\",\"field\":\"pkts\"}],\"limit\":3}}",
                // 1분 간격 + 정렬된 범위: 롤업을 고를 수 있는 모양이어도 min·max·avg가 있으면 원본으로 간다
                "{\"version\":\"v0\"," + range + ",\"aggregation\":{\"kind\":\"group_by\",\"fields\":[\"src_country\"],"
                        + "\"metrics\":[{\"op\":\"count\"},{\"op\":\"avg\",\"field\":\"pkts\"},"
                        + "{\"op\":\"min\",\"field\":\"recv_time\"}],\"limit\":20}}");
    }

    @ParameterizedTest
    @MethodSource("listFilters")
    void listFieldsAreStoredAndFilterLikeInMemory(String filter) throws Exception {
        SearchQuery query = IrReader.readSearchQuery(Json.parse(TestRecords.shift("{\"version\":\"v0\",\"time_range\":{\"from\":"
                + "\"2026-11-01T00:00:00Z\",\"to\":\"2026-12-01T00:00:00Z\"},\"filter\":" + filter
                + ",\"limit\":100000}")), "/ir");
        Result expected = search(memory, query, ctx(TENANT));
        Result actual = search(engine, query, ctx(TENANT));
        assertTrue(expected.rows().size() > 0, "목록 필드가 걸리는 행이 있어야 대조가 뜻이 있다: " + filter);
        assertEquals(expected.rows(), actual.rows(), filter);
    }

    static Stream<String> listFilters() {
        return Stream.of(
                "{\"op\":\"eq\",\"field\":\"cwe\",\"value\":{\"type\":\"int64\",\"value\":81}}",
                "{\"op\":\"eq\",\"field\":\"mitre_attack\",\"value\":{\"type\":\"string\",\"value\":\"T1190:1\"}}",
                "{\"op\":\"contains\",\"field\":\"mitre_attack\",\"value\":\"t1059:2\"}",
                "{\"op\":\"exists\",\"field\":\"capec\"}");
    }

    @Test
    void rollupIsChosenWhenItCanAnswer() throws Exception {
        AggregationQuery daily = read("stats/q08-time-series-daily.json");
        AggregationOutcome outcome = engine.aggregate(daily, ctx(TENANT));
        assertEquals(Optional.of(true), outcome.fromRollup());
        assertEquals(Optional.of("1d"), outcome.rollupInterval());
        AggregationQuery byRecvTime = read("stats/q11-dashboard-widget.json");
        assertEquals(Optional.of(false), engine.aggregate(byRecvTime, ctx(TENANT)).fromRollup());
    }

    @Test
    void cursorPagingWalksTheSameRowsAsInMemory() throws Exception {
        SearchQuery base = IrReader.readSearchQuery(Json.parse(TestRecords.shift("{\"version\":\"v0\",\"time_range\":{\"from\":"
                + "\"2026-11-30T00:00:00Z\",\"to\":\"2026-12-01T00:00:00Z\"},\"sort\":[{\"field\":\"src_port\","
                + "\"order\":\"asc\"},{\"field\":\"event_time\",\"order\":\"desc\"}],\"limit\":37}")), "/ir");
        assertEquals(walk(memory, base), walk(engine, base));
    }

    @Test
    void storeTookMillisComesFromClickHouseSummary() throws Exception {
        // S2: ClickHouse가 잰 서버 안 시간(elapsed_ns)을 storeTookMillis로 낸다. 왕복(tookMillis)보다 클 수 없다.
        SearchOutcome search = engine.search(read("search/q01-recent-logs.json", 5), ctx(TENANT), row -> true);
        assertTrue(search.storeTookMillis().isPresent(), "search");
        assertTrue(search.storeTookMillis().getAsLong() <= search.tookMillis(), "search");
        AggregationOutcome stats = engine.aggregate(read("stats/q07-top-n-src-ip.json"), ctx(TENANT));
        assertTrue(stats.storeTookMillis().isPresent(), "aggregate");
        assertTrue(stats.storeTookMillis().getAsLong() <= stats.tookMillis(), "aggregate");
        SearchQuery all = read("search/q01-recent-logs.json", 5);
        assertTrue(engine.count(all.toCountQuery(), ctx(TENANT)).storeTookMillis().isPresent(), "count");
    }

    @Test
    void cursorFromAnotherQueryIsRejected() throws Exception {
        SearchQuery first = read("search/q01-recent-logs.json", 5);
        List<String> collected = new ArrayList<>();
        SearchOutcome outcome = engine.search(first, ctx(TENANT), row -> collected.add("x"));
        String cursor = outcome.nextCursor().orElseThrow();
        SearchQuery other = read("search/q02-field-match.json", 5);
        SearchQuery withForeignCursor = new SearchQuery(other.comment(), other.timeRange(), other.filter(),
                other.sort(), Optional.of(cursor), other.limit(), other.fields());
        QueryException e = assertThrows(QueryException.class,
                () -> engine.search(withForeignCursor, ctx(TENANT), row -> true));
        assertEquals(ProblemTypes.INVALID_CURSOR, e.problemType());
    }

    // ------------------------------------------------------------------ 강제 사항

    @Test
    void otherTenantRowsNeverAppear() throws Exception {
        SearchQuery all = read("search/q03-ip-history.json", 100_000);
        for (int tenant : List.of(TENANT, TestRecords.OTHER_TENANT, 12345)) {
            Result expected = search(memory, all, ctx(tenant));
            Result actual = search(engine, all, ctx(tenant));
            assertEquals(expected.rows(), actual.rows(), "tenant " + tenant);
        }
        long otherTenantRecords = records.stream().filter(r -> r.tenant() == TestRecords.OTHER_TENANT).count();
        assertTrue(otherTenantRecords > 0, "다른 테넌트 행이 있어야 격리를 확인할 수 있다");
        long seen = engine.count(all.toCountQuery(), ctx(12345)).count();
        assertEquals(0, seen);
    }

    @Test
    void siteRestrictionIsApplied() throws Exception {
        SearchQuery all = read("search/q06-export.json", 100_000);
        ExecutionContext site1 = new ExecutionContext(TENANT, Set.of(1), 200_000, 0, 0, Duration.ofSeconds(60), "it");
        assertEquals(search(memory, all, site1).rows(), search(engine, all, site1).rows());
    }

    @Test
    void scanLimitRejectsInsteadOfReturningPartialResults() throws Exception {
        SearchQuery query = read("search/q03-ip-history.json", 100);
        ExecutionContext tight = new ExecutionContext(TENANT, Set.of(), 1000, 10, 0, Duration.ofSeconds(60), "it");
        QueryException e = assertThrows(QueryException.class, () -> engine.search(query, tight, row -> true));
        assertEquals(ProblemTypes.LIMIT_EXCEEDED, e.problemType());
        QueryException agg = assertThrows(QueryException.class,
                () -> engine.aggregate(read("stats/q07-top-n-src-ip.json"), tight));
        assertEquals(ProblemTypes.LIMIT_EXCEEDED, agg.problemType());
    }

    @Test
    void timeoutCancelsTheQueryOnTheServer() throws Exception {
        // 무거운 행을 다른 테넌트로 넣는다(이 테스트만 본다). 100만 행이면 부분 일치 훑기가 10ms를 넘는다.
        // 10만 행씩 나눠 넣는다 — 한 문장이면 MV들이 dev 상한 1 GiB를 넘는다(ClickHouseIt.insertInBatches).
        ClickHouseIt.insertInBatches(connection, TestRecords.shift("INSERT INTO log_traffic (journal_stream, journal_offset, event_time, recv_time, tenant_id, "
                + "site_id, device_id, device_type, module_id, schema_version, flags, dev_str, raw) "
                + "SELECT 'bulk', number, toDateTime64('2026-11-30 12:00:00', 6, 'UTC') + number / 1000, "
                + "toDateTime64('2026-11-30 12:00:00', 6, 'UTC'), 99, 0, 1, 1, 2101, 1, 0, "
                + "map('host_name', concat('host-', toString(number))), '' FROM %NUMBERS% SETTINGS max_block_size = 65536, max_insert_block_size = 65536"),
                1_000_000, 100_000);
        SearchQuery heavy = IrReader.readSearchQuery(Json.parse(TestRecords.shift("{\"version\":\"v0\",\"time_range\":{\"from\":"
                + "\"2026-11-30T00:00:00Z\",\"to\":\"2026-12-01T00:00:00Z\"},\"filter\":{\"op\":\"contains\","
                + "\"field\":\"host_name\",\"value\":\"Ü-no-such\"},\"limit\":10}")), "/ir");
        ExecutionContext quick = new ExecutionContext(99, Set.of(), 1000, 0, 0, Duration.ofMillis(10), "timeoutit");
        assertThrows(QueryTimeoutException.class, () -> engine.search(heavy, quick, row -> true));
        Thread.sleep(500);
        assertEquals("0", connection.execute("SELECT count() FROM system.processes WHERE query_id LIKE 'timeoutit-%'")
                .strip(), "시간 상한을 넘긴 질의가 서버에서 아직 돌고 있다");
        connection.execute("ALTER TABLE log_traffic DELETE WHERE tenant_id = 99 SETTINGS mutations_sync = 1");
    }

    // ------------------------------------------------------------------ 보조

    private record Result(Optional<String> problem, List<String> rows, boolean truncated, boolean hasNext) {
    }

    private static Result search(QueryEngine engine, SearchQuery query, ExecutionContext ctx) {
        List<String> rows = new ArrayList<>();
        try {
            SearchOutcome outcome = engine.search(query, ctx, row -> {
                rows.add(render(row));
                return true;
            });
            assertEquals(rows.size(), outcome.returnedRows());
            return new Result(Optional.empty(), rows, outcome.truncated(), outcome.nextCursor().isPresent());
        } catch (QueryException e) {
            return new Result(Optional.of(e.problemType()), List.of(), false, false);
        }
    }

    private static List<String> walk(QueryEngine engine, SearchQuery first) throws QueryException {
        List<String> rows = new ArrayList<>();
        SearchQuery query = first;
        for (int page = 0; page < 1000; page++) {
            SearchOutcome outcome = engine.search(query, ctx(TENANT), row -> rows.add(render(row)));
            if (outcome.nextCursor().isEmpty()) {
                return rows;
            }
            query = new SearchQuery(first.comment(), first.timeRange(), first.filter(), first.sort(),
                    outcome.nextCursor(), first.limit(), first.fields());
        }
        throw new AssertionError("커서가 끝나지 않는다");
    }

    /** 행을 비교할 수 있는 글로: 시각 + 이름순 필드(타입:값) + 원본. */
    private static String render(dev.clipsplatform.data.query.ResultRow row) {
        TreeMap<String, String> fields = new TreeMap<>();
        ResultFieldCursor cursor = row.fields();
        while (cursor.next()) {
            String value = switch (cursor.type()) {
                case STRING, COUNTRY -> cursor.stringValue().toString();
                case INT32, INT64 -> Long.toString(cursor.longValue());
                case DOUBLE -> Double.toString(cursor.doubleValue());
                case BOOL -> Boolean.toString(cursor.boolValue());
                case IP -> TestRecords.ipText(cursor.ipValue());
                case TIMESTAMP -> Long.toString(cursor.timestampMicrosValue());
                case STRING_LIST -> cursor.stringListValue().toString();
                case INT64_LIST -> java.util.Arrays.toString(cursor.longListValue());
            };
            fields.put(cursor.name(), cursor.type() + ":" + value);
        }
        return row.timeMicros() + " " + fields + " raw=" + row.raw().map(b -> new String(b, StandardCharsets.UTF_8))
                .orElse("-");
    }

    private static List<String> columns(List<ResultColumn> columns) {
        List<String> out = new ArrayList<>();
        for (ResultColumn c : columns) {
            out.add(c.name() + ":" + c.role() + ":" + c.type());
        }
        return out;
    }

    /** 수는 값으로(Long 0과 Double 0.0을 같게), 나머지는 글로 비교한다. */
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

    private static AggregationQuery read(String example) throws Exception {
        Path path = Path.of(System.getProperty("spec.dir"), "ir", "examples", example);
        return IrReader.readAggregationQuery(Json.parse(TestRecords.shift(Files.readString(path, StandardCharsets.UTF_8))), "/ir");
    }

    private static SearchQuery read(String example, int limit) throws Exception {
        Path path = Path.of(System.getProperty("spec.dir"), "ir", "examples", example);
        SearchQuery q = IrReader.readSearchQuery(Json.parse(TestRecords.shift(Files.readString(path, StandardCharsets.UTF_8))), "/ir");
        return new SearchQuery(q.comment(), q.timeRange(), q.filter(), q.sort(), Optional.empty(),
                Optional.of(limit), q.fields());
    }
}
