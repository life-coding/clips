package dev.clipsplatform.data.query.memory;

// 원천 entities의 기준 구현과 검사(H18). 규칙: spec/ir/README.md §3.4(행·날 단위 시간·처음 본 날·모으는 종류), §4 4.12~4.14,
// F13 결정(0.0.0.0·:: 제외, 포트 0 포함, 보관 지평).

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.AggregationExecution;
import dev.clipsplatform.data.query.Capabilities;
import dev.clipsplatform.data.query.ExecutionContext;
import dev.clipsplatform.data.query.ExecutionOptions;
import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryCaller;
import dev.clipsplatform.data.query.QueryEngineRegistry;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.QueryExecutor;
import dev.clipsplatform.data.query.QueryLimits;
import dev.clipsplatform.data.query.QueryValidator;
import dev.clipsplatform.data.query.ResultFieldCursor;
import dev.clipsplatform.data.query.SearchExecution;
import dev.clipsplatform.data.query.SpecFiles;
import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.CountQuery;
import dev.clipsplatform.data.query.ir.IpAddress;
import dev.clipsplatform.data.query.ir.IrException;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.ir.IrWriter;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.ir.Source;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.source.EntitySource;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class EntitySourceTest {

    private static final int TENANT = 0;
    private static final int OTHER_TENANT = 7;
    /** 오늘 = 2026-12-10(UTC). 보관 90일이면 지평의 첫 날은 2026-09-11. */
    private static final Clock TODAY = Clock.fixed(Instant.parse("2026-12-10T12:00:00Z"), ZoneOffset.UTC);
    private static final String DAY_RANGE =
            "\"time_range\":{\"from\":\"2026-12-08T00:00:00Z\",\"to\":\"2026-12-09T00:00:00Z\"}";

    /**
     * 장비 유형 3. 기간 12-08 하루를 기준으로:
     * <ul>
     *   <li>10.0.0.1: 장비 41 12-03·12-08 두 번·12-09, 장비 42 12-08 — 처음은 12-03(기간 앞)</li>
     *   <li>10.0.0.2: 장비 41 12-08 12:00에만 — 이 기간에 처음</li>
     *   <li>::ffff:10.0.0.3(mapped): 10.0.0.3과 같은 개체</li>
     *   <li>10.0.0.9: 08-01(보관 지평 밖)과 12-08 — 지평 안에서 처음은 12-08</li>
     *   <li>0.0.0.0·:: 출발지, 빈 공격명 — 모으지 않는다</li>
     *   <li>traffic: 출발지는 막은 조치(Deny도 deny)만, 포트는 allow만(포트 0 포함), 목적지 IP는 종류가 아니다</li>
     * </ul>
     */
    private final InMemoryQueryEngine engine = new InMemoryQueryEngine("memory", List.of(
            threat(TENANT, 41, "2026-12-03T10:00:00Z").ip("src_ip", "10.0.0.1").build(),
            threat(TENANT, 41, "2026-12-08T09:00:00Z").ip("src_ip", "10.0.0.1").build(),
            threat(TENANT, 41, "2026-12-08T11:00:00Z").ip("src_ip", "10.0.0.1").build(),
            threat(TENANT, 41, "2026-12-09T05:00:00Z").ip("src_ip", "10.0.0.1").build(),
            threat(TENANT, 42, "2026-12-08T07:00:00Z").ip("src_ip", "10.0.0.1").build(),
            threat(TENANT, 41, "2026-12-08T12:00:00Z").ip("src_ip", "10.0.0.2").build(),
            threat(TENANT, 41, "2026-12-08T13:00:00Z").ip("src_ip", "::ffff:10.0.0.3").build(),
            threat(TENANT, 41, "2026-08-01T00:00:00Z").ip("src_ip", "10.0.0.9").build(),
            threat(TENANT, 41, "2026-12-08T14:00:00Z").ip("src_ip", "10.0.0.9").build(),
            threat(TENANT, 41, "2026-12-08T15:00:00Z").ip("src_ip", "0.0.0.0").build(),
            threat(TENANT, 41, "2026-12-08T15:00:00Z").ip("src_ip", "::").build(),
            threat(TENANT, 41, "2026-12-08T16:00:00Z").ip("dst_ip", "2001:DB8::1").string("signature", "").build(),
            threat(TENANT, 41, "2026-12-08T17:00:00Z").string("signature", "SQLi").build(),
            traffic(TENANT, 51, "2026-12-08T01:00:00Z", "Deny").ip("src_ip", "192.0.2.1").build(),
            traffic(TENANT, 51, "2026-12-08T02:00:00Z", "allow").ip("src_ip", "192.0.2.2")
                    .ip("dst_ip", "192.0.2.200").put("dst_port", MemoryValue.ofInt32(0)).build(),
            traffic(TENANT, 51, "2026-12-08T03:00:00Z", "deny").put("dst_port", MemoryValue.ofInt32(22)).build(),
            threat(OTHER_TENANT, 41, "2026-12-08T09:00:00Z").ip("src_ip", "10.0.0.1").build()),
            SchemaFieldRegistry.load(), new InMemoryQueryEngine.EntityOptions(EntitySource.DEFAULT_KINDS, 90, TODAY));

    private final QueryExecutor executor = new QueryExecutor(new QueryEngineRegistry(List.of(engine)),
            SchemaFieldRegistry.load(), QueryLimits.defaults());
    private final QueryValidator validator = new QueryValidator(SchemaFieldRegistry.load(), QueryLimits.defaults());
    private static final QueryCaller CALLER = new QueryCaller(TENANT, Set.of(), "t");

    @Test
    @DisplayName("q19: 장비를 가로지른 처음 본 시각 늦은 순 — 처음은 기간 앞까지, 건수는 기간의 날만, 지평 밖은 보지 않는다")
    void q19NewSources() throws Exception {
        AggregationQuery q19 = IrReader.readAggregationQuery(
                Json.parse(SpecFiles.read("ir/examples/stats/q19-entities-new-sources.json")), "/ir");
        assertEquals(Source.ENTITIES, q19.source());
        List<List<Object>> rows = executor.aggregate(q19, CALLER, ExecutionOptions.defaults()).outcome().rows();
        assertEquals(List.of(
                List.of("10.0.0.9", "2026-12-08T14:00:00Z", 1L, 1L),
                List.of("10.0.0.3", "2026-12-08T13:00:00Z", 1L, 1L),
                List.of("10.0.0.2", "2026-12-08T12:00:00Z", 1L, 1L),
                // 장비 41이 12-03에 먼저 봤다. 12-09의 1건은 기간 밖 날이라 세지 않는다.
                List.of("10.0.0.1", "2026-12-03T10:00:00Z", 3L, 1L)), rows);
    }

    @Test
    @DisplayName("행 칸: 정규 글자(mapped → 점 십진, IPv6 소문자 축약), 타입 칸, 포트 0, 날 수, 키 순서")
    void rowFields() throws Exception {
        List<Map<String, Object>> rows = searchAll(DAY_RANGE, "\"sort\":[{\"field\":\"entity_kind\",\"order\":\"asc\"},"
                + "{\"field\":\"entity_value\",\"order\":\"asc\"},{\"field\":\"device_id\",\"order\":\"asc\"}]");
        List<String> keys = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            keys.add(row.get("category") + "/" + row.get("entity_kind") + "/" + row.get("entity_value") + "@"
                    + row.get("device_id"));
        }
        assertEquals(List.of("threat/dst_ip/2001:db8::1@41", "traffic/dst_port/0@51", "threat/signature/SQLi@41",
                "threat/src_ip/10.0.0.1@41", "threat/src_ip/10.0.0.1@42", "threat/src_ip/10.0.0.2@41",
                "threat/src_ip/10.0.0.3@41", "threat/src_ip/10.0.0.9@41", "traffic/src_ip/192.0.2.1@51"), keys);
        Map<String, Object> port = rows.get(1);
        assertEquals(0L, port.get("entity_port"));
        assertTrue(!port.containsKey("entity_ip"), "포트 종류에는 entity_ip가 없다");
        Map<String, Object> ip = rows.get(3);
        assertEquals("10.0.0.1", ip.get("entity_ip"));
        assertEquals(2L, ip.get("entity_events"));
        assertEquals(1L, ip.get("entity_days"));
        assertEquals(micros("2026-12-03T10:00:00Z"), ip.get("entity_first_seen"));
        assertEquals(micros("2026-12-08T11:00:00Z"), ip.get("entity_last_seen"));
    }

    @Test
    @DisplayName("날 단위로 넓힌다: 한 시간 기간도 그날 전체, to가 0시가 아니면 그날까지, 여러 날이면 날 수")
    void dayGranularity() throws Exception {
        String filter = "\"filter\":{\"op\":\"and\",\"nodes\":[" + eq("entity_value", "10.0.0.1") + ","
                + "{\"op\":\"eq\",\"field\":\"device_id\",\"value\":{\"type\":\"int64\",\"value\":41}}]}";
        Map<String, Object> hour = searchAll("\"time_range\":{\"from\":\"2026-12-08T10:00:00Z\","
                + "\"to\":\"2026-12-08T10:30:00Z\"}", filter).get(0);
        assertEquals(2L, hour.get("entity_events"), "그날 전체 — 09:00·11:00 둘 다");
        Map<String, Object> past = searchAll("\"time_range\":{\"from\":\"2026-12-08T00:00:00Z\","
                + "\"to\":\"2026-12-09T00:00:01Z\"}", filter).get(0);
        assertEquals(3L, past.get("entity_events"), "to가 12-09 0시 1초 → 12-09까지");
        assertEquals(micros("2026-12-09T05:00:00Z"), past.get("entity_last_seen"));
        Map<String, Object> week = searchAll("\"time_range\":{\"from\":\"2026-12-03T00:00:00Z\","
                + "\"to\":\"2026-12-10T00:00:00Z\"}", filter).get(0);
        assertEquals(3L, week.get("entity_days"));
        assertEquals(4L, week.get("entity_events"));
        // 기간 끝 뒤의 날은 처음 본 날에 들지 않는다 — 12-03 하루만 보면 처음 = 12-03.
        assertEquals(1, searchAll("\"time_range\":{\"from\":\"2026-12-03T00:00:00Z\","
                + "\"to\":\"2026-12-04T00:00:00Z\"}", filter).size());
        // 레코드가 없는 날만 보면 행이 없다.
        assertEquals(0, searchAll("\"time_range\":{\"from\":\"2026-12-05T00:00:00Z\","
                + "\"to\":\"2026-12-06T00:00:00Z\"}", filter).size());
    }

    @Test
    @DisplayName("meta.covered: 날 단위로 넓혀 읽은 구간 — 날 경계에 맞으면 없음, 지평에 잘리면 지평부터, 전부 지평 앞이면 빈 구간")
    void covered() throws Exception {
        ExecutionContext ctx = context(TENANT);
        String hour = "\"time_range\":{\"from\":\"2026-12-08T10:00:00Z\",\"to\":\"2026-12-08T10:30:00Z\"}";
        assertEquals(Optional.of(dev.clipsplatform.data.query.ir.TimeRange.of(Instant.parse("2026-12-08T00:00:00Z"),
                Instant.parse("2026-12-09T00:00:00Z"))), engine.search(search(hour, ""), ctx, row -> true).covered());
        assertEquals(Optional.empty(), engine.aggregate(aggregation("{\"kind\":\"count\"}"), ctx).covered(),
                "날 경계에 맞은 기간은 그대로 읽었다");
        String old = "\"time_range\":{\"from\":\"2026-08-01T00:00:00Z\",\"to\":\"2026-12-09T00:00:00Z\"}";
        assertEquals(Instant.parse("2026-09-11T00:00:00Z"),
                engine.search(search(old, ""), ctx, row -> true).covered().orElseThrow().from(), "지평(오늘 − 90일)부터");
        String beyond = "\"time_range\":{\"from\":\"2026-08-01T00:00:00Z\",\"to\":\"2026-08-02T00:00:00Z\"}";
        dev.clipsplatform.data.query.ir.TimeRange empty = engine.search(search(beyond, ""), ctx, row -> true).covered()
                .orElseThrow();
        assertEquals(empty.from(), empty.to());
        // 다른 원천은 요청 범위 그대로다.
        assertEquals(Optional.empty(), engine.search(IrReader.readSearchQuery(Json.parse("{\"version\":\"v0\"," + hour
                + "}"), "/ir"), ctx, row -> true).covered());
    }

    @Test
    @DisplayName("보관 지평: 지평 밖 날은 행도 처음 본 날도 만들지 않는다")
    void retentionHorizon() throws Exception {
        assertEquals(0, searchAll("\"time_range\":{\"from\":\"2026-08-01T00:00:00Z\","
                + "\"to\":\"2026-08-02T00:00:00Z\"}", "").size());
        InMemoryQueryEngine longer = new InMemoryQueryEngine("memory", List.of(
                threat(TENANT, 41, "2026-08-01T00:00:00Z").ip("src_ip", "10.0.0.9").build(),
                threat(TENANT, 41, "2026-12-08T14:00:00Z").ip("src_ip", "10.0.0.9").build()),
                SchemaFieldRegistry.load(), new InMemoryQueryEngine.EntityOptions(EntitySource.DEFAULT_KINDS, 365, TODAY));
        List<Long> first = new ArrayList<>();
        longer.search(search(DAY_RANGE, ""), context(TENANT), row -> {
            first.add((Long) fields(row.fields()).get("entity_first_seen"));
            return true;
        });
        assertEquals(List.of(micros("2026-08-01T00:00:00Z")), first, "보관을 늘리면 지평이 넓어진다");
    }

    @Test
    @DisplayName("검색: 기본 정렬 처음 본 시각 내림차순, 처음·마지막 시각은 늘, 커서로 끝까지 같은 순서. 건수 질의와 같다")
    void searchPaging() throws Exception {
        SearchQuery query = search(DAY_RANGE, "\"fields\":[\"entity_value\"],\"limit\":2");
        List<String> seen = new ArrayList<>();
        Optional<String> cursor = Optional.empty();
        do {
            SearchQuery page = new SearchQuery(query.comment(), query.timeRange(), query.filter(), query.sort(), cursor,
                    query.limit(), query.fields(), query.source());
            SearchExecution run = executor.search(page, CALLER, ExecutionOptions.defaults(), row -> {
                Map<String, Object> fields = fields(row.fields());
                assertEquals(Set.of("entity_value", "entity_first_seen", "entity_last_seen"), fields.keySet());
                seen.add(fields.get("entity_value") + "@" + fields.get("entity_first_seen"));
                return true;
            });
            cursor = run.outcome().nextCursor();
        } while (cursor.isPresent());
        assertEquals(9, seen.size());
        assertEquals("SQLi@" + micros("2026-12-08T17:00:00Z"), seen.get(0));
        assertEquals("10.0.0.1@" + micros("2026-12-03T10:00:00Z"), seen.get(8));
        CountQuery count = query.toCountQuery();
        assertEquals(9L, executor.count(count, CALLER, ExecutionOptions.defaults()).outcome().count());
    }

    @Test
    @DisplayName("4.12: 레코드 필드는 모르는 필드, recv_time 축 거절. 4.13: time_series 거절. 4.14: 원천을 모르는 엔진은 거절")
    void validation() throws Exception {
        for (String field : List.of("src_ip", "event_time", "action", "signature")) {
            IrException e = assertThrows(IrException.class, () -> validator.validate(aggregation(
                    "{\"kind\":\"top_n\",\"field\":\"" + field + "\",\"limit\":5}"), engine.capabilities(), 1000));
            assertEquals(ProblemTypes.UNKNOWN_FIELD, e.problemType(), field);
        }
        AggregationQuery recv = IrReader.readAggregationQuery(Json.parse("{\"version\":\"v0\",\"source\":\"entities\","
                + "\"time_range\":{\"field\":\"recv_time\",\"from\":\"2026-12-08T00:00:00Z\",\"to\":\"2026-12-09T00:00:00Z\"},"
                + "\"aggregation\":{\"kind\":\"count\"}}"), "/ir");
        assertEquals(ProblemTypes.INVALID_TIME_RANGE, assertThrows(IrException.class,
                () -> validator.validate(recv, engine.capabilities(), 1000)).problemType());
        IrException series = assertThrows(IrException.class, () -> validator.validate(aggregation(
                "{\"kind\":\"time_series\",\"interval\":\"1d\",\"metrics\":[{\"op\":\"count\"}]}"), engine.capabilities(), 1000));
        assertEquals(ProblemTypes.UNSUPPORTED_CAPABILITY, series.problemType());
        // 모든 칸이 필터·차원·지표가 된다(§3.4 "쓸 수 있는 연산").
        for (String field : EntitySource.fieldNames()) {
            validator.validate(aggregation("{\"kind\":\"top_n\",\"field\":\"" + field + "\",\"limit\":5}"),
                    engine.capabilities(), 1000);
        }
        Capabilities base = engine.capabilities();
        Capabilities withoutEntities = new Capabilities(base.filterOps(), base.aggregationKinds(), base.metricOps(),
                base.intervals(), base.maxGroupByFields(), base.maxSortKeys(), base.exactDistinctCount(),
                base.caseSensitiveMatch(), base.reportsScannedRows(), base.hasRollups(), base.storesRaw(),
                base.cursorPaging(), Map.of(), Set.of("records", "attacks"));
        IrException unsupported = assertThrows(IrException.class,
                () -> validator.validate(aggregation("{\"kind\":\"count\"}"), withoutEntities, 1000));
        assertEquals(ProblemTypes.UNSUPPORTED_CAPABILITY, unsupported.problemType());
        assertEquals("/source", unsupported.errors().get(0).pointer());
        // 엔진도 검증을 건너뛴 time_series를 표로 내지 않는다.
        QueryException engineSide = assertThrows(QueryException.class, () -> engine.aggregate(aggregation(
                "{\"kind\":\"time_series\",\"interval\":\"1d\",\"metrics\":[{\"op\":\"count\"}]}"), context(TENANT)));
        assertEquals(ProblemTypes.UNSUPPORTED_CAPABILITY, engineSide.problemType());
    }

    @Test
    @DisplayName("IR source entities는 읽고 다시 쓰면 같다. 다른 원천의 커서로 이어 읽지 못한다")
    void roundTripAndCursor() throws Exception {
        AggregationQuery query = aggregation("{\"kind\":\"count\"}");
        assertEquals(query, IrReader.readAggregationQuery(Json.parse(IrWriter.write(query).toJson()), "/ir"));
        SearchQuery records = IrReader.readSearchQuery(Json.parse("{\"version\":\"v0\"," + DAY_RANGE + ",\"limit\":1}"),
                "/ir");
        String cursor = executor.search(records, CALLER, ExecutionOptions.defaults(), row -> true).outcome()
                .nextCursor().orElseThrow();
        SearchQuery entities = new SearchQuery(Optional.empty(), records.timeRange(), Optional.empty(), List.of(),
                Optional.of(cursor), Optional.of(1), List.of(), Source.ENTITIES);
        assertEquals(ProblemTypes.INVALID_CURSOR, assertThrows(QueryException.class,
                () -> executor.search(entities, CALLER, ExecutionOptions.defaults(), row -> true)).problemType());
    }

    @Test
    @DisplayName("다른 테넌트의 개체는 보이지 않는다(ADR-0002)")
    void tenantIsolation() throws Exception {
        AggregationExecution mine = executor.aggregate(aggregation("{\"kind\":\"count\"}"), CALLER,
                ExecutionOptions.defaults());
        AggregationExecution theirs = executor.aggregate(aggregation("{\"kind\":\"count\"}"),
                new QueryCaller(OTHER_TENANT, Set.of(), "t"), ExecutionOptions.defaults());
        assertEquals(List.of(List.of(9L)), mine.outcome().rows());
        assertEquals(List.of(List.of(1L)), theirs.outcome().rows());
    }

    @Test
    @DisplayName("IPv6 글자는 ClickHouse formatIPv6과 같다(RFC 5952 축약, 한 묶음 0은 줄이지 않음, ::a.b.c.d)")
    void ipv6Text() {
        assertEquals("2001:db8::1", text("2001:DB8:0:0:0:0:0:1"));
        assertEquals("2001:db8:0:1:1:1:1:1", text("2001:db8:0:1:1:1:1:1"));
        assertEquals("2001:0:0:1::1", text("2001:0:0:1:0:0:0:1"));
        assertEquals("::1", text("::1"));
        assertEquals("fe80::", text("fe80::"));
        assertEquals("::1.2.3.4", text("::1.2.3.4"));
    }

    // ------------------------------------------------------------------ 도우미

    private static String text(String ip) {
        return MemoryEntities.ipv6Text(IpAddress.parse(ip).bytes());
    }

    private List<Map<String, Object>> searchAll(String range, String rest) throws Exception {
        List<Map<String, Object>> rows = new ArrayList<>();
        executor.search(search(range, rest + (rest.isEmpty() ? "" : ",") + "\"limit\":1000"), CALLER,
                ExecutionOptions.defaults(), row -> {
                    rows.add(fields(row.fields()));
                    return true;
                });
        return rows;
    }

    private static String eq(String field, String value) {
        return "{\"op\":\"eq\",\"field\":\"" + field + "\",\"value\":{\"type\":\"string\",\"value\":\"" + value + "\"}}";
    }

    private static ExecutionContext context(int tenant) {
        return new ExecutionContext(tenant, Set.of(), 1000, 0, 0, Duration.ofSeconds(5), "t");
    }

    private static AggregationQuery aggregation(String aggregation) throws IrException {
        return IrReader.readAggregationQuery(parse("{\"version\":\"v0\",\"source\":\"entities\"," + DAY_RANGE
                + ",\"aggregation\":" + aggregation + "}"), "/ir");
    }

    private static SearchQuery search(String range, String rest) throws IrException {
        return IrReader.readSearchQuery(parse("{\"version\":\"v0\",\"source\":\"entities\"," + range
                + (rest.isEmpty() ? "" : "," + rest) + "}"), "/ir");
    }

    private static Json parse(String json) {
        try {
            return Json.parse(json);
        } catch (JsonParseException e) {
            throw new IllegalArgumentException(json, e);
        }
    }

    private static Map<String, Object> fields(ResultFieldCursor cursor) {
        Map<String, Object> out = new LinkedHashMap<>();
        while (cursor.next()) {
            Object value = switch (cursor.type()) {
                case STRING -> cursor.stringValue().toString();
                case IP -> ipText(cursor.ipValue());
                case TIMESTAMP -> cursor.timestampMicrosValue();
                default -> cursor.longValue();
            };
            out.put(cursor.name(), value);
        }
        return out;
    }

    private static String ipText(byte[] bytes) {
        try {
            return java.net.InetAddress.getByAddress(bytes).getHostAddress();
        } catch (java.net.UnknownHostException e) {
            throw new IllegalStateException("IP 바이트 길이가 틀리다: " + bytes.length, e);
        }
    }

    private static long micros(String time) {
        return MemoryValue.toMicros(Instant.parse(time));
    }

    private static MemoryRecord.Builder threat(int tenant, long device, String time) {
        return MemoryRecord.builder(tenant, 1, Instant.parse(time)).string("category", "threat")
                .put("device_type", MemoryValue.ofInt32(3)).int64("device_id", device);
    }

    private static MemoryRecord.Builder traffic(int tenant, long device, String time, String action) {
        return MemoryRecord.builder(tenant, 1, Instant.parse(time)).string("category", "traffic")
                .put("device_type", MemoryValue.ofInt32(3)).int64("device_id", device).string("action", action);
    }
}
