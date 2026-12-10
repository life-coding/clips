package dev.clipsplatform.data.query.memory;

// 원천 attacks의 기준 구현과 검사(H15). 규칙: spec/ir/README.md §3.3(행·시간 겹침·연결된 탐지 레코드 S9), §4 4.12~4.14.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.AggregationExecution;
import dev.clipsplatform.data.query.Capabilities;
import dev.clipsplatform.data.query.ExecutionOptions;
import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryCaller;
import dev.clipsplatform.data.query.QueryEngineRegistry;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.QueryExecutor;
import dev.clipsplatform.data.query.QueryLimits;
import dev.clipsplatform.data.query.QueryValidator;
import dev.clipsplatform.data.query.ResultColumn;
import dev.clipsplatform.data.query.ResultFieldCursor;
import dev.clipsplatform.data.query.SearchExecution;
import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.CountQuery;
import dev.clipsplatform.data.query.ir.IrException;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.ir.IrWriter;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.ir.Source;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonParseException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class AttackSourceTest {

    private static final int TENANT = 0;
    private static final int OTHER_TENANT = 7;
    private static final String RANGE =
            "\"time_range\":{\"from\":\"2026-12-08T00:00:00Z\",\"to\":\"2026-12-09T00:00:00Z\"}";

    /**
     * 공격(장비 3/21):
     * <ul>
     *   <li>A-1: 12-08 09:00 start(rate 100, Zone-A) · 09:30 continue(rate 300, Zone-B) — 진행 중, 존은 코드 포인트 최대 Zone-B</li>
     *   <li>A-2: 12-07 23:00 start · 12-08 01:00 end — 기간 앞에서 시작해 걸친 끝난 공격. ddos rate 없음, 연결된 탐지 레코드
     *       threat_rate 5000(공격 구간 밖 12-01)·700 → 최고 5000</li>
     *   <li>A-3: 12-06에 시작·끝 — 기간과 겹치지 않는다</li>
     *   <li>a-1: 12-08 05:00 "START"(라벨과 철자가 달라 단계로 세지 않음) — A-1과 다른 공격(cs)</li>
     * </ul>
     * 장비 3/22의 A-1은 다른 공격이다. 탐지 레코드만 있는 A-9는 행이 아니다. 빈 attack_id 레코드는 모으지 않는다.
     * 다른 테넌트의 A-1은 보이지 않는다. 12-08의 metrics 레코드는 attacks에 영향이 없다.
     */
    private final InMemoryQueryEngine engine = new InMemoryQueryEngine(List.of(
            ddos(TENANT, 21, "2026-12-08T09:00:00Z", "A-1", "start", 100L, "Zone-A"),
            ddos(TENANT, 21, "2026-12-08T09:30:00Z", "A-1", "continue", 300L, "Zone-B"),
            ddos(TENANT, 21, "2026-12-07T23:00:00Z", "A-2", "start", null, "Zone-A"),
            ddos(TENANT, 21, "2026-12-08T01:00:00Z", "A-2", "end", null, "Zone-A"),
            threat(TENANT, 21, "2026-12-01T00:00:00Z", "A-2", 5000L),
            threat(TENANT, 21, "2026-12-08T00:30:00Z", "A-2", 700L),
            ddos(TENANT, 21, "2026-12-06T10:00:00Z", "A-3", "start", 50L, "Zone-A"),
            ddos(TENANT, 21, "2026-12-06T11:00:00Z", "A-3", "end", 60L, "Zone-A"),
            ddos(TENANT, 21, "2026-12-08T05:00:00Z", "a-1", "START", null, null),
            ddos(TENANT, 22, "2026-12-08T10:00:00Z", "A-1", "start", 10L, "Zone-C"),
            threat(TENANT, 21, "2026-12-08T03:00:00Z", "A-9", 9999L),
            threat(TENANT, 22, "2026-12-08T03:00:00Z", "A-2", 8888L),
            ddos(TENANT, 21, "2026-12-08T06:00:00Z", "", "start", 1L, "Zone-A"),
            ddos(OTHER_TENANT, 21, "2026-12-08T09:00:00Z", "A-1", "start", 1L, "Zone-A"),
            MemoryRecord.builder(TENANT, 1, Instant.parse("2026-12-08T02:00:00Z"))
                    .string("category", "metrics").int64("device_id", 21).build()));

    private final QueryExecutor executor = new QueryExecutor(new QueryEngineRegistry(List.of(engine)),
            SchemaFieldRegistry.load(), QueryLimits.defaults());
    private final QueryValidator validator = new QueryValidator(SchemaFieldRegistry.load(), QueryLimits.defaults());
    private static final QueryCaller CALLER = new QueryCaller(TENANT, Set.of(), "t");

    @Test
    @DisplayName("공격 행: 키·처음·마지막·존·최고 속도(연결된 탐지 포함)·단계·상태·레코드 수, 기간과 겹치는 것만 (§3.3)")
    void rowsAndOverlap() throws Exception {
        AggregationExecution run = aggregate("{\"kind\":\"group_by\",\"fields\":[\"device_id\",\"attack_id\",\"zone\","
                + "\"attack_state\"],\"metrics\":[{\"op\":\"min\",\"field\":\"attack_started_at\",\"alias\":\"s\"},"
                + "{\"op\":\"max\",\"field\":\"attack_last_seen\",\"alias\":\"l\"},"
                + "{\"op\":\"max\",\"field\":\"attack_peak_rate\",\"alias\":\"p\"},"
                + "{\"op\":\"max\",\"field\":\"attack_phase_count\",\"alias\":\"n\"},"
                + "{\"op\":\"sum\",\"field\":\"attack_events\",\"alias\":\"e\"}],"
                + "\"sort\":[{\"key\":\"device_id\",\"order\":\"asc\"},{\"key\":\"attack_id\",\"order\":\"asc\"}],"
                + "\"limit\":100}", null);
        assertEquals(List.of("device_id:INT64", "attack_id:STRING", "zone:STRING", "attack_state:STRING",
                "s:TIMESTAMP", "l:TIMESTAMP", "p:INT64", "n:INT32", "e:INT64"), columns(run));
        List<List<Object>> rows = run.outcome().rows();
        assertEquals(4, rows.size(), rows.toString());
        assertEquals(List.of(21L, "A-1", "Zone-B", "open", "2026-12-08T09:00:00Z", "2026-12-08T09:30:00Z", 300L, 2L,
                2L), rows.get(0));
        // 기간 앞에서 시작했지만 겹친다. 값은 자르지 않는다. 최고 속도는 탐지 레코드에서(구간 밖 5000 포함, 다른 장비 8888 제외).
        assertEquals(List.of(21L, "A-2", "Zone-A", "closed", "2026-12-07T23:00:00Z", "2026-12-08T01:00:00Z", 5000L,
                2L, 2L), rows.get(1));
        // 라벨과 철자가 다른 단계는 세지 않는다 — 끝을 못 봤으니 진행 중. 존·속도가 없으면 값 없음.
        List<Object> lower = rows.get(2);
        assertEquals(List.of(21L, "a-1"), lower.subList(0, 2));
        assertNull(lower.get(2));
        assertEquals("open", lower.get(3));
        assertNull(lower.get(6));
        assertEquals(0L, lower.get(7));
        assertEquals(List.of(22L, "A-1", "Zone-C", "open"), rows.get(3).subList(0, 4));
        assertTrue(run.outcome().fromRollup().isEmpty(), "공격 행은 롤업을 쓰지 않는다 — 비워 둔다");
    }

    @Test
    @DisplayName("q16 모양: 진행 중 공격 수, 건수 질의와 같다")
    void openCount() throws Exception {
        String filter = "{\"op\":\"eq\",\"field\":\"attack_state\",\"value\":{\"type\":\"string\",\"value\":\"OPEN\"}}";
        assertEquals(List.of(List.of(3L)), aggregate("{\"kind\":\"count\"}", filter).outcome().rows(),
                "attack_state는 ci — OPEN도 open이다");
        CountQuery count = new CountQuery(Optional.empty(), aggregation("{\"kind\":\"count\"}", filter).timeRange(),
                aggregation("{\"kind\":\"count\"}", filter).filter(), Source.ATTACKS);
        assertEquals(3L, executor.count(count, CALLER, ExecutionOptions.defaults()).outcome().count());
    }

    @Test
    @DisplayName("목록 칸 attack_phases는 원소마다 비교하고 enum 순서다")
    void phasesList() throws Exception {
        List<List<Object>> rows = new ArrayList<>();
        SearchQuery query = search("\"filter\":{\"op\":\"eq\",\"field\":\"attack_phases\",\"value\":{\"type\":\"string\","
                + "\"value\":\"end\"}},\"fields\":[\"attack_id\",\"attack_phases\"]");
        executor.search(query, CALLER, ExecutionOptions.defaults(), row -> {
            Map<String, Object> fields = fields(row.fields());
            rows.add(List.of(fields.get("attack_id"), fields.get("attack_phases")));
            return true;
        });
        assertEquals(List.of(List.of("A-2", List.of("start", "end"))), rows);
    }

    @Test
    @DisplayName("q18 모양 검색: 기본 정렬 시작 시각 내림차순, 투영과 무관하게 시작·마지막 시각, raw 없음, 커서로 이어 읽기")
    void searchRows() throws Exception {
        List<Map<String, Object>> rows = new ArrayList<>();
        List<Boolean> raws = new ArrayList<>();
        SearchQuery query = search("\"fields\":[\"attack_id\"],\"limit\":2");
        SearchExecution first = executor.search(query, CALLER, ExecutionOptions.defaults(), row -> {
            rows.add(fields(row.fields()));
            raws.add(row.raw().isPresent());
            return true;
        });
        assertEquals(Set.of("attack_id", "attack_started_at", "attack_last_seen"), rows.get(0).keySet());
        assertEquals(List.of(false, false), raws);
        assertEquals("A-1", rows.get(0).get("attack_id"));
        assertTrue(first.outcome().nextCursor().isPresent());
        SearchQuery next = new SearchQuery(query.comment(), query.timeRange(), query.filter(), query.sort(),
                first.outcome().nextCursor(), query.limit(), query.fields(), query.source());
        executor.search(next, CALLER, ExecutionOptions.defaults(), row -> {
            rows.add(fields(row.fields()));
            return true;
        });
        List<Object> order = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            order.add(row.get("attack_id") + "@" + row.get("attack_started_at"));
        }
        // 시작 시각 내림차순: 장비 22 A-1(10:00), 장비 21 A-1(09:00), a-1(05:00), A-2(12-07 23:00).
        assertEquals(List.of("A-1@" + micros("2026-12-08T10:00:00Z"), "A-1@" + micros("2026-12-08T09:00:00Z"),
                "a-1@" + micros("2026-12-08T05:00:00Z"), "A-2@" + micros("2026-12-07T23:00:00Z")), order);
    }

    @Test
    @DisplayName("레코드 원천의 커서로 공격 행을 이어 읽지 못한다")
    void cursorBoundToSource() throws Exception {
        SearchQuery records = IrReader.readSearchQuery(Json.parse("{\"version\":\"v0\"," + RANGE + ",\"limit\":1}"), "/ir");
        String cursor = executor.search(records, CALLER, ExecutionOptions.defaults(), row -> true).outcome()
                .nextCursor().orElseThrow();
        SearchQuery attacks = new SearchQuery(Optional.empty(), records.timeRange(), Optional.empty(), List.of(),
                Optional.of(cursor), Optional.of(1), List.of(), Source.ATTACKS);
        QueryException e = assertThrows(QueryException.class,
                () -> executor.search(attacks, CALLER, ExecutionOptions.defaults(), row -> true));
        assertEquals(ProblemTypes.INVALID_CURSOR, e.problemType());
    }

    @Test
    @DisplayName("4.12: 레코드 필드·별칭은 모르는 필드, recv_time 축은 거절. 4.14: 원천을 모르는 엔진은 거절")
    void validation() throws Exception {
        for (String field : List.of("event_time", "src_ip", "rate", "category")) {
            IrException e = assertThrows(IrException.class, () -> validator.validate(aggregation(
                    "{\"kind\":\"top_n\",\"field\":\"" + field + "\",\"limit\":5}", null), engine.capabilities(), 1000));
            assertEquals(ProblemTypes.UNKNOWN_FIELD, e.problemType(), field);
        }
        AggregationQuery recv = IrReader.readAggregationQuery(Json.parse("{\"version\":\"v0\",\"source\":\"attacks\","
                + "\"time_range\":{\"field\":\"recv_time\",\"from\":\"2026-12-08T00:00:00Z\",\"to\":\"2026-12-09T00:00:00Z\"},"
                + "\"aggregation\":{\"kind\":\"count\"}}"), "/ir");
        assertEquals(ProblemTypes.INVALID_TIME_RANGE, assertThrows(IrException.class,
                () -> validator.validate(recv, engine.capabilities(), 1000)).problemType());
        Capabilities base = engine.capabilities();
        Capabilities recordsOnly = new Capabilities(base.filterOps(), base.aggregationKinds(), base.metricOps(),
                base.intervals(), base.maxGroupByFields(), base.maxSortKeys(), base.exactDistinctCount(),
                base.caseSensitiveMatch(), base.reportsScannedRows(), base.hasRollups(), base.storesRaw(),
                base.cursorPaging(), Map.of());
        IrException unsupported = assertThrows(IrException.class,
                () -> validator.validate(aggregation("{\"kind\":\"count\"}", null), recordsOnly, 1000));
        assertEquals(ProblemTypes.UNSUPPORTED_CAPABILITY, unsupported.problemType());
        assertEquals("/source", unsupported.errors().get(0).pointer());
        assertFalse(recordsOnly.supportsSource(Source.ATTACKS));
        assertTrue(base.supportsSource(Source.ATTACKS));
    }

    @Test
    @DisplayName("S13 시계열: 공격은 시작 시각 버킷 하나에만, 기간 안에 시작한 공격만(겹침이 아니다)")
    void timeSeriesByStart() throws Exception {
        String series = "{\"kind\":\"time_series\",\"interval\":\"1h\",\"metrics\":[{\"op\":\"count\"},"
                + "{\"op\":\"max\",\"field\":\"attack_peak_rate\",\"alias\":\"peak\"}]}";
        validator.validate(aggregation(series, null), engine.capabilities(), 1000);
        // 12-07 23:00에 시작한 A-2는 기간과 겹치지만 시작이 기간 밖이라 없다. A-1(장비 21)은 09:30 레코드가 있어도 09시 버킷 하나.
        assertEquals(List.of(java.util.Arrays.asList("2026-12-08T05:00:00Z", 1L, null), List.of("2026-12-08T09:00:00Z", 1L, 300L),
                List.of("2026-12-08T10:00:00Z", 1L, 10L)), rows(aggregate(series, null).outcome().rows()));
        String daily = "{\"kind\":\"time_series\",\"interval\":\"1d\",\"metrics\":[{\"op\":\"count\"}]}";
        assertEquals(List.of(List.of("2026-12-08T00:00:00Z", 3L)), rows(aggregate(daily, null).outcome().rows()),
                "버킷 합 = 기간에 시작한 공격 수 — 겹침 건수(4)가 아니다");
    }

    @Test
    @DisplayName("IR source는 읽고 다시 쓰면 같다. records는 쓰지 않는다(정규형). 모르는 원천은 400")
    void irRoundTrip() throws Exception {
        AggregationQuery query = aggregation("{\"kind\":\"count\"}", null);
        assertEquals(Source.ATTACKS, query.source());
        assertEquals(query, IrReader.readAggregationQuery(Json.parse(IrWriter.write(query).toJson()), "/ir"));
        AggregationQuery records = IrReader.readAggregationQuery(Json.parse("{\"version\":\"v0\",\"source\":\"records\","
                + RANGE + ",\"aggregation\":{\"kind\":\"count\"}}"), "/ir");
        assertEquals(Source.RECORDS, records.source());
        assertFalse(IrWriter.write(records).toJson().contains("source"));
        IrException unknown = assertThrows(IrException.class, () -> IrReader.readAggregationQuery(Json.parse(
                "{\"version\":\"v0\",\"source\":\"sessions\"," + RANGE + ",\"aggregation\":{\"kind\":\"count\"}}"), "/ir"));
        assertEquals(ProblemTypes.BAD_REQUEST, unknown.problemType());
        assertEquals("/ir/source", unknown.errors().get(0).pointer());
    }

    @Test
    @DisplayName("다른 테넌트의 공격은 보이지 않는다(ADR-0002)")
    void tenantIsolation() throws Exception {
        AggregationExecution mine = executor.aggregate(aggregation("{\"kind\":\"count\"}", null), CALLER,
                ExecutionOptions.defaults());
        AggregationExecution theirs = executor.aggregate(aggregation("{\"kind\":\"count\"}", null),
                new QueryCaller(OTHER_TENANT, Set.of(), "t"), ExecutionOptions.defaults());
        assertEquals(List.of(List.of(4L)), mine.outcome().rows());
        assertEquals(List.of(List.of(1L)), theirs.outcome().rows());
    }

    // ------------------------------------------------------------------ 도우미

    /** null 칸을 허용하는 비교용 복사(List.of는 null을 받지 않는다). */
    private static List<List<Object>> rows(List<List<Object>> rows) {
        List<List<Object>> out = new ArrayList<>();
        for (List<Object> row : rows) {
            out.add(new ArrayList<>(row));
        }
        return out;
    }

    private AggregationExecution aggregate(String aggregation, String filter) throws Exception {
        return executor.aggregate(aggregation(aggregation, filter), CALLER, ExecutionOptions.defaults());
    }

    private static AggregationQuery aggregation(String aggregation, String filter) throws IrException {
        return IrReader.readAggregationQuery(parse("{\"version\":\"v0\",\"source\":\"attacks\"," + RANGE
                + (filter == null ? "" : ",\"filter\":" + filter) + ",\"aggregation\":" + aggregation + "}"), "/ir");
    }

    private static SearchQuery search(String rest) throws IrException {
        return IrReader.readSearchQuery(parse("{\"version\":\"v0\",\"source\":\"attacks\"," + RANGE + "," + rest + "}"),
                "/ir");
    }

    private static Json parse(String json) {
        try {
            return Json.parse(json);
        } catch (JsonParseException e) {
            throw new IllegalArgumentException(json, e);
        }
    }

    private static List<String> columns(AggregationExecution run) {
        List<String> out = new ArrayList<>();
        for (ResultColumn column : run.outcome().columns()) {
            out.add(column.name() + ":" + column.type());
        }
        return out;
    }

    private static Map<String, Object> fields(ResultFieldCursor cursor) {
        Map<String, Object> out = new LinkedHashMap<>();
        while (cursor.next()) {
            Object value = switch (cursor.type()) {
                case STRING -> cursor.stringValue().toString();
                case STRING_LIST -> {
                    List<String> items = new ArrayList<>();
                    cursor.stringListValue().forEach(item -> items.add(item.toString()));
                    yield items;
                }
                case TIMESTAMP -> cursor.timestampMicrosValue();
                default -> cursor.longValue();
            };
            out.put(cursor.name(), value);
        }
        return out;
    }

    private static long micros(String time) {
        return MemoryValue.toMicros(Instant.parse(time));
    }

    private static MemoryRecord ddos(int tenant, long device, String time, String attack, String phase, Long rate,
            String zone) {
        MemoryRecord.Builder b = MemoryRecord.builder(tenant, 1, Instant.parse(time))
                .string("category", "ddos").put("device_type", MemoryValue.ofInt32(3)).int64("device_id", device)
                .string("attack_id", attack).string("attack_phase", phase);
        if (rate != null) {
            b.int64("rate", rate);
        }
        if (zone != null) {
            b.string("zone", zone);
        }
        return b.build();
    }

    private static MemoryRecord threat(int tenant, long device, String time, String attack, long rate) {
        return MemoryRecord.builder(tenant, 1, Instant.parse(time))
                .string("category", "threat").put("device_type", MemoryValue.ofInt32(3)).int64("device_id", device)
                .string("threat_attack_id", attack).int64("threat_rate", rate).build();
    }
}
