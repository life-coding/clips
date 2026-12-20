package dev.clipsplatform.data.store.clickhouse.it;

// H18: IR 원천 entities(spec/ir/README.md §3.4, S12)를 ClickHouse(F13 개체 상태 표)가 기준 구현과 같은 표·행으로 답하는지 공유
// ClickHouse에서 본다. 날은 오늘(D0)에서 거꾸로 센다 — 보관 지평·TTL이 오늘 기준이라서. 두 엔진은 같은 고정 시계를 쓴다.
// 레코드는 스무 건 남짓이다(dev 프로필의 질의 메모리 상한 1 GiB와 무관한 크기, 한 번에 넣는다).

import static org.junit.jupiter.api.Assertions.assertEquals;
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
import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.ir.Source;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import dev.clipsplatform.data.query.memory.MemoryRecord;
import dev.clipsplatform.data.query.source.EntitySource;
import dev.clipsplatform.data.schema.FieldIds;
import dev.clipsplatform.data.schema.Modules;
import dev.clipsplatform.data.store.WriteResult;
import dev.clipsplatform.data.store.WriteStatus;
import dev.clipsplatform.data.store.clickhouse.ddl.ClickHouseDdl;
import dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout;
import dev.clipsplatform.data.store.clickhouse.http.ClickHouseConnection;
import dev.clipsplatform.data.store.clickhouse.query.ClickHouseEngine;
import dev.clipsplatform.data.store.clickhouse.writer.ClickHouseStoreSettings;
import dev.clipsplatform.data.store.clickhouse.writer.ClickHouseStoreWriter;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
class EntitySourceParityTest {

    private static final int TENANT = 0;
    private static final int OTHER_TENANT = 7;
    private static final int TYPE = 3;
    private static final long HOUR = 3_600_000_000L;

    private ClickHouseConnection connection;
    private ClickHouseEngine engine;
    private InMemoryQueryEngine memory;
    /** 오늘(UTC) 0시. */
    private LocalDate today;
    private long offset;

    @BeforeAll
    void load() throws Exception {
        connection = ClickHouseIt.connection();
        ClickHouseIt.recreate(connection);
        Clock clock = Clock.fixed(Instant.now(), ZoneOffset.UTC);
        today = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC);
        List<TestRecords.Rec> records = new ArrayList<>();
        // 10.0.0.1: 장비 41 D−5·D−2 둘·D−1, 장비 42 D−2. 처음은 D−5(기간 앞까지 거슬러 본다).
        records.add(threat(TENANT, 41, -5, 10, "10.0.0.1", null, "SQLi"));
        records.add(threat(TENANT, 41, -2, 9, "10.0.0.1", "2001:DB8::1", null));
        records.add(threat(TENANT, 41, -2, 11, "10.0.0.1", null, null));
        records.add(threat(TENANT, 41, -1, 5, "10.0.0.1", null, null));
        records.add(threat(TENANT, 42, -2, 7, "10.0.0.1", null, null));
        // 이 기간에 처음: 10.0.0.2(IPv4), 2001:db8:0:1:1:1:1:1(IPv6 — 한 묶음 0은 줄이지 않는다).
        records.add(threat(TENANT, 41, -2, 12, "10.0.0.2", null, "sqli"));
        records.add(threat(TENANT, 41, -2, 13, "2001:db8:0:1:1:1:1:1", null, null));
        // 보관 지평 밖(D−100)과 D−2: 지평 안에서 처음은 D−2.
        records.add(threat(TENANT, 41, -100, 1, "10.0.0.9", null, null));
        records.add(threat(TENANT, 41, -2, 14, "10.0.0.9", null, null));
        // 모으지 않는 값: 0.0.0.0·::, 빈 공격명.
        records.add(threat(TENANT, 41, -2, 15, "0.0.0.0", null, ""));
        records.add(threat(TENANT, 41, -2, 15, "::", null, null));
        // traffic: 출발지는 막은 조치만(Deny도), 포트는 allow만(포트 0 포함), 앱은 접지 않는다.
        records.add(traffic(-2, 1, Modules.MODULE_TRAFFIC_DENY, "Deny", "192.0.2.1", 22, "HTTP"));
        records.add(traffic(-2, 2, Modules.MODULE_TRAFFIC_ALLOW, "allow", "192.0.2.2", 0, "http"));
        records.add(traffic(-1, 3, Modules.MODULE_TRAFFIC_ALLOW, "allow", "192.0.2.2", 443, "HTTP"));
        // 다른 테넌트.
        records.add(threat(OTHER_TENANT, 41, -2, 9, "10.0.0.1", null, null));

