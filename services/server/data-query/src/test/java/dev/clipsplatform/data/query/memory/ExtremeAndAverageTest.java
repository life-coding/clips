package dev.clipsplatform.data.query.memory;

// S7 지표 min·max·avg의 기준 구현(H14). 규칙: spec/ir/README.md §3.2 3.20~3.28, §4 4.11, §5 기본 이름.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.AggregationOutcome;
import dev.clipsplatform.data.query.ExecutionContext;
import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.QueryLimits;
import dev.clipsplatform.data.query.QueryValidator;
import dev.clipsplatform.data.query.ResultColumn;
import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.IrException;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.json.Json;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ExtremeAndAverageTest {

    private static final int TENANT = 0;
    private static final String RANGE =
            "\"time_range\":{\"from\":\"2026-12-08T00:00:00Z\",\"to\":\"2026-12-09T00:00:00Z\"}";

    /**
     * ddos 공격 두 개(a-1: rate 100·300·값 없음, a-2: rate 없음)와 metrics 레코드(cpu_usage 10.0·NaN·20.0)와 traffic
     * 한 건(bytes가 int64 끝 근처 — 정수 합 넘침 검사).
     */
    private final InMemoryQueryEngine engine = new InMemoryQueryEngine(List.of(
            ddos("2026-12-08T01:00:00Z", "a-1", 100L),
            ddos("2026-12-08T01:05:00Z", "a-1", 300L),
            ddos("2026-12-08T01:10:00Z", "a-1", null),
            ddos("2026-12-08T02:00:00Z", "a-2", null),
            metrics("2026-12-08T03:00:00Z", 10.0),
            metrics("2026-12-08T03:00:30Z", Double.NaN),
            metrics("2026-12-08T03:01:00Z", 20.0),
            traffic("2026-12-08T04:00:00Z", Long.MAX_VALUE),
            traffic("2026-12-08T04:00:01Z", Long.MAX_VALUE)));

    private final QueryValidator validator = new QueryValidator(SchemaFieldRegistry.load(), QueryLimits.defaults());

    @Test
    @DisplayName("공격별 처음·마지막 시각과 최고 속도 — 시각은 RFC 3339, 값이 없는 그룹은 null (3.22·3.23·3.28)")
    void attackTimeline() throws Exception {
        AggregationOutcome outcome = run("{\"kind\":\"group_by\",\"fields\":[\"attack_id\"],\"metrics\":["
                + "{\"op\":\"min\",\"field\":\"event_time\",\"alias\":\"started_at\"},"
                + "{\"op\":\"max\",\"field\":\"event_time\",\"alias\":\"last_seen\"},"
                + "{\"op\":\"max\",\"field\":\"rate\"},{\"op\":\"min\",\"field\":\"rate\"},{\"op\":\"avg\",\"field\":\"rate\"}],"
                + "\"sort\":[{\"key\":\"attack_id\",\"order\":\"asc\"}],\"limit\":10}",
                "{\"op\":\"eq\",\"field\":\"category\",\"value\":{\"type\":\"string\",\"value\":\"ddos\"}}");
        assertEquals(List.of("attack_id:STRING", "started_at:TIMESTAMP", "last_seen:TIMESTAMP", "max_rate:INT64",
                "min_rate:INT64", "avg_rate:DOUBLE"), columns(outcome));
        List<List<Object>> rows = outcome.rows();
        assertEquals(2, rows.size());
        assertEquals(List.of("a-1", "2026-12-08T01:00:00Z", "2026-12-08T01:10:00Z", 300L, 100L, 200.0), rows.get(0));
        // a-2에는 rate가 하나도 없다: 0이 아니라 null이다. avg = 값 있는 레코드만으로(3.21) — a-1은 (100+300)/2.
        List<Object> a2 = rows.get(1);
        assertEquals("a-2", a2.get(0));
        assertEquals("2026-12-08T02:00:00Z", a2.get(1));
        assertNull(a2.get(3));
        assertNull(a2.get(4));
        assertNull(a2.get(5));
    }

    @Test
    @DisplayName("지표로 정렬하면 null인 행은 asc·desc 모두 맨 뒤다 (3.26)")
    void nullsSortLast() throws Exception {
        for (String order : List.of("asc", "desc")) {
            AggregationOutcome outcome = run("{\"kind\":\"group_by\",\"fields\":[\"attack_id\"],\"metrics\":["
                    + "{\"op\":\"max\",\"field\":\"rate\"}],\"sort\":[{\"key\":\"max_rate\",\"order\":\"" + order
                    + "\"}],\"limit\":10}", "{\"op\":\"exists\",\"field\":\"attack_id\"}");
            assertEquals("a-1", outcome.rows().get(0).get(0), order);
            assertNull(outcome.rows().get(1).get(1), order);
        }
        // top_n limit 1이면 값 있는 그룹이 남는다.
        AggregationOutcome top = run("{\"kind\":\"top_n\",\"field\":\"attack_id\",\"metric\":{\"op\":\"avg\","
                + "\"field\":\"rate\"},\"order\":\"asc\",\"limit\":1}", "{\"op\":\"exists\",\"field\":\"attack_id\"}");
        assertEquals(List.of(List.of("a-1", 200.0)), top.rows());
    }

    @Test
    @DisplayName("double의 NaN은 없는 값이다 — 평균·최대에 끼지 않는다 (3.24)")
    void nanIsMissing() throws Exception {
        AggregationOutcome outcome = run("{\"kind\":\"time_series\",\"interval\":\"1h\",\"metrics\":["
                + "{\"op\":\"avg\",\"field\":\"cpu_usage\"},{\"op\":\"max\",\"field\":\"cpu_usage\"},"
                + "{\"op\":\"min\",\"field\":\"cpu_usage\"}]}",
                "{\"op\":\"eq\",\"field\":\"category\",\"value\":{\"type\":\"string\",\"value\":\"metrics\"}}");
        assertEquals(List.of("bucket_start:TIMESTAMP", "avg_cpu_usage:DOUBLE", "max_cpu_usage:DOUBLE",
                "min_cpu_usage:DOUBLE"), columns(outcome));
        assertEquals(List.of(List.of("2026-12-08T03:00:00Z", 15.0, 20.0, 10.0)), outcome.rows());
    }

    @Test
    @DisplayName("정수 avg는 double이고, 합이 int64를 넘어도 부호가 뒤집히지 않는다 (3.23·3.25)")
    void integerAverageDoesNotOverflow() throws Exception {
        AggregationOutcome outcome = run("{\"kind\":\"group_by\",\"fields\":[\"category\"],\"metrics\":["
                + "{\"op\":\"avg\",\"field\":\"bytes\"}],\"limit\":10}",
                "{\"op\":\"eq\",\"field\":\"category\",\"value\":{\"type\":\"string\",\"value\":\"traffic\"}}");
        assertEquals((double) Long.MAX_VALUE, (Double) outcome.rows().get(0).get(1), 1.0);
    }

    @Test
    @DisplayName("한 그룹의 sum 두 개는 서로 섞이지 않는다 (지표 칸마다 상태)")
    void sumsStaySeparate() throws Exception {
        AggregationOutcome outcome = run("{\"kind\":\"group_by\",\"fields\":[\"attack_id\"],\"metrics\":["
                + "{\"op\":\"sum\",\"field\":\"rate\"},{\"op\":\"sum\",\"field\":\"pkts\"}],"
                + "\"sort\":[{\"key\":\"attack_id\",\"order\":\"asc\"}],\"limit\":10}",
                "{\"op\":\"exists\",\"field\":\"attack_id\"}");
        assertEquals(List.of("a-1", 400L, 3L), outcome.rows().get(0));
    }

    @Test
    @DisplayName("필드 타입 검사: min·max는 수·시각, avg는 수만. 문자열·IP·bool·시각 avg는 field-type-mismatch (4.11)")
    void fieldTypeChecks() throws Exception {
        for (String metric : List.of("{\"op\":\"min\",\"field\":\"action\"}", "{\"op\":\"max\",\"field\":\"src_ip\"}",
                "{\"op\":\"max\",\"field\":\"summary\"}", "{\"op\":\"avg\",\"field\":\"event_time\"}",
                "{\"op\":\"avg\",\"field\":\"src_country\"}")) {
            AggregationQuery query = query("{\"kind\":\"group_by\",\"fields\":[\"category\"],\"metrics\":[" + metric
                    + "],\"limit\":10}", null);
            IrException e = assertThrows(IrException.class,
                    () -> validator.validate(query, engine.capabilities(), 1000), metric);
            assertEquals(ProblemTypes.FIELD_TYPE_MISMATCH, e.problemType(), metric);
        }
        for (String metric : List.of("{\"op\":\"min\",\"field\":\"event_time\"}", "{\"op\":\"max\",\"field\":\"severity\"}",
                "{\"op\":\"avg\",\"field\":\"cpu_usage\"}", "{\"op\":\"avg\",\"field\":\"bytes\"}")) {
            validator.validate(query("{\"kind\":\"group_by\",\"fields\":[\"category\"],\"metrics\":[" + metric
                    + "],\"limit\":10}", null), engine.capabilities(), 1000);
        }
    }

    @Test
    @DisplayName("기본 컬럼 이름은 <op>_<field>, approximate는 받지 않는다 (§5, 3.25)")
    void defaultNamesAndNoApproximate() throws Exception {
        AggregationOutcome outcome = run("{\"kind\":\"top_n\",\"field\":\"attack_id\",\"metric\":{\"op\":\"min\","
                + "\"field\":\"rate\"},\"limit\":5}", null);
        assertEquals("min_rate", outcome.columns().get(1).name());
        IrException e = assertThrows(IrException.class, () -> query("{\"kind\":\"top_n\",\"field\":\"attack_id\","
                + "\"metric\":{\"op\":\"max\",\"field\":\"rate\",\"approximate\":true},\"limit\":5}", null));
        assertEquals(ProblemTypes.BAD_REQUEST, e.problemType());
    }

    @Test
    @DisplayName("엔진이 min·max·avg를 알리지 않으면 unsupported-capability (4.10)")
    void unsupportedEngineRejects() throws Exception {
        var base = engine.capabilities();
        var without = new dev.clipsplatform.data.query.Capabilities(base.filterOps(), base.aggregationKinds(),
                Set.of("count", "distinct_count", "sum"), base.intervals(), base.maxGroupByFields(), base.maxSortKeys(),
                base.exactDistinctCount(), base.caseSensitiveMatch(), base.reportsScannedRows(), base.hasRollups(),
                base.storesRaw(), base.cursorPaging());
        AggregationQuery query = query("{\"kind\":\"top_n\",\"field\":\"attack_id\",\"metric\":{\"op\":\"avg\","
                + "\"field\":\"rate\"},\"limit\":5}", null);
        IrException e = assertThrows(IrException.class, () -> validator.validate(query, without, 1000));
        assertEquals(ProblemTypes.UNSUPPORTED_CAPABILITY, e.problemType());
        assertTrue(engine.capabilities().metricOps().containsAll(Set.of("min", "max", "avg")));
    }

    // ------------------------------------------------------------------ 도우미

    private AggregationOutcome run(String aggregation, String filter) throws QueryException {
        AggregationQuery query = query(aggregation, filter);
        validator.validate(query, engine.capabilities(), 1000);
        return engine.aggregate(query, new ExecutionContext(TENANT, Set.of(), 1000, 0, 0, Duration.ofSeconds(5), "t"));
    }

    private static AggregationQuery query(String aggregation, String filter) throws IrException {
        String json = "{\"version\":\"v0\"," + RANGE + (filter == null ? "" : ",\"filter\":" + filter)
                + ",\"aggregation\":" + aggregation + "}";
        try {
            return IrReader.readAggregationQuery(Json.parse(json), "/ir");
        } catch (dev.clipsplatform.data.query.json.JsonParseException e) {
            throw new IllegalArgumentException(json, e);
        }
    }

    private static List<String> columns(AggregationOutcome outcome) {
        List<String> out = new ArrayList<>();
        for (ResultColumn column : outcome.columns()) {
            out.add(column.name() + ":" + column.type());
        }
        return out;
    }

    private static MemoryRecord ddos(String time, String attack, Long rate) {
        Map<String, MemoryValue> fields = base(time, "ddos");
        fields.put("attack_id", MemoryValue.ofString(attack));
        fields.put("pkts", MemoryValue.ofInt64(1));
        if (rate != null) {
            fields.put("rate", MemoryValue.ofInt64(rate));
        }
        return record(fields);
    }

    private static MemoryRecord metrics(String time, double cpu) {
        Map<String, MemoryValue> fields = base(time, "metrics");
        fields.put("cpu_usage", MemoryValue.ofDouble(cpu));
        return record(fields);
    }

    private static MemoryRecord traffic(String time, long bytes) {
        Map<String, MemoryValue> fields = base(time, "traffic");
        fields.put("bytes", MemoryValue.ofInt64(bytes));
        return record(fields);
    }

    private static Map<String, MemoryValue> base(String time, String category) {
        Map<String, MemoryValue> fields = new LinkedHashMap<>();
        fields.put("event_time", MemoryValue.ofTimestamp(Instant.parse(time)));
        fields.put("recv_time", MemoryValue.ofTimestamp(Instant.parse(time)));
        fields.put("category", MemoryValue.ofString(category));
        return fields;
    }

    private static MemoryRecord record(Map<String, MemoryValue> fields) {
        return new MemoryRecord(TENANT, 1, fields, Optional.empty());
    }
}
