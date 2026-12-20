package dev.clipsplatform.data.store.clickhouse.it;

// 근사 백분위(spec/ir/README.md §3.5 3.33)가 든 집계를 기준 구현과 대조한다. 근사 칸은 같은 값이 아니라 "순위 오차 ≤ 1%" —
// 정확 계산의 [p − 1, p + 1] 백분위 사이 — 이면 같다고 본다. 그 경계는 기준 구현으로 p∓1 정확 백분위를 따로 계산해 얻는다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.AggregationOutcome;
import dev.clipsplatform.data.query.ExecutionContext;
import dev.clipsplatform.data.query.QueryEngine;
import dev.clipsplatform.data.query.ResultColumn;
import dev.clipsplatform.data.query.ResultFieldCursor;
import dev.clipsplatform.data.query.SearchOutcome;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.memory.MemoryPercentile;
import dev.clipsplatform.data.query.ir.Aggregation;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.Metric;
import dev.clipsplatform.data.query.ir.MetricOp;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

final class PercentileParity {

    /** 기준 구현 검색 한 쪽의 행 수. */
    private static final int PAGE = 50_000;

    private PercentileParity() {
    }

    /** 근사를 허용한 percentile 지표가 있는 group_by 질의인가. */
    static boolean applies(AggregationQuery query) {
        return query.aggregation() instanceof Aggregation.GroupBy groupBy
                && groupBy.metrics().stream().anyMatch(PercentileParity::approximate);
    }

    /**
     * 1. 근사 percentile을 정확으로 바꾼 질의는 두 엔진이 같은 표다(정확 경로 대조).
     * 2. 원래 질의의 저장소 엔진 표는 기준 구현(정확)과 같은 그룹·같은 다른 칸이고, 근사 칸은 순위 오차 max(1%, 1/n)(spec 3.33, S14 — MemoryPercentile.withinRankError) 안이다.
     *
     * @return 대조한 근사 칸 수(시험이 대조가 비지 않았음을 확인한다)
     */
    static int assertWithinRankError(QueryEngine reference, QueryEngine engine, AggregationQuery query,
            ExecutionContext ctx) throws Exception {
        Aggregation.GroupBy groupBy = (Aggregation.GroupBy) query.aggregation();
        AggregationQuery exact = with(query, new Aggregation.GroupBy(groupBy.fields(),
                map(groupBy.metrics(), PercentileParity::exactly), groupBy.sort(), groupBy.limit(), groupBy.having()));
        AggregationOutcome expected = reference.aggregate(exact, ctx);
        assertEquals(columns(expected.columns()), columns(engine.aggregate(exact, ctx).columns()), "정확 백분위 칸");
        assertEquals(expected.rows(), engine.aggregate(exact, ctx).rows(), "정확 백분위(quantileExactInclusive = 3.32)");

        AggregationOutcome actual = engine.aggregate(query, ctx);
        assertEquals(columns(expected.columns()), columns(actual.columns()));
        int dims = groupBy.fields().size();
        Map<List<Object>, List<Object>> byGroup = new HashMap<>();
        for (List<Object> row : expected.rows()) {
            byGroup.put(new ArrayList<>(row.subList(0, dims)), row);
        }
        assertEquals(byGroup.keySet().size(), actual.rows().size(), "같은 그룹 수");
        int checked = 0;
        for (List<Object> row : actual.rows()) {
            List<Object> group = new ArrayList<>(row.subList(0, dims));
            List<Object> referenceRow = byGroup.get(group);
            assertTrue(referenceRow != null, "기준 구현에 없는 그룹: " + group);
            for (int m = 0; m < groupBy.metrics().size(); m++) {
                Metric metric = groupBy.metrics().get(m);
                Object value = row.get(dims + m);
                if (!approximate(metric)) {
                    assertEquals(referenceRow.get(dims + m), value, metric.columnName() + " " + group);
                    continue;
                }
                List<Double> values = valuesByGroup(reference, query, groupBy.fields(), metric.field().orElseThrow(),
                        ctx).getOrDefault(group, List.of());
                if (values.isEmpty()) {
                    assertEquals(null, value, metric.columnName() + " " + group + ": 입력이 없으면 null(3.31)");
                    continue;
                }
                double got = ((Number) value).doubleValue();
                assertTrue(MemoryPercentile.withinRankError(values, metric.percentile().getAsInt(), got),
                        metric.columnName() + " " + group + ": " + got + " — 순위 오차 max(1%, 1/n) 밖, 3.33");
                checked++;
            }
        }
        return checked;
    }

    /** 기준 구현 검색으로 그룹(차원 값)마다 필드 값을 모은다. 차원은 집계 표와 같은 글자(문자열·IP 텍스트·정수)로. */
    private static Map<List<Object>, List<Double>> valuesByGroup(QueryEngine reference, AggregationQuery query,
            List<String> dims, String field, ExecutionContext ctx) throws Exception {
        List<String> projection = new ArrayList<>(dims);
        projection.add(field);
        Map<List<Object>, List<Double>> out = new HashMap<>();
        Optional<String> cursor = Optional.empty();
        do {
            SearchQuery page = new SearchQuery(Optional.empty(), query.timeRange(), query.filter(), List.of(), cursor,
                    Optional.of(PAGE), projection, query.source());
            SearchOutcome outcome = reference.search(page, ctx, row -> {
                Map<String, Object> fields = new HashMap<>();
                ResultFieldCursor values = row.fields();
                while (values.next()) {
                    fields.put(values.name(), switch (values.type()) {
                        case STRING, COUNTRY -> values.stringValue().toString();
                        case IP -> TestRecords.ipText(values.ipValue());
                        case INT32, INT64 -> values.longValue();
                        case DOUBLE -> values.doubleValue();
                        default -> values.type().toString();
                    });
                }
                Object value = fields.get(field);
                if (value instanceof Number number && !Double.isNaN(number.doubleValue())) {
                    List<Object> group = new ArrayList<>();
                    dims.forEach(dim -> group.add(fields.get(dim)));
                    out.computeIfAbsent(group, g -> new ArrayList<>()).add(number.doubleValue());
                }
                return true;
            });
            cursor = outcome.nextCursor();
        } while (cursor.isPresent());
        return out;
    }

    private static boolean approximate(Metric metric) {
        return metric.op() == MetricOp.PERCENTILE && metric.approximateAllowed();
    }

    private static Metric exactly(Metric metric) {
        return approximate(metric) ? Metric.percentile(metric.field().orElseThrow(), metric.percentile().getAsInt(),
                metric.alias(), Optional.of(false)) : metric;
    }

    private static List<Metric> map(List<Metric> metrics, java.util.function.UnaryOperator<Metric> f) {
        List<Metric> out = new ArrayList<>();
        metrics.forEach(m -> out.add(f.apply(m)));
        return out;
    }

    private static AggregationQuery with(AggregationQuery query, Aggregation aggregation) {
        return new AggregationQuery(query.comment(), query.timeRange(), query.filter(), aggregation, query.source());
    }

    private static List<String> columns(List<ResultColumn> columns) {
        List<String> out = new ArrayList<>();
        for (ResultColumn c : columns) {
            out.add(c.name() + ":" + c.role() + ":" + c.type());
        }
        return out;
    }
}