        StorageLayout layout = StorageLayout.load();
        WriteResult result = new ClickHouseStoreWriter(connection, ClickHouseStoreSettings.from(ClickHouseIt.properties()),
                layout, Clock.systemUTC()).write(TestRecords.batch(records));
        assertEquals(WriteStatus.OK, result.status(), () -> "거절: " + result.rejected());
        engine = new ClickHouseEngine(connection, layout, ClickHouseEngine.DEFAULT_SEARCH_PAGE_ROWS, clock);
        List<MemoryRecord> memoryRecords = new ArrayList<>();
        records.forEach(r -> memoryRecords.add(TestRecords.memory(r)));
        StorageLayout.EntitySeenTable table = layout.entitySeen().orElseThrow();
        List<EntitySource.Kind> kinds = new ArrayList<>();
        for (StorageLayout.EntityKindView kind : table.kinds()) {
            kinds.add(new EntitySource.Kind(kind.category(), kind.field(), EntitySource.Shape.valueOf(kind.shape().name()),
                    kind.actions()));
        }
        memory = new InMemoryQueryEngine("memory", memoryRecords, SchemaFieldRegistry.load(),
                new InMemoryQueryEngine.EntityOptions(kinds, table.retentionDays(), clock));
    }

    @AfterAll
    void cleanUp() throws Exception {
        ClickHouseIt.drop(connection);
    }

    // ------------------------------------------------------------------ 집계

    static Stream<String[]> aggregations() {
        String kindSrc = "{\"op\":\"eq\",\"field\":\"entity_kind\",\"value\":{\"type\":\"string\",\"value\":\"src_ip\"}}";
        String threat = "{\"op\":\"eq\",\"field\":\"category\",\"value\":{\"type\":\"string\",\"value\":\"THREAT\"}}";
        return Stream.of(
                new String[] {"q19 처음 본 출발지", "D-2", "D-1", "{\"op\":\"and\",\"nodes\":[" + kindSrc + "," + threat + "]}",
                        "{\"kind\":\"group_by\",\"fields\":[\"entity_ip\"],\"metrics\":[{\"op\":\"min\","
                                + "\"field\":\"entity_first_seen\",\"alias\":\"first_seen\"},{\"op\":\"sum\","
                                + "\"field\":\"entity_events\"},{\"op\":\"distinct_count\",\"field\":\"device_type\","
                                + "\"alias\":\"device_types\"}],\"sort\":[{\"key\":\"first_seen\",\"order\":\"desc\"}],"
                                + "\"limit\":100}"},
                new String[] {"건수", "D-5", "D+1", null, "{\"kind\":\"count\"}"},
                new String[] {"종류별 건수·날", "D-5", "D+1", null, "{\"kind\":\"group_by\",\"fields\":[\"category\","
                        + "\"entity_kind\"],\"metrics\":[{\"op\":\"count\"},{\"op\":\"sum\",\"field\":\"entity_events\"},"
                        + "{\"op\":\"sum\",\"field\":\"entity_days\"},{\"op\":\"max\",\"field\":\"entity_last_seen\"}],"
                        + "\"limit\":100}"},
                new String[] {"값 top_n", "D-5", "D+1", null, "{\"kind\":\"top_n\",\"field\":\"entity_value\",\"limit\":20}"},
                new String[] {"드문 것(이틀 이하)", "D-5", "D+1", "{\"op\":\"lte\",\"field\":\"entity_days\","
                        + "\"value\":{\"type\":\"int64\",\"value\":1}}", "{\"kind\":\"count\"}"},
                new String[] {"IP 하나의 장비별 처음·마지막", "D-5", "D+1", "{\"op\":\"eq\",\"field\":\"entity_ip\","
                        + "\"value\":{\"type\":\"ip\",\"value\":\"10.0.0.1\"}}", "{\"kind\":\"group_by\",\"fields\":["
                        + "\"device_id\"],\"metrics\":[{\"op\":\"min\",\"field\":\"entity_first_seen\"},{\"op\":\"max\","
                        + "\"field\":\"entity_last_seen\"}],\"limit\":10}"},
                new String[] {"포트(포트 0 포함)", "D-5", "D+1", "{\"op\":\"in\",\"field\":\"entity_port\",\"values\":["
                        + "{\"type\":\"int64\",\"value\":0},{\"type\":\"int64\",\"value\":22},{\"type\":\"int64\","
                        + "\"value\":443}]}", "{\"kind\":\"group_by\",\"fields\":[\"entity_port\"],\"metrics\":["
                        + "{\"op\":\"sum\",\"field\":\"entity_events\"}],\"limit\":10}"},
                new String[] {"한 시간 기간 = 그날 전체", "D-2T10", "D-2T11", null, "{\"kind\":\"group_by\",\"fields\":["
                        + "\"entity_value\",\"device_id\"],\"metrics\":[{\"op\":\"sum\",\"field\":\"entity_events\"}],"
                        + "\"limit\":100}"},
                new String[] {"시작 일치·IP 없음", "D-5", "D+1", "{\"op\":\"or\",\"nodes\":[{\"op\":\"starts_with\","
                        + "\"field\":\"entity_value\",\"value\":\"10.\"},{\"op\":\"not\",\"node\":{\"op\":\"exists\","
                        + "\"field\":\"entity_ip\"}}]}", "{\"kind\":\"group_by\",\"fields\":[\"entity_kind\"],"
                        + "\"metrics\":[{\"op\":\"count\"}],\"limit\":10}"},
                new String[] {"앱(대소문자 그대로)", "D-5", "D+1", "{\"op\":\"eq\",\"field\":\"entity_kind\",\"value\":"
                        + "{\"type\":\"string\",\"value\":\"app\"}}", "{\"kind\":\"group_by\",\"fields\":[\"entity_value\"],"
                        + "\"metrics\":[{\"op\":\"sum\",\"field\":\"entity_events\"},{\"op\":\"avg\","
                        + "\"field\":\"entity_days\"}],\"limit\":10}"},
                new String[] {"고유 값 수", "D-5", "D+1", null, "{\"kind\":\"distinct_count\",\"field\":\"entity_value\","
                        + "\"approximate\":false}"},
                new String[] {"보관 지평 밖", "D-100", "D-99", null, "{\"kind\":\"count\"}"},
                new String[] {"q22 처음 본 것을 엔진에서(having 시각)", "D-2", "D-1", "{\"op\":\"and\",\"nodes\":["
                        + kindSrc + "," + threat + "]}", "{\"kind\":\"group_by\",\"fields\":[\"entity_ip\"],"
                        + "\"metrics\":[{\"op\":\"min\",\"field\":\"entity_first_seen\",\"alias\":\"first_seen\"},"
                        + "{\"op\":\"sum\",\"field\":\"entity_events\"}],\"having\":[{\"key\":\"first_seen\","
                        + "\"op\":\"gte\",\"value\":{\"type\":\"timestamp\",\"value\":\"%D-2%\"}}],"
                        + "\"sort\":[{\"key\":\"first_seen\",\"order\":\"desc\"}],\"limit\":100}"},
                new String[] {"백분위(정확)·having 수", "D-5", "D+1", null, "{\"kind\":\"group_by\",\"fields\":["
                        + "\"entity_kind\"],\"metrics\":[{\"op\":\"percentile\",\"field\":\"entity_events\",\"p\":50,"
                        + "\"approximate\":false},{\"op\":\"count\"}],\"having\":[{\"key\":\"count\",\"op\":\"gte\","
                        + "\"value\":{\"type\":\"int64\",\"value\":2}}],\"limit\":10}"});
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("aggregations")
    void aggregationMatchesInMemory(String name, String from, String to, String filter, String aggregation)
            throws Exception {
        AggregationQuery query = aggregation(from, to, filter, aggregation.replace("%D-2%", at("D-2").toString()));
        AggregationOutcome expected = memory.aggregate(query, ctx(TENANT));
        AggregationOutcome actual = engine.aggregate(query, ctx(TENANT));
        assertEquals(expected.covered(), actual.covered(), name + ": meta.covered");
        assertEquals(columns(expected.columns()), columns(actual.columns()), name);
        assertEquals(rows(expected.rows()), rows(actual.rows()), name);
        assertTrue(actual.fromRollup().isEmpty(), "개체 행은 롤업을 쓰지 않는다 — from_rollup을 비운다");
    }

    @Test
    void q19HasTheSpecValues() throws Exception {
        List<String> rows = rows(engine.aggregate(aggregation("D-2", "D-1",
                aggregations().toList().get(0)[3], aggregations().toList().get(0)[4]), ctx(TENANT)).rows());
        List<String> ips = new ArrayList<>();
        for (String row : rows) {
            String[] cells = row.split(" \\| ");
            ips.add(cells[0] + " " + cells[2] + " " + cells[3]);
        }
        // 처음 본 시각 늦은 순: 2001:…(13시), 10.0.0.2(12시), 10.0.0.9(14시 — 지평 밖 D−100은 보지 않는다)가 앞,
        // 10.0.0.1은 D−5에 처음이라 맨 뒤. 건수는 D−2의 날만(장비 둘 합 3), 장비 유형은 하나.
        assertEquals(List.of("10.0.0.9 1 1", "2001:db8:0:1:1:1:1:1 1 1", "10.0.0.2 1 1", "10.0.0.1 3 1"), ips);
        assertEquals(List.of("1"), rows(engine.aggregate(aggregation("D-2", "D-1", null, "{\"kind\":\"count\"}"),
                ctx(OTHER_TENANT)).rows()), "다른 테넌트는 자기 개체만 본다");
    }

    @Test
    void sameRowsAsTheF13View() throws Exception {
        // 지평이 상관없는 기간에서는 엔진의 행 = F13 매개변수 뷰의 행(테넌트 0). 엔진이 뷰 대신 상태 표를 직접 읽는 이유는
        // 지평뿐이다(EntityRows) — 나머지 식이 뷰와 같은지 본다.
        String from = today.minusDays(5).toString();
        String to = today.plusDays(1).toString();
        String view = StorageLayout.load().entitySeen().orElseThrow().view();
        String viewSql = "SELECT toString(count()), toString(sum(entity_events)), toString(sum(entity_days)), "
                + "toString(toUnixTimestamp64Micro(min(entity_first_seen))) FROM `" + view + "`("
                + ClickHouseDdl.ENTITY_FROM_DAY_PARAM + " = {f:Date}, " + ClickHouseDdl.ENTITY_TO_DAY_PARAM
                + " = {t:Date}) WHERE tenant_id = 0 FORMAT TabSeparated";
        String expected = connection.execute(viewSql, Map.of("f", from, "t", to), Map.of(), Duration.ofSeconds(60))
                .strip();
        // 테넌트 0의 개체는 모두 장비 유형 하나라 device_type으로 묶으면 한 행 = 전체 합이다.
        AggregationOutcome mine = engine.aggregate(aggregation("D-5", "D+1", null, "{\"kind\":\"group_by\","
                + "\"fields\":[\"device_type\"],\"metrics\":[{\"op\":\"count\"},{\"op\":\"sum\","
                + "\"field\":\"entity_events\"},{\"op\":\"sum\",\"field\":\"entity_days\"},{\"op\":\"min\","
                + "\"field\":\"entity_first_seen\"}],\"limit\":10}"), ctx(TENANT));
        assertEquals(1, mine.rows().size(), mine.rows().toString());
        List<Object> row = mine.rows().get(0);
        Instant first = Instant.parse((String) row.get(4));
        long firstMicros = first.getEpochSecond() * 1_000_000L + first.getNano() / 1_000L;
        assertEquals(expected, row.get(1) + "\t" + row.get(2) + "\t" + row.get(3) + "\t" + firstMicros);
    }

    @Test
    void timeSeriesIsRejectedAndCountMatches() throws Exception {
        SearchQuery all = search("D-5", "D+1", "", 100);
        assertEquals(memory.count(all.toCountQuery(), ctx(TENANT)).count(),
                engine.count(all.toCountQuery(), ctx(TENANT)).count());
        QueryException e = assertThrows(QueryException.class, () -> engine.aggregate(aggregation("D-5", "D+1", null,
                "{\"kind\":\"time_series\",\"interval\":\"1d\",\"metrics\":[{\"op\":\"count\"}]}"), ctx(TENANT)));
        assertEquals(ProblemTypes.UNSUPPORTED_CAPABILITY, e.problemType());
        assertTrue(engine.capabilities().supportsSource(Source.ENTITIES));
    }

    // ------------------------------------------------------------------ 검색

    static Stream<String> searches() {
        return Stream.of(
                // 기본 정렬(처음 본 시각 내림차순), 투영.
                "\"fields\":[\"entity_value\",\"entity_ip\"]",
                // 같은 값이 많은 정렬 — 나머지 순서는 tiebreaker(개체 키)가 정한다. 값 없는 칸(포트) 오름차순.
                "\"sort\":[{\"field\":\"entity_events\",\"order\":\"asc\"},{\"field\":\"entity_port\",\"order\":\"asc\"}]",
                "\"filter\":{\"op\":\"ne\",\"field\":\"entity_kind\",\"value\":{\"type\":\"string\",\"value\":\"x\"}},"
                        + "\"sort\":[{\"field\":\"category\",\"order\":\"desc\"}]");
    }

    @ParameterizedTest
    @MethodSource("searches")
    void searchWalksTheSameRowsAsInMemory(String rest) throws Exception {
        List<String> expected = walk(memory, search("D-5", "D+1", rest, 1));
        List<String> actual = walk(engine, search("D-5", "D+1", rest, 1));
        assertEquals(expected, actual);
        assertTrue(actual.size() >= 10, actual.toString());
        assertEquals(walk(memory, search("D-5", "D+1", rest, 100)), actual, "한 페이지로 읽어도 같은 순서다");
        assertTrue(actual.get(0).contains("entity_first_seen=") && actual.get(0).contains("entity_last_seen=")
                && actual.get(0).endsWith("raw=-"), actual.get(0));
    }

    @Test
    void otherSourceCursorsAreRejected() throws Exception {
        SearchQuery attacks = IrReader.readSearchQuery(Json.parse("{\"version\":\"v0\",\"source\":\"attacks\","
                + range("D-5", "D+1") + ",\"limit\":1}"), "/ir");
        SearchQuery records = IrReader.readSearchQuery(Json.parse("{\"version\":\"v0\"," + range("D-5", "D+1")
                + ",\"limit\":1}"), "/ir");
        String cursor = engine.search(records, ctx(TENANT), row -> true).nextCursor().orElseThrow();
        SearchQuery entities = new SearchQuery(Optional.empty(), records.timeRange(), Optional.empty(), List.of(),
                Optional.of(cursor), Optional.of(1), List.of(), Source.ENTITIES);
        assertEquals(ProblemTypes.INVALID_CURSOR, assertThrows(QueryException.class,
                () -> engine.search(entities, ctx(TENANT), row -> true)).problemType());
        assertEquals(Source.ATTACKS, attacks.source());
    }

    // ------------------------------------------------------------------ 도우미

    /** {@code D-2} = 오늘 − 2일 0시, {@code D-2T10} = 그날 10시. */
    private Instant at(String day) {
        String[] parts = day.substring(1).split("T");
        long hours = parts.length > 1 ? Long.parseLong(parts[1]) : 0;
        return today.plusDays(Long.parseLong(parts[0])).atStartOfDay(ZoneOffset.UTC).toInstant()
                .plus(Duration.ofHours(hours));
    }

    private String range(String from, String to) {
        return "\"time_range\":{\"from\":\"" + at(from) + "\",\"to\":\"" + at(to) + "\"}";
    }

    private AggregationQuery aggregation(String from, String to, String filter, String aggregation) throws Exception {
        return IrReader.readAggregationQuery(Json.parse("{\"version\":\"v0\",\"source\":\"entities\"," + range(from, to)
                + (filter == null ? "" : ",\"filter\":" + filter) + ",\"aggregation\":" + aggregation + "}"), "/ir");
    }

    private SearchQuery search(String from, String to, String rest, int limit) throws Exception {
        return IrReader.readSearchQuery(Json.parse("{\"version\":\"v0\",\"source\":\"entities\"," + range(from, to)
                + (rest.isEmpty() ? "" : "," + rest) + ",\"limit\":" + limit + "}"), "/ir");
    }

    private static ExecutionContext ctx(int tenant) {
        return new ExecutionContext(tenant, Set.of(), 100_000, 0, 0, Duration.ofSeconds(60), "it");
    }

    /** 커서로 끝까지 읽은 행들(시각 + 이름순 필드 + 원본). */
    private static List<String> walk(QueryEngine engine, SearchQuery first) throws QueryException {
        List<String> out = new ArrayList<>();
        SearchQuery query = first;
        for (int page = 0; page < 100; page++) {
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
                case IP -> TestRecords.ipText(cursor.ipValue());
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

    private long micros(int dayDelta, int hour) {
        return today.plusDays(dayDelta).atStartOfDay(ZoneOffset.UTC).toEpochSecond() * 1_000_000L + hour * HOUR;
    }

    private TestRecords.Rec rec(int tenant, long device, long micros, int module, TreeMap<Integer, Object> fields) {
        // 같은 시각이 둘 이상이면 µs로 가른다(오프셋 = 순서).
        TestRecords.Rec rec = new TestRecords.Rec(offset, micros + offset, micros + offset + 1000, tenant, 0, device,
                TYPE, module, fields, ("raw-" + offset).getBytes(StandardCharsets.UTF_8));
        offset++;
        return rec;
    }

    private TestRecords.Rec threat(int tenant, long device, int day, int hour, String src, String dst,
            String signature) {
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
        return rec(tenant, device, micros(day, hour), Modules.MODULE_DPXIPS, fields);
    }

    private TestRecords.Rec traffic(int day, int hour, int module, String action, String src, long port, String app) {
        TreeMap<Integer, Object> fields = new TreeMap<>();
        fields.put(FieldIds.CATEGORY, "traffic");
        fields.put(FieldIds.ACTION, action);
        fields.put(FieldIds.SRC_IP, TestRecords.ip(src));
        fields.put(FieldIds.DST_IP, TestRecords.ip("198.51.100.1"));
        fields.put(FieldIds.DST_PORT, port);
        fields.put(FieldIds.TRAFFIC_APP, app);
        return rec(TENANT, 51, micros(day, hour), module, fields);
    }
}
