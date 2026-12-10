package dev.clipsplatform.data.lucene;

// 집계 표 만들기. 뜻(행 모양, 컬럼 이름·타입, 정렬, 값이 없는 차원의 null, 빈 버킷 생략, 시계열 상위 계열)은
// 기준 구현 InMemoryQueryEngine과 **같아야 한다**(query-engine.md §6.1). 그래서 표 조립 규칙을 그쪽과 같은 모양으로
// 옮겼다. 다른 점은 값의 출처뿐이다: 레코드 목록 대신 Lucene doc values에서 문서마다 읽는다.
//
// 문자열 차원·고유값은 비교 키로 묶는다(spec/ir §3.16~3.18, S4·G2): 원래 값(s.·c. doc values)을 읽어 키
// (StringEquality.key)로 접은 뒤 묶고, 대표값은 정규화 값의 코드 포인트 최소다. 표(top_n·group_by)는 행마다,
// time_series는 계열마다 대표값을 정한다(spec/ir §3.1). 키는 원래 값의 함수라 사후에 접어도 정확하다.

import dev.clipsplatform.data.query.ColumnRole;
import dev.clipsplatform.data.query.FieldValueType;
import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.ResultColumn;
import dev.clipsplatform.data.query.engine.remote.RemoteWire;
import dev.clipsplatform.data.query.fields.StringEquality;
import dev.clipsplatform.data.query.ir.AggSortKey;
import dev.clipsplatform.data.query.ir.Aggregation;
import dev.clipsplatform.data.query.ir.IrSchema;
import dev.clipsplatform.data.query.ir.Metric;
import dev.clipsplatform.data.query.ir.MetricOp;
import dev.clipsplatform.data.query.ir.SortOrder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 집계 하나의 누적기. 스레드 안전하지 않다(검색 한 번에 하나, 순차 수집).
 *
 * <p>메모리: 그룹·고유값 수의 합을 세어 {@code maxEntries}를 넘으면 {@code limit-exceeded}({@code max_bytes})로
 * 거절한다. 백분위 입력 값은 {@value #PERCENTILE_VALUES_PER_ENTRY}개를 항목 하나로 센다(값 하나 8바이트, 항목 하나
 * {@link LuceneEngine#BYTES_PER_AGG_ENTRY}바이트). 부분 결과를 돌려주지 않는다(§3.5와 같은 이유).
 */
final class Aggregator {

    /** 백분위 입력 값 몇 개를 메모리 항목 하나로 셀지: 항목 크기 ÷ double 크기. */
    static final int PERCENTILE_VALUES_PER_ENTRY = (int) (LuceneEngine.BYTES_PER_AGG_ENTRY / Double.BYTES);

    /** 문서 하나의 값. 집계에 필요한 이름만 읽는다. */
    interface Doc {

        /** 필드의 집계 표기 스칼라(MemoryValue.scalar와 같은 표기). 값이 없으면 null. */
        Object scalar(String field);

        /** 질의 시간 축의 값(마이크로초). */
        long timeMicros();

        /** Journal offset. 같은 순위의 시계열 계열을 기준 구현처럼 "먼저 나온 순"으로 두는 데 쓴다. */
        long offset();
    }

    /** 집계 표. */
    record Table(List<ResultColumn> columns, List<List<Object>> rows) {
    }

    private final Aggregation aggregation;
    private final FieldCatalog catalog;
    private final long maxEntries;
    private final Set<String> fields = new LinkedHashSet<>();
    /** 문자열·국가 필드의 규칙과 저장 타입. 여기 있는 필드의 값만 비교 키로 접는다. */
    private final Map<String, StringEquality> textRules = new HashMap<>();
    private final Map<String, FieldValueType> textTypes = new HashMap<>();
    /** 맞은 문서 중 값이 있었던 필드. 기준 구현의 "관측된 타입" 규칙(dimensionColumn·metricColumn)에 쓴다. */
    private final Set<String> observed = new HashSet<>();

    private long matched;
    private long entries;
    private final Set<Object> distinct = new HashSet<>();
    private final Map<List<Object>, Accumulator> groups = new HashMap<>();
    private final Map<List<Object>, Accumulator> seriesTotals = new HashMap<>();

    /**
     * @param maxEntries 그룹·고유값 수의 합 상한
     * @throws QueryException {@code unsupported-capability}: 집계 대상이 목록 필드이거나 이름의 타입이 여러 개다
     */
    Aggregator(Aggregation aggregation, FieldCatalog catalog, long maxEntries) throws QueryException {
        this.aggregation = aggregation;
        this.catalog = catalog;
        this.maxEntries = maxEntries;
        switch (aggregation) {
            case Aggregation.Count ignored -> {
                // 필드가 없다.
            }
            case Aggregation.DistinctCount distinctCount -> fields.add(distinctCount.field());
            case Aggregation.TopN topN -> {
                fields.add(topN.field());
                metricFields(List.of(topN.effectiveMetric()));
            }
            case Aggregation.TimeSeries timeSeries -> {
                fields.addAll(timeSeries.groupBy());
                metricFields(timeSeries.metrics());
            }
            case Aggregation.GroupBy groupBy -> {
                fields.addAll(groupBy.fields());
                metricFields(groupBy.metrics());
            }
        }
        for (String field : fields) {
            FieldValueType type = scalarType(catalog, field);
            if (type == FieldValueType.STRING_LIST || type == FieldValueType.INT64_LIST) {
                // IR 4.15(S13): 목록 칸을 차원·지표로 쓰는 것은 엔진 능력이 아니라 IR 규칙 위반이다 — 어느 엔진이든 같은 오류.
                throw new QueryException(ProblemTypes.FIELD_TYPE_MISMATCH,
                        "목록 필드는 필터와 검색 fields에만 쓴다 — 집계할 수 없다: " + field);
            }
            if (type == FieldValueType.STRING || type == FieldValueType.COUNTRY) {
                textRules.put(field, catalog.equality(field));
                textTypes.put(field, type);
            }
        }
    }

    /**
     * 정렬·집계에 쓸 이름의 타입(FieldCatalog.primaryType). 정해지지 않으면 값의 순서·표기가 하나가 아니므로 미지원이다.
     */
    static FieldValueType scalarType(FieldCatalog catalog, String field) throws QueryException {
        return catalog.primaryType(field).orElseThrow(() -> new QueryException(
                ProblemTypes.UNSUPPORTED_CAPABILITY, "타입이 하나로 정해지지 않은 필드는 정렬·집계하지 않는다: " + field));
    }

    private void metricFields(List<Metric> metrics) {
        for (Metric metric : metrics) {
            metric.field().ifPresent(fields::add);
        }
    }

    /** 문서마다 읽어야 하는 필드. */
    Set<String> fields() {
        return Collections.unmodifiableSet(fields);
    }

    /** 문서 하나를 더한다. */
    void add(Doc doc) throws LimitExceededException {
        matched++;
        for (String field : fields) {
            if (doc.scalar(field) != null) {
                observed.add(field);
            }
        }
        switch (aggregation) {
            case Aggregation.Count ignored -> {
                // 건수만 센다.
            }
            case Aggregation.DistinctCount distinctCount -> {
                Object value = doc.scalar(distinctCount.field());
                if (value != null && distinct.add(keyOf(distinctCount.field(), value))) {
                    grow();
                }
            }
            case Aggregation.TopN topN -> {
                group(groups, List.of(), List.of(topN.field()), doc).add(doc, topN.effectiveMetric());
            }
            case Aggregation.TimeSeries timeSeries -> {
                long width = timeSeries.interval().micros();
                // 버킷 경계는 UTC 기준으로 interval에 맞춰 내림한다 (§3.8).
                long bucket = Math.floorDiv(doc.timeMicros(), width) * width;
                group(groups, List.of(bucket), timeSeries.groupBy(), doc).addAll(doc, timeSeries.metrics());
                group(seriesTotals, List.of(), timeSeries.groupBy(), doc).add(doc, timeSeries.metrics().get(0));
            }
            case Aggregation.GroupBy groupBy -> group(groups, List.of(), groupBy.fields(), doc)
                    .addAll(doc, groupBy.metrics());
        }
    }

    /**
     * 문서가 속한 그룹을 찾거나 만들고 대표값을 갱신한다(기준 구현 InMemoryQueryEngine.group과 같은 규칙).
     *
     * @param prefix 차원 앞의 키(시계열의 버킷). 대표값 앞자리에도 그대로 들어간다
     */
    private Accumulator group(Map<List<Object>, Accumulator> map, List<Object> prefix, List<String> dimensions,
            Doc doc) throws LimitExceededException {
        List<Object> key = new ArrayList<>(prefix.size() + dimensions.size());
        Object[] candidate = new Object[prefix.size() + dimensions.size()];
        for (int i = 0; i < prefix.size(); i++) {
            key.add(prefix.get(i));
            candidate[i] = prefix.get(i);
        }
        for (int i = 0; i < dimensions.size(); i++) {
            String dimension = dimensions.get(i);
            // 값이 없는 차원은 null 칸이다. 응답 스키마가 null을 허용한다.
            Object value = doc.scalar(dimension);
            key.add(value == null ? null : keyOf(dimension, value));
            candidate[prefix.size() + i] = value == null ? null : representativeOf(dimension, value);
        }
        List<Object> frozen = Collections.unmodifiableList(key);
        Accumulator accumulator = map.get(frozen);
        if (accumulator == null) {
            grow();
            accumulator = new Accumulator(doc.offset(), this, candidate);
            map.put(frozen, accumulator);
        } else {
            accumulator.offer(candidate);
        }
        return accumulator;
    }

    /** 묶음 키. 문자열·국가는 비교 키(감싸서 다른 타입의 텍스트 값과 섞이지 않게), 그 밖은 값 그대로. */
    private Object keyOf(String field, Object value) {
        StringEquality rule = textRules.get(field);
        if (rule != null && value instanceof String text) {
            return new TextKey(rule.key(textTypes.get(field), text));
        }
        return value;
    }

    /** 대표값 후보. 문자열·국가는 정규화만 적용한 원래 철자. */
    private Object representativeOf(String field, Object value) {
        StringEquality rule = textRules.get(field);
        if (rule != null && value instanceof String text) {
            return rule.normalized(textTypes.get(field), text);
        }
        return value;
    }

    /** 문자열 계열의 묶음 키. */
    private record TextKey(String key) {
    }

    void grow() throws LimitExceededException {
        entries++;
        if (entries > maxEntries) {
            throw new LimitExceededException(RemoteWire.LIMIT_MAX_BYTES,
                    "집계 그룹·고유값 수가 메모리 상한에서 정한 " + maxEntries + "개를 넘었다");
        }
    }

    /** 표를 만든다. */
    Table table() {
        return switch (aggregation) {
            case Aggregation.Count ignored -> new Table(
                    List.of(new ResultColumn("count", ColumnRole.METRIC, FieldValueType.INT64, false)),
                    List.of(row(List.of(matched))));
            case Aggregation.DistinctCount distinctCount -> new Table(
                    // 정확히 센다(HashSet). 근사로 바꿔 실행하지 않는다(§5.3).
                    List.of(new ResultColumn("distinct_" + distinctCount.field(), ColumnRole.METRIC,
                            FieldValueType.INT64, false)),
                    List.of(row(List.of((long) distinct.size()))));
            case Aggregation.TopN topN -> topNTable(topN);
            case Aggregation.TimeSeries timeSeries -> timeSeriesTable(timeSeries);
            case Aggregation.GroupBy groupBy -> groupByTable(groupBy);
        };
    }

    private Table topNTable(Aggregation.TopN topN) {
        Metric metric = topN.effectiveMetric();
        List<List<Object>> rows = new ArrayList<>(groups.size());
        for (Map.Entry<List<Object>, Accumulator> group : groups.entrySet()) {
            List<Object> row = new ArrayList<>(2);
            row.add(group.getValue().representative[0]);
            row.add(group.getValue().value(metric));
            rows.add(row(row));
        }
        sortRows(rows, List.of(new AggSortKey(metric.columnName(), topN.effectiveOrder())),
                List.of(topN.field()), List.of(metric));
        if (rows.size() > topN.limit()) {
            rows = new ArrayList<>(rows.subList(0, topN.limit()));
        }
        return new Table(List.of(dimensionColumn(topN.field()), metricColumn(metric)), rows);
    }

    private Table timeSeriesTable(Aggregation.TimeSeries timeSeries) {
        List<Metric> metrics = timeSeries.metrics();
        Set<List<Object>> kept = keepTopSeries(timeSeries, metrics.get(0));
        List<List<Object>> rows = new ArrayList<>();
        for (Map.Entry<List<Object>, Accumulator> bucket : groups.entrySet()) {
            List<Object> key = bucket.getKey();
            List<Object> dimensions = key.subList(1, key.size());
            if (kept != null && !kept.contains(dimensions)) {
                continue;
            }
            List<Object> row = new ArrayList<>(key.size() + metrics.size());
            row.add(RemoteWire.timestampText((Long) key.get(0)));
            // 차원 칸은 계열 단위 대표값이다(spec/ir §3.1) — 모든 버킷에 같은 철자.
            row.addAll(java.util.Arrays.asList(seriesTotals.get(dimensions).representative));
            for (Metric metric : metrics) {
                row.add(bucket.getValue().value(metric));
            }
            rows.add(row(row));
        }
        // 버킷 순서대로, 같은 버킷 안에서는 차원 순서대로. 비어 있는 버킷은 넣지 않는다 (§3.8).
        int dimensionCount = timeSeries.groupBy().size();
        rows.sort((left, right) -> {
            int result = compareScalars(left.get(0), right.get(0));
            for (int i = 1; i <= dimensionCount && result == 0; i++) {
                result = compareScalars(left.get(i), right.get(i));
            }
            return result;
        });
        List<ResultColumn> columns = new ArrayList<>();
        columns.add(new ResultColumn(IrSchema.BUCKET_COLUMN, ColumnRole.BUCKET, FieldValueType.TIMESTAMP, false));
        for (String dimension : timeSeries.groupBy()) {
            columns.add(dimensionColumn(dimension));
        }
        for (Metric metric : metrics) {
            columns.add(metricColumn(metric));
        }
        return new Table(columns, rows);
    }

    /**
     * {@code limit}이 있으면 첫 지표 기준 상위 계열만 남긴다. 같은 값이면 기준 구현은 레코드 목록에서 먼저 나온
     * 계열을 앞에 둔다 — 여기서는 계열의 첫 문서 offset이 그 순서다.
     *
     * @return 남길 계열. 제한이 없으면 null
     */
    private Set<List<Object>> keepTopSeries(Aggregation.TimeSeries timeSeries, Metric first) {
        if (timeSeries.groupBy().isEmpty() || timeSeries.limit().isEmpty()) {
            return null;
        }
        List<Map.Entry<List<Object>, Accumulator>> series = new ArrayList<>(seriesTotals.entrySet());
        series.sort(Comparator.<Map.Entry<List<Object>, Accumulator>, Object>comparing(
                        entry -> entry.getValue().value(first), (left, right) -> compareScalars(right, left))
                .thenComparingLong(entry -> entry.getValue().firstOffset));
        Set<List<Object>> kept = new HashSet<>();
        for (int i = 0; i < series.size() && i < timeSeries.limit().get(); i++) {
            kept.add(series.get(i).getKey());
        }
        return kept;
    }

    private Table groupByTable(Aggregation.GroupBy groupBy) {
        List<Metric> metrics = groupBy.metrics();
        List<List<Object>> rows = new ArrayList<>(groups.size());
        for (Map.Entry<List<Object>, Accumulator> group : groups.entrySet()) {
            List<Object> row = new ArrayList<>(java.util.Arrays.asList(group.getValue().representative));
            for (Metric metric : metrics) {
                row.add(group.getValue().value(metric));
            }
            // spec/ir §3.36: 지표 계산 뒤·정렬과 limit 앞에서 거른다 — limit은 조건에 맞는 그룹 가운데 상위다.
            if (Having.matches(row, groupBy)) {
                rows.add(row(row));
            }
        }
        sortRows(rows, groupBy.effectiveSort(), groupBy.fields(), metrics);
        if (rows.size() > groupBy.limit()) {
            rows = new ArrayList<>(rows.subList(0, groupBy.limit()));
        }
        List<ResultColumn> columns = new ArrayList<>();
        for (String dimension : groupBy.fields()) {
            columns.add(dimensionColumn(dimension));
        }
        for (Metric metric : metrics) {
            columns.add(metricColumn(metric));
        }
        return new Table(columns, rows);
    }

    /** 집계 정렬. 같으면 차원 순이다 — 결정적이어야 한다(기준 구현과 같은 규칙). */
    private static void sortRows(List<List<Object>> rows, List<AggSortKey> sort, List<String> dimensions,
            List<Metric> metrics) {
        List<String> columnNames = new ArrayList<>(dimensions);
        for (Metric metric : metrics) {
            columnNames.add(metric.columnName());
        }
        rows.sort((left, right) -> {
            for (AggSortKey key : sort) {
                int index = columnNames.indexOf(key.key());
                boolean metric = index >= dimensions.size();
                if (metric && (left.get(index) == null || right.get(index) == null)) {
                    // spec/ir 3.26: 지표가 null(percentile의 빈 입력)인 행은 asc·desc 모두 맨 뒤다 — 기준 구현과 같다.
                    int result = Boolean.compare(left.get(index) == null, right.get(index) == null);
                    if (result != 0) {
                        return result;
                    }
                    continue;
                }
                int result = compareScalars(left.get(index), right.get(index));
                if (key.order() == SortOrder.DESC) {
                    result = -result;
                }
                if (result != 0) {
                    return result;
                }
            }
            for (int i = 0; i < dimensions.size(); i++) {
                int result = compareScalars(left.get(i), right.get(i));
                if (result != 0) {
                    return result;
                }
            }
            return 0;
        });
    }

    /**
     * 집계 표의 값 비교. null(값 없는 차원)이 가장 작다. 기준 구현의 compareScalars와 같다 — 문자열은 코드 포인트
     * 순서(UTF-8 바이트 순서, spec/ir §3.17).
     */
    static int compareScalars(Object left, Object right) {
        if (left == null || right == null) {
            return Boolean.compare(left != null, right != null);
        }
        if (left instanceof Number leftNumber && right instanceof Number rightNumber) {
            return Double.compare(leftNumber.doubleValue(), rightNumber.doubleValue());
        }
        if (left instanceof Boolean leftFlag && right instanceof Boolean rightFlag) {
            return Boolean.compare(leftFlag, rightFlag);
        }
        return StringEquality.codePointCompare(left.toString(), right.toString());
    }

    /** null 칸을 허용하는 불변 행. {@code List.of}는 null을 거절한다. */
    private static List<Object> row(List<Object> values) {
        return Collections.unmodifiableList(new ArrayList<>(values));
    }

    /** 차원 컬럼 타입: 맞은 문서에 값이 있었으면 그 필드의 타입, 없었으면 문자열(기준 구현과 같다). */
    private ResultColumn dimensionColumn(String field) {
        FieldValueType type = observed.contains(field)
                ? catalog.primaryType(field).orElse(FieldValueType.STRING) : FieldValueType.STRING;
        return new ResultColumn(field, ColumnRole.DIMENSION, type, false);
    }

    /** 지표 컬럼 타입: double 값을 더했으면 double, 아니면 int64. distinct_count는 정확히 센다. percentile은 double(3.35). */
    private ResultColumn metricColumn(Metric metric) {
        if (metric.op() == MetricOp.PERCENTILE) {
            return new ResultColumn(metric.columnName(), ColumnRole.METRIC, FieldValueType.DOUBLE, false);
        }
        FieldValueType type = FieldValueType.INT64;
        if (metric.op() == MetricOp.SUM && observed.contains(metric.field().orElseThrow())
                && catalog.primaryType(metric.field().orElseThrow()).orElse(null) == FieldValueType.DOUBLE) {
            type = FieldValueType.DOUBLE;
        }
        return new ResultColumn(metric.columnName(), ColumnRole.METRIC, type, false);
    }

    /** 지표 누적기. 기준 구현의 MetricAccumulator와 같은 규칙이다. */
    private static final class Accumulator {

        private final long firstOffset;
        private final Aggregator owner;
        /** 그룹의 대표값(정규화 값 중 코드 포인트 최소). */
        private final Object[] representative;
        private long count;
        private long integerSum;
        private double decimalSum;
        private boolean decimal;
        private Map<String, Set<Object>> distinct;
        /** percentile 칸마다 입력 값(정확 계산 — 값을 모두 든다). 키 = 칸 이름. */
        private Map<String, Percentile.Values> percentiles;

        Accumulator(long firstOffset, Aggregator owner, Object[] first) {
            this.firstOffset = firstOffset;
            this.owner = owner;
            this.representative = first.clone();
        }

        /** 같은 그룹의 다른 철자를 보면 코드 포인트 순서로 더 작은 쪽을 대표로 둔다. */
        void offer(Object[] candidate) {
            for (int i = 0; i < candidate.length; i++) {
                if (candidate[i] instanceof String text && representative[i] instanceof String current
                        && StringEquality.codePointCompare(text, current) < 0) {
                    representative[i] = text;
                }
            }
        }

        void addAll(Doc doc, List<Metric> metrics) throws LimitExceededException {
            count++;
            for (Metric metric : metrics) {
                accumulate(doc, metric);
            }
        }

        void add(Doc doc, Metric metric) throws LimitExceededException {
            count++;
            accumulate(doc, metric);
        }

        private void accumulate(Doc doc, Metric metric) throws LimitExceededException {
            switch (metric.op()) {
                case COUNT -> {
                    // 위에서 셌다.
                }
                case SUM -> {
                    Object value = doc.scalar(metric.field().orElseThrow());
                    if (value instanceof Double number) {
                        decimal = true;
                        decimalSum += number;
                    } else if (value instanceof Long number) {
                        integerSum += number;
                        decimalSum += number;
                    }
                }
                case DISTINCT_COUNT -> {
                    String field = metric.field().orElseThrow();
                    Object value = doc.scalar(field);
                    if (value != null) {
                        if (distinct == null) {
                            distinct = new HashMap<>();
                        }
                        // 고유값도 비교 키로 센다(spec/ir §3.18).
                        if (distinct.computeIfAbsent(metric.columnName(), ignored -> new HashSet<>())
                                .add(owner.keyOf(field, value))) {
                            owner.grow();
                        }
                    }
                }
                case PERCENTILE -> {
                    Object value = doc.scalar(metric.field().orElseThrow());
                    // 3.31: 값이 없거나 NaN이면 입력이 아니다. 수 필드만(4.17은 검사기가 지켰다).
                    if (value instanceof Number number && !Double.isNaN(number.doubleValue())) {
                        if (percentiles == null) {
                            percentiles = new HashMap<>();
                        }
                        Percentile.Values values = percentiles.computeIfAbsent(metric.columnName(),
                                ignored -> new Percentile.Values());
                        values.add(number.doubleValue());
                        if (values.size() % PERCENTILE_VALUES_PER_ENTRY == 1) {
                            // 값 묶음 하나(항목 하나 크기)를 새로 쓰기 시작했다.
                            owner.grow();
                        }
                    }
                }
                case MIN, MAX, AVG -> throw new IllegalStateException(
                        "지원하지 않는 지표다(capability 검사를 거치지 않았다): " + metric.op().wireName());
            }
        }

        Object value(Metric metric) {
            return switch (metric.op()) {
                case COUNT -> count;
                case SUM -> decimal ? (Object) decimalSum : (Object) integerSum;
                case DISTINCT_COUNT -> distinct == null ? 0L
                        : (long) distinct.getOrDefault(metric.columnName(), Set.of()).size();
                // S7 지표는 이 엔진의 capabilities.metricOps에 없다. 실행 계층(QueryValidator)이 실행 전에
                // unsupported-capability로 거절하므로 여기 닿으면 검증을 건너뛴 호출이다 — 틀린 값을 내지 않고 멈춘다.
                // 근사(approximate: true)도 정확으로 답한다 — 정확은 순위 오차 0이라 3.33 계약 안이다. 입력이 없으면 null(3.31).
                case PERCENTILE -> {
                    Percentile.Values values = percentiles == null ? null : percentiles.get(metric.columnName());
                    yield values == null ? null : values.exact(metric.percentile().getAsInt());
                }
                case MIN, MAX, AVG -> throw new IllegalStateException(
                        "지원하지 않는 지표다(capability 검사를 거치지 않았다): " + metric.op().wireName());
            };
        }
    }
}
