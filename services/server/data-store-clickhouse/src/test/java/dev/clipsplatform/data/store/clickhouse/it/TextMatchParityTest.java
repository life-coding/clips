package dev.clipsplatform.data.store.clickhouse.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.ExecutionContext;
import dev.clipsplatform.data.query.QueryEngine;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import dev.clipsplatform.data.query.memory.MemoryRecord;
import dev.clipsplatform.data.schema.FieldIds;
import dev.clipsplatform.data.schema.Modules;
import dev.clipsplatform.data.schema.Parsers;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * H21: S15 무늬 연산(spec/ir/README.md §3.7)을 ClickHouse가 기준 구현과 같게 답하는가. 공유 ClickHouse(CLICKHOUSE_IT_DATABASE, 기본 clips_f).
 *
 * <p>경계: 한글·이모지(코드 포인트 하나 = UTF-8 여러 바이트 — {@code ?}·{@code .}이 바이트가 아니라 글자 하나), 줄바꿈({@code .}·{@code *}가 넘는다),
 * ASCII만 접기({@code é}/{@code É}는 다름), LIKE·정규식 메타 글자가 든 값({@code %}·{@code _}·{@code .}), 목록 칸(원소 하나라도), 값 없음.
 * 레코드 열몇 건.
 */
@Tag("clickhouse")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TextMatchParityTest {

    private static final String RANGE = "\"time_range\":{\"from\":\"2026-11-20T00:00:00Z\",\"to\":\"2026-11-21T00:00:00Z\"}";
    private static final ExecutionContext CTX =
            new ExecutionContext(0, Set.of(), 10_000, 0, 0, Duration.ofSeconds(30), "text-match-it");

    private ClickHouseConnection connection;
    private ClickHouseEngine engine;
    private InMemoryQueryEngine memory;

    @BeforeAll
    void load() throws Exception {
        connection = ClickHouseIt.connection();
        ClickHouseIt.recreate(connection);
        List<TestRecords.Rec> records = new ArrayList<>();
        String[][] rows = {
            {"EXPLOIT SMB RCE", "T1190,t1059"},
            {"exploit smb rce", null},
            {"ET SCAN Possible SSH Scan", "T1046,T1595"},
            {"ET POLICY curl", null},
            {"Trojan/Win32.SmartFortress2012", null},
            {"a가c", null},
            {"a가나c", null},
            {"a😀c", null},
            {"멀티\n줄", null},
            {"100%_x", null},
            {"1000x", null},
            {"é", null},
            {"É", null},
            {null, "T1059"},
        };
        for (int i = 0; i < rows.length; i++) {
            records.add(rec(i, rows[i][0], rows[i][1]));
        }
        WriteResult result = new ClickHouseStoreWriter(connection,
                ClickHouseStoreSettings.from(ClickHouseIt.properties()), StorageLayout.load(), Clock.systemUTC())
                .write(TestRecords.batch(records));
        assertEquals(WriteStatus.OK, result.status(), () -> result.rejected().toString());
        engine = new ClickHouseEngine(connection, StorageLayout.load());
        List<MemoryRecord> memoryRecords = new ArrayList<>();
        records.forEach(r -> memoryRecords.add(TestRecords.memory(r)));
        memory = new InMemoryQueryEngine(memoryRecords);
    }

    @AfterAll
    void cleanUp() throws Exception {
        ClickHouseIt.drop(connection);
    }

    /** 필터와 기대 건수(손으로 센 값 — 두 엔진이 같은 0을 내서 "같다"가 되지 않게). */
    static Stream<Object[]> filters() {
        return Stream.of(
                new Object[] {match("ends_with", "RCE", false), 2L},
                new Object[] {match("ends_with", "RCE", true), 1L},
                new Object[] {match("ends_with", "가c", false), 1L},
                new Object[] {match("ends_with", "_x", true), 1L},
                new Object[] {pattern("wildcard", "EXPLOIT*SMB*", false), 2L},
                new Object[] {pattern("wildcard", "EXPLOIT*SMB*", true), 1L},
                new Object[] {pattern("wildcard", "a?c", true), 2L},
                new Object[] {pattern("wildcard", "a??c", true), 1L},
                new Object[] {pattern("wildcard", "멀티?줄", true), 1L},
                new Object[] {pattern("wildcard", "100%_x", true), 1L},
                new Object[] {pattern("wildcard", "1*", true), 2L},
                new Object[] {pattern("wildcard", "É", false), 1L},
                new Object[] {pattern("regex", "ET (SCAN|POLICY) .*", true), 2L},
                new Object[] {pattern("regex", "et (scan|policy) .*", false), 2L},
                new Object[] {pattern("regex", "(Trojan|Win32)/[A-Za-z0-9_.\\\\-]+", true), 1L},
                new Object[] {pattern("regex", "a.c", true), 2L},
                new Object[] {pattern("regex", "a.{2}c", true), 1L},
                new Object[] {pattern("regex", "멀티.줄", true), 1L},
                new Object[] {pattern("regex", "[^a-z ]+", false), 3L},
                new Object[] {pattern("regex", "100%_x", true), 1L},
                new Object[] {pattern("regex", "é", false), 1L},
                new Object[] {pattern("regex", ".*", true), 13L},
                new Object[] {patternOn("mitre_attack", "regex", "t1[01].*", false), 3L},
                new Object[] {patternOn("mitre_attack", "wildcard", "T15*", true), 1L},
                new Object[] {"{\"op\":\"not\",\"node\":" + pattern("regex", ".*S.*", true) + "}", 11L});
    }

    @ParameterizedTest(name = "{0} → {1}")
    @MethodSource("filters")
    void countsAndRowsMatchInMemory(String filter, long count) throws Exception {
        AggregationQuery query = IrReader.readAggregationQuery(Json.parse(TestRecords.shift("{\"version\":\"v0\"," + RANGE
                + ",\"filter\":" + filter + ",\"aggregation\":{\"kind\":\"count\"}}")), "/ir");
        List<List<Object>> expected = memory.aggregate(query, CTX).rows();
        assertEquals(List.of(List.of(count)), expected, "기준 구현: " + filter);
        assertEquals(expected, engine.aggregate(query, CTX).rows(), filter);
        SearchQuery search = IrReader.readSearchQuery(Json.parse(TestRecords.shift("{\"version\":\"v0\"," + RANGE
                + ",\"filter\":" + filter + ",\"limit\":100}")), "/ir");
        assertEquals(rows(memory, search), rows(engine, search), filter);
    }

    @ParameterizedTest(name = "한 글자 = 코드 포인트 하나: {0}")
    @MethodSource("codePointCases")
    void oneCharacterIsOneCodePoint(String filter, long expected) throws Exception {
        AggregationQuery count = IrReader.readAggregationQuery(Json.parse(TestRecords.shift("{\"version\":\"v0\"," + RANGE
                + ",\"filter\":" + filter + ",\"aggregation\":{\"kind\":\"count\"}}")), "/ir");
        // 바이트 단위라면 '가'(3바이트)·'😀'(4바이트)에 ?·. 하나가 맞지 않는다.
        assertEquals(List.of(List.of(expected)), engine.aggregate(count, CTX).rows(), filter);
        assertTrue(expected > 0);
    }

    static Stream<Object[]> codePointCases() {
        return Stream.of(
                new Object[] {pattern("wildcard", "a?c", true), 2L},
                new Object[] {pattern("regex", "a.c", true), 2L},
                new Object[] {pattern("regex", "a..c", true), 1L});
    }

    // ------------------------------------------------------------------ 도우미

    private static String match(String op, String value, boolean caseSensitive) {
        return "{\"op\":\"" + op + "\",\"field\":\"signature\",\"value\":\"" + value + "\",\"case_sensitive\":" + caseSensitive + "}";
    }

    private static String pattern(String op, String pattern, boolean caseSensitive) {
        return patternOn("signature", op, pattern, caseSensitive);
    }

    private static String patternOn(String field, String op, String pattern, boolean caseSensitive) {
        return "{\"op\":\"" + op + "\",\"field\":\"" + field + "\",\"pattern\":\"" + pattern + "\",\"case_sensitive\":"
                + caseSensitive + "}";
    }

    private static List<String> rows(QueryEngine engine, SearchQuery query) throws Exception {
        List<String> out = new ArrayList<>();
        engine.search(query, CTX, row -> {
            out.add(row.timeMicros() + " " + row.raw().map(b -> new String(b, StandardCharsets.UTF_8)).orElse("-"));
            return true;
        });
        return out;
    }

    private static TestRecords.Rec rec(int i, String signature, String techniques) {
        int aips = Modules.MODULE_AIPS_EVENT;
        TreeMap<Integer, Object> values = new TreeMap<>();
        values.put(FieldIds.CATEGORY, Modules.byId(aips).orElseThrow().category());
        values.put(FieldIds.ACTION, "detect");
        if (signature != null) {
            values.put(FieldIds.THREAT_SIGNATURE, signature);
        }
        if (techniques != null) {
            values.put(deviceId(aips, "mitre_attack"), List.of(techniques.split(",")));
        }
        long micros = TestRecords.at("2026-11-20T01:00:00Z").getEpochSecond() * 1_000_000L + i * 1_000_000L;
        return new TestRecords.Rec(i, micros, micros + 1000, 0, 0, 1, 1, aips, values,
                ("row-" + i).getBytes(StandardCharsets.UTF_8));
    }

    private static int deviceId(int module, String queryName) {
        return Parsers.columnsOf(module).stream().filter(c -> c.queryName().equals(queryName)).findFirst()
                .orElseThrow(() -> new IllegalStateException(module + " " + queryName)).fieldId();
    }
}
