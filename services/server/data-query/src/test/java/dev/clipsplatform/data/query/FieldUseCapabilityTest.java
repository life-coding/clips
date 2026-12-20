package dev.clipsplatform.data.query;

// 필드별 미지원 신고(Capabilities.unsupportedFieldUses)를 실행 전에 대조하는지 본다.
// 근거: spec/interfaces/query-engine.md §5.6~5.9 (S3), 작업 H5 추가 범위.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.CountQuery;
import dev.clipsplatform.data.query.ir.IrException;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class FieldUseCapabilityTest {

    private static final QueryCaller CALLER = new QueryCaller(SampleRecords.TENANT, Set.of(), "request-1");
    private static final String RANGE =
            "\"version\":\"v0\",\"time_range\":{\"from\":\"2026-11-30T00:00:00Z\",\"to\":\"2026-12-01T00:00:00Z\"}";

    @Test
    @DisplayName("검색 정렬 키가 sort 미지원 필드면 실행 전에 422로 거절하고, detail에 필드와 쓰임을 적는다")
    void sortRejected() throws Exception {
        LimitedEngine engine = new LimitedEngine(Map.of("dst_port", Set.of("sort")));
        IrException e = assertThrows(IrException.class, () -> executor(engine).search(
                search("\"sort\":[{\"field\":\"event_time\",\"order\":\"desc\"},{\"field\":\"dst_port\",\"order\":\"asc\"}]"),
                CALLER, ExecutionOptions.defaults(), row -> true));
        assertUnsupported(e, "/sort/1");
        assertTrue(e.getMessage().contains("dst_port") && e.getMessage().contains("sort"), e.getMessage());
        assertFalse(engine.executed, "거절된 질의가 엔진에 닿았다");
    }

    @Test
    @DisplayName("sort를 생략하면 기본 정렬 필드(event_time)도 대조한다")
    void defaultSortChecked() throws Exception {
        LimitedEngine engine = new LimitedEngine(Map.of("event_time", Set.of("sort")));
        IrException e = assertThrows(IrException.class, () -> executor(engine).search(
                search(null), CALLER, ExecutionOptions.defaults(), row -> true));
        assertUnsupported(e, "/sort");
    }

    @Test
    @DisplayName("차원: top_n.field, time_series.group_by[], group_by.fields[]")
    void dimensionRejected() throws Exception {
        LimitedEngine engine = new LimitedEngine(Map.of("src_country", Set.of("dimension")));
        assertAggregationRejected(engine,
                "{\"kind\":\"top_n\",\"field\":\"src_country\",\"limit\":10}", "/aggregation/field");
        assertAggregationRejected(engine,
                "{\"kind\":\"time_series\",\"interval\":\"1h\",\"metrics\":[{\"op\":\"count\"}],"
                        + "\"group_by\":[\"action\",\"src_country\"],\"limit\":5}", "/aggregation/group_by/1");
        assertAggregationRejected(engine,
                "{\"kind\":\"group_by\",\"fields\":[\"src_country\"],\"metrics\":[{\"op\":\"count\"}],\"limit\":10}",
                "/aggregation/fields/0");
        assertFalse(engine.executed);
    }

    @Test
    @DisplayName("지표: sum·distinct_count 지표의 field, distinct_count.field")
    void metricRejected() throws Exception {
        LimitedEngine engine = new LimitedEngine(Map.of("dst_port", Set.of("metric")));
        assertAggregationRejected(engine,
                "{\"kind\":\"distinct_count\",\"field\":\"dst_port\"}", "/aggregation/field");
        assertAggregationRejected(engine,
                "{\"kind\":\"group_by\",\"fields\":[\"action\"],\"metrics\":[{\"op\":\"count\"},"
                        + "{\"op\":\"sum\",\"field\":\"dst_port\"}],\"limit\":10}", "/aggregation/metrics/1/field");
        assertAggregationRejected(engine,
                "{\"kind\":\"top_n\",\"field\":\"action\",\"metric\":{\"op\":\"sum\",\"field\":\"dst_port\"},"
                        + "\"limit\":10}", "/aggregation/metric/field");
        assertFalse(engine.executed);
    }

    @Test
    @DisplayName("적힌 쓰임만 막는다: dimension 미지원 필드를 지표·정렬·조건으로는 쓸 수 있다")
    void onlyListedUseRejected() throws Exception {
        LimitedEngine engine = new LimitedEngine(Map.of("dst_port", Set.of("dimension")));
        QueryExecutor executor = executor(engine);
        executor.aggregate(aggregation("{\"kind\":\"distinct_count\",\"field\":\"dst_port\"}"),
                CALLER, ExecutionOptions.defaults());
        executor.search(search("\"sort\":[{\"field\":\"dst_port\",\"order\":\"asc\"}]"),
                CALLER, ExecutionOptions.defaults(), row -> true);
        // 필터는 필드별 신고의 대상이 아니다(§5: sort·dimension·metric만).
        executor.count(new CountQuery(java.util.Optional.empty(), search(null).timeRange(),
                java.util.Optional.of(IrReader.readFilter(Json.parse(
                        "{\"op\":\"eq\",\"field\":\"dst_port\",\"value\":{\"type\":\"int64\",\"value\":445}}"),
                        "/filter"))), CALLER, ExecutionOptions.defaults());
        assertTrue(engine.executed);
    }

    @Test
    @DisplayName("질의가 별칭을 써도 원 필드 이름의 신고로 거절한다 (별칭 우회 방지)")
    void aliasResolved() throws Exception {
        String alias = SchemaFieldRegistry.load().find("src_country").orElseThrow().aliases().get(0);
        LimitedEngine engine = new LimitedEngine(Map.of("src_country", Set.of("dimension")));
        assertAggregationRejected(engine,
                "{\"kind\":\"top_n\",\"field\":\"" + alias + "\",\"limit\":10}", "/aggregation/field");
    }

    @Test
    @DisplayName("S3 이전 생성자는 빈 맵이고, 빈 맵은 필드 단위로 아무것도 막지 않는다 (§5.9)")
    void legacyConstructorIsEmpty() throws Exception {
        Capabilities legacy = new InMemoryQueryEngine(SampleRecords.all()).capabilities();
        assertEquals(Map.of(), legacy.unsupportedFieldUses());
        assertTrue(legacy.supportsFieldUse("dst_port", FieldUse.SORT));
        LimitedEngine engine = new LimitedEngine(Map.of());
        executor(engine).aggregate(aggregation(
                "{\"kind\":\"group_by\",\"fields\":[\"src_country\"],\"metrics\":[{\"op\":\"sum\",\"field\":\"dst_port\"}],"
                        + "\"limit\":10}"), CALLER, ExecutionOptions.defaults());
        assertTrue(engine.executed);
    }

    @Test
    @DisplayName("맵은 복사해 불변으로 보관한다")
    void defensiveCopy() {
        Map<String, Set<String>> source = new HashMap<>(Map.of("dst_port", Set.of("sort")));
        Capabilities capabilities = LimitedEngine.capabilities(source);
        source.put("action", Set.of("sort"));
        assertTrue(capabilities.supportsFieldUse("action", FieldUse.SORT));
        assertFalse(capabilities.supportsFieldUse("dst_port", FieldUse.SORT));
        assertThrows(UnsupportedOperationException.class,
                () -> capabilities.unsupportedFieldUses().put("x", Set.of()));
    }

    private static void assertAggregationRejected(LimitedEngine engine, String aggregation, String pointer)
            throws JsonParseException, IrException {
        AggregationQuery query = aggregation(aggregation);
        IrException e = assertThrows(IrException.class,
                () -> executor(engine).aggregate(query, CALLER, ExecutionOptions.defaults()));
        assertUnsupported(e, pointer);
    }

    private static void assertUnsupported(IrException e, String pointer) {
        assertEquals(ProblemTypes.UNSUPPORTED_CAPABILITY, e.problemType());
        assertEquals(List.of(pointer), e.errors().stream().map(error -> error.pointer()).toList());
    }

    private static QueryExecutor executor(QueryEngine engine) {
        return new QueryExecutor(new QueryEngineRegistry(List.of(engine)), SchemaFieldRegistry.load(),
                QueryLimits.defaults());
    }

    private static SearchQuery search(String extra) throws JsonParseException, IrException {
        String body = "{" + RANGE + (extra == null ? "" : "," + extra) + "}";
        return IrReader.readSearchQuery(Json.parse(body), "/ir");
    }

    private static AggregationQuery aggregation(String aggregation) throws JsonParseException, IrException {
        return IrReader.readAggregationQuery(Json.parse("{" + RANGE + ",\"aggregation\":" + aggregation + "}"), "/ir");
    }

    /** 기준 엔진에 필드별 미지원 신고만 더한 엔진. 실행됐는지 기록한다. */
    private static final class LimitedEngine implements QueryEngine {

        private final InMemoryQueryEngine delegate = new InMemoryQueryEngine("limited", SampleRecords.all());
        private final Capabilities capabilities;
        private boolean executed;

        LimitedEngine(Map<String, Set<String>> unsupportedFieldUses) {
            this.capabilities = capabilities(unsupportedFieldUses);
        }

        static Capabilities capabilities(Map<String, Set<String>> unsupportedFieldUses) {
            Capabilities base = new InMemoryQueryEngine(SampleRecords.all()).capabilities();
            return new Capabilities(base.filterOps(), base.aggregationKinds(), base.metricOps(), base.intervals(),
                    base.maxGroupByFields(), base.maxSortKeys(), base.exactDistinctCount(),
                    base.caseSensitiveMatch(), base.reportsScannedRows(), base.hasRollups(), base.storesRaw(),
                    base.cursorPaging(), unsupportedFieldUses);
        }

        @Override
        public String name() {
            return "limited";
        }

        @Override
        public Capabilities capabilities() {
            return capabilities;
        }

        @Override
        public boolean available() {
            return true;
        }

        @Override
        public SearchOutcome search(SearchQuery query, ExecutionContext ctx, RowSink sink) throws QueryException {
            executed = true;
            return delegate.search(query, ctx, sink);
        }

        @Override
        public AggregationOutcome aggregate(AggregationQuery query, ExecutionContext ctx) throws QueryException {
            executed = true;
            return delegate.aggregate(query, ctx);
        }

        @Override
        public CountOutcome count(CountQuery query, ExecutionContext ctx) throws QueryException {
            executed = true;
            return delegate.count(query, ctx);
        }
    }
}
