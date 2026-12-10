package dev.clipsplatform.data.query;

// S13(H19): IR 읽기·쓰기(having·percentile), 검사(4.16·4.17, 검사 순서 IR 규칙 → 엔진 능력), 기준 구현의 뜻(§3.5·§3.6).

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.IrException;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.ir.IrWriter;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import dev.clipsplatform.data.query.memory.MemoryPercentile;
import dev.clipsplatform.data.query.memory.MemoryRecord;
import dev.clipsplatform.data.query.memory.MemoryValue;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class HavingPercentileTest {

    private static final String RANGE = "\"time_range\":{\"from\":\"2026-12-08T00:00:00Z\",\"to\":\"2026-12-09T00:00:00Z\"}";

    /**
     * 출발지 a: bytes 10·20·30·40(4건), b: bytes 100(1건)·값 없음 1건, c: 값 없음 2건. 시각은 a 01시~, b 05시, c 09시.
     */
    private final InMemoryQueryEngine engine = new InMemoryQueryEngine(List.of(
            rec("2026-12-08T01:00:00Z", "10.0.0.1", 10L), rec("2026-12-08T02:00:00Z", "10.0.0.1", 20L),
            rec("2026-12-08T03:00:00Z", "10.0.0.1", 30L), rec("2026-12-08T04:00:00Z", "10.0.0.1", 40L),
            rec("2026-12-08T05:00:00Z", "10.0.0.2", 100L), rec("2026-12-08T05:30:00Z", "10.0.0.2", null),
            rec("2026-12-08T09:00:00Z", "10.0.0.3", null), rec("2026-12-08T09:30:00Z", "10.0.0.3", null)));
    private final QueryValidator validator = new QueryValidator(SchemaFieldRegistry.load(), QueryLimits.defaults());
    private final ExecutionContext ctx = new ExecutionContext(0, Set.of(), 1000, 0, 0, Duration.ofSeconds(5), "t");

    @Test
    @DisplayName("읽기·쓰기: having·percentile(p·approximate)이 왕복한다, 기본 이름 p<p>_<field>")
    void roundTrip() throws Exception {
        AggregationQuery query = query("{\"kind\":\"group_by\",\"fields\":[\"src_ip\"],\"metrics\":[{\"op\":"
                + "\"percentile\",\"field\":\"bytes\",\"p\":95,\"approximate\":false},{\"op\":\"count\"}],\"having\":["
                + "{\"key\":\"count\",\"op\":\"gte\",\"value\":{\"type\":\"int64\",\"value\":2}}],\"limit\":10}");
        assertEquals(query, IrReader.readAggregationQuery(Json.parse(IrWriter.write(query).toJson()), "/ir"));
        assertEquals("p95_bytes", ((dev.clipsplatform.data.query.ir.Aggregation.GroupBy) query.aggregation())
                .metrics().get(0).columnName());
    }

    @Test
    @DisplayName("모양 거절(400): p 범위 밖·정수 아님, p를 다른 지표에, having을 top_n에, 모르는 having op, 조건 5개")
    void shapeRejected() {
        for (String aggregation : List.of(
                "{\"kind\":\"group_by\",\"fields\":[\"src_ip\"],\"metrics\":[{\"op\":\"percentile\",\"field\":\"bytes\",\"p\":100}],\"limit\":1}",
                "{\"kind\":\"group_by\",\"fields\":[\"src_ip\"],\"metrics\":[{\"op\":\"percentile\",\"field\":\"bytes\"}],\"limit\":1}",
                "{\"kind\":\"group_by\",\"fields\":[\"src_ip\"],\"metrics\":[{\"op\":\"sum\",\"field\":\"bytes\",\"p\":5}],\"limit\":1}",
                "{\"kind\":\"top_n\",\"field\":\"src_ip\",\"limit\":1,\"having\":[{\"key\":\"count\",\"op\":\"gt\",\"value\":{\"type\":\"int64\",\"value\":1}}]}",
                "{\"kind\":\"group_by\",\"fields\":[\"src_ip\"],\"metrics\":[{\"op\":\"count\"}],\"limit\":1,\"having\":[{\"key\":\"count\",\"op\":\"in\",\"value\":{\"type\":\"int64\",\"value\":1}}]}",
                "{\"kind\":\"group_by\",\"fields\":[\"src_ip\"],\"metrics\":[{\"op\":\"count\"}],\"limit\":1,\"having\":["
                        + String.join(",", java.util.Collections.nCopies(5,
                        "{\"key\":\"count\",\"op\":\"gt\",\"value\":{\"type\":\"int64\",\"value\":1}}")) + "]}")) {
            IrException e = assertThrows(IrException.class, () -> query(aggregation));
            assertEquals(ProblemTypes.BAD_REQUEST, e.problemType(), aggregation);
        }
    }

    @Test
    @DisplayName("4.16·4.17: having 키가 차원·없는 이름이면 unknown-sort-key, 리터럴 타입이 틀리면·문자열 필드 percentile이면 field-type-mismatch")
    void irRules() throws Exception {
        assertProblem(ProblemTypes.UNKNOWN_SORT_KEY, "{\"kind\":\"group_by\",\"fields\":[\"src_ip\"],\"metrics\":["
                + "{\"op\":\"count\"}],\"having\":[{\"key\":\"src_ip\",\"op\":\"eq\",\"value\":{\"type\":\"int64\",\"value\":1}}],"
                + "\"limit\":10}", full());
        assertProblem(ProblemTypes.UNKNOWN_SORT_KEY, "{\"kind\":\"group_by\",\"fields\":[\"src_ip\"],\"metrics\":["
                + "{\"op\":\"count\"}],\"having\":[{\"key\":\"nope\",\"op\":\"eq\",\"value\":{\"type\":\"int64\",\"value\":1}}],"
                + "\"limit\":10}", full());
        assertProblem(ProblemTypes.FIELD_TYPE_MISMATCH, "{\"kind\":\"group_by\",\"fields\":[\"src_ip\"],\"metrics\":["
                + "{\"op\":\"count\"}],\"having\":[{\"key\":\"count\",\"op\":\"eq\",\"value\":{\"type\":\"string\",\"value\":\"1\"}}],"
                + "\"limit\":10}", full());
        assertProblem(ProblemTypes.FIELD_TYPE_MISMATCH, "{\"kind\":\"group_by\",\"fields\":[\"src_ip\"],\"metrics\":["
                + "{\"op\":\"min\",\"field\":\"event_time\",\"alias\":\"first\"}],\"having\":[{\"key\":\"first\",\"op\":\"gt\","
                + "\"value\":{\"type\":\"int64\",\"value\":1}}],\"limit\":10}", full());
        assertProblem(ProblemTypes.FIELD_TYPE_MISMATCH, "{\"kind\":\"group_by\",\"fields\":[\"src_ip\"],\"metrics\":["
                + "{\"op\":\"percentile\",\"field\":\"action\",\"p\":50}],\"limit\":10}", full());
        // 시각 지표에 timestamp 리터럴, 수 지표에 double 리터럴은 받는다.
        validator.validate(query("{\"kind\":\"group_by\",\"fields\":[\"src_ip\"],\"metrics\":[{\"op\":\"min\","
                + "\"field\":\"event_time\",\"alias\":\"first\"},{\"op\":\"avg\",\"field\":\"bytes\"}],\"having\":["
                + "{\"key\":\"first\",\"op\":\"gte\",\"value\":{\"type\":\"timestamp\",\"value\":\"2026-12-08T00:00:00Z\"}},"
                + "{\"key\":\"avg_bytes\",\"op\":\"gt\",\"value\":{\"type\":\"double\",\"value\":1.5}}],\"limit\":10}"),
                full(), 1000);
    }

    @Test
    @DisplayName("검사 순서(S13): IR 규칙이 엔진 능력보다 먼저 — percentile을 모르는 엔진이라도 문자열 필드면 field-type-mismatch, 수 필드면 422 능력")
    void irRulesComeBeforeCapabilities() {
        Capabilities noPercentile = withMetricOps(full(), Set.of("count", "distinct_count", "sum"));
        assertProblem(ProblemTypes.FIELD_TYPE_MISMATCH, "{\"kind\":\"group_by\",\"fields\":[\"src_ip\"],\"metrics\":["
                + "{\"op\":\"percentile\",\"field\":\"action\",\"p\":50}],\"limit\":10}", noPercentile);
        assertProblem(ProblemTypes.UNSUPPORTED_CAPABILITY, "{\"kind\":\"group_by\",\"fields\":[\"src_ip\"],\"metrics\":["
                + "{\"op\":\"percentile\",\"field\":\"bytes\",\"p\":50}],\"limit\":10}", noPercentile);
        // having 키 오류도 지표 능력보다 먼저다.
        assertProblem(ProblemTypes.UNKNOWN_SORT_KEY, "{\"kind\":\"group_by\",\"fields\":[\"src_ip\"],\"metrics\":["
                + "{\"op\":\"percentile\",\"field\":\"bytes\",\"p\":50}],\"having\":[{\"key\":\"src_ip\",\"op\":\"eq\","
                + "\"value\":{\"type\":\"int64\",\"value\":1}}],\"limit\":10}", noPercentile);
    }

    @Test
    @DisplayName("§3.6: having은 지표 뒤·limit 앞(limit은 조건에 맞는 그룹 중 상위), null 지표는 ne도 거짓")
    void havingSemantics() throws Exception {
        // 건수 내림차순 limit 1 — having이 없으면 a(4건)다. count ≤ 2 조건 뒤의 상위는 b·c 가운데 하나.
        assertEquals(List.of(List.of("10.0.0.2", 2L)), rows("{\"kind\":\"group_by\",\"fields\":[\"src_ip\"],"
                + "\"metrics\":[{\"op\":\"count\"}],\"having\":[{\"key\":\"count\",\"op\":\"lte\",\"value\":{\"type\":\"int64\","
                + "\"value\":2}}],\"limit\":1}"));
        // c는 bytes 값이 없어 avg가 null — ne도 거짓이라 빠진다.
        assertEquals(List.of(List.of("10.0.0.1", 25.0), List.of("10.0.0.2", 100.0)), rows("{\"kind\":\"group_by\","
                + "\"fields\":[\"src_ip\"],\"metrics\":[{\"op\":\"avg\",\"field\":\"bytes\"}],\"having\":[{\"key\":"
                + "\"avg_bytes\",\"op\":\"ne\",\"value\":{\"type\":\"double\",\"value\":-1.0}}],\"sort\":[{\"key\":\"src_ip\","
                + "\"order\":\"asc\"}],\"limit\":10}"));
        // 시각 지표: 처음 본 시각이 05시 이후인 출발지.
        assertEquals(List.of(List.of("10.0.0.2", "2026-12-08T05:00:00Z"), List.of("10.0.0.3", "2026-12-08T09:00:00Z")),
                rows("{\"kind\":\"group_by\",\"fields\":[\"src_ip\"],\"metrics\":[{\"op\":\"min\",\"field\":\"event_time\","
                        + "\"alias\":\"first\"}],\"having\":[{\"key\":\"first\",\"op\":\"gte\",\"value\":{\"type\":\"timestamp\","
                        + "\"value\":\"2026-12-08T05:00:00Z\"}}],\"sort\":[{\"key\":\"first\",\"order\":\"asc\"}],\"limit\":10}"));
    }

    @Test
    @DisplayName("§3.5: 선형 보간(Hyndman–Fan 7), 값 하나면 그 값, 입력 없으면 null, 결과는 double, 근사도 정확으로 답한다")
    void percentileSemantics() throws Exception {
        List<List<Object>> rows = rows("{\"kind\":\"group_by\",\"fields\":[\"src_ip\"],\"metrics\":[{\"op\":\"percentile\","
                + "\"field\":\"bytes\",\"p\":50},{\"op\":\"percentile\",\"field\":\"bytes\",\"p\":95,\"approximate\":false},"
                + "{\"op\":\"percentile\",\"field\":\"bytes\",\"p\":1,\"approximate\":false}],\"sort\":[{\"key\":\"src_ip\","
                + "\"order\":\"asc\"}],\"limit\":10}");
        // a = 10·20·30·40: p50 h = 1.5 → 25, p95 h = 2.85 → 38.5, p1 h = 0.03 → 10.3.
        assertEquals(List.of("10.0.0.1", 25.0, 38.5, 10.3), rows.get(0));
        assertEquals(List.of("10.0.0.2", 100.0, 100.0, 100.0), rows.get(1));
        assertEquals(Arrays.asList("10.0.0.3", null, null, null), rows.get(2));
        assertEquals(10.3, MemoryPercentile.exact(List.of(40.0, 10.0, 30.0, 20.0), 1), 1e-12);
    }

    @Test
    @DisplayName("근사 계약 검사(엔진 대조용, S14): 순위 오차 max(1%, 1/n) 안이면 같다")
    void rankErrorCheck() {
        List<Double> values = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            values.add(i * 1000.0);
        }
        // 표본 30개: p50 정확 14500. 표본 값 14000·15000(t-digest가 낼 수 있는 값)은 받고, 13000은 받지 않는다.
        assertEquals(true, MemoryPercentile.withinRankError(values, 50, 14000.0));
        assertEquals(true, MemoryPercentile.withinRankError(values, 50, 15000.0));
        assertEquals(false, MemoryPercentile.withinRankError(values, 50, 13000.0));
        // 값이 많으면 1%가 창이다: 1,000개(0~999)의 p50 = 499.5, 창 [489.51, 509.49].
        List<Double> many = new ArrayList<>();
        for (int i = 0; i < 1000; i++) {
            many.add((double) i);
        }
        assertEquals(true, MemoryPercentile.withinRankError(many, 50, 509.0));
        assertEquals(false, MemoryPercentile.withinRankError(many, 50, 511.0));
    }

    // ------------------------------------------------------------------ 도우미

    private List<List<Object>> rows(String aggregation) throws Exception {
        AggregationQuery query = query(aggregation);
        validator.validate(query, full(), 1000);
        List<List<Object>> out = new ArrayList<>();
        for (List<Object> row : engine.aggregate(query, ctx).rows()) {
            out.add(new ArrayList<>(row));
        }
        return out;
    }

    private void assertProblem(String expected, String aggregation, Capabilities capabilities) {
        IrException e = assertThrows(IrException.class, () -> validator.validate(query(aggregation), capabilities, 1000));
        assertEquals(expected, e.problemType(), aggregation);
    }

    private Capabilities full() {
        return engine.capabilities();
    }

    private static Capabilities withMetricOps(Capabilities base, Set<String> metricOps) {
        return new Capabilities(base.filterOps(), base.aggregationKinds(), new HashSet<>(metricOps), base.intervals(),
                base.maxGroupByFields(), base.maxSortKeys(), base.exactDistinctCount(), base.caseSensitiveMatch(),
                base.reportsScannedRows(), base.hasRollups(), base.storesRaw(), base.cursorPaging(), Map.of(),
                base.sources());
    }

    private static AggregationQuery query(String aggregation) throws IrException {
        try {
            return IrReader.readAggregationQuery(Json.parse("{\"version\":\"v0\"," + RANGE + ",\"aggregation\":"
                    + aggregation + "}"), "/ir");
        } catch (JsonParseException e) {
            throw new IllegalArgumentException(aggregation, e);
        }
    }

    private static MemoryRecord rec(String time, String src, Long bytes) {
        MemoryRecord.Builder b = MemoryRecord.builder(0, 1, Instant.parse(time)).string("category", "traffic")
                .ip("src_ip", src).string("action", "allow");
        if (bytes != null) {
            b.put("bytes", MemoryValue.ofInt64(bytes));
        }
        return b.build();
    }
}
