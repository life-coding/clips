package dev.clipsplatform.data.query;

// IR의 뜻을 검사한다. 모양은 IrReader가 이미 봤다.
// 규칙의 출처: spec/ir/README.md §4(스키마가 강제하지 못하는 규칙)와
// spec/interfaces/query-engine.md §3(강제 사항)·§5(capability).

import dev.clipsplatform.data.query.fields.FieldDefinition;
import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.data.query.fields.FieldType;
import dev.clipsplatform.data.query.ir.AggSortKey;
import dev.clipsplatform.data.query.ir.Aggregation;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.CountQuery;
import dev.clipsplatform.data.query.ir.FilterNode;
import dev.clipsplatform.data.query.ir.HavingCondition;
import dev.clipsplatform.data.query.ir.IrException;
import dev.clipsplatform.data.query.ir.IrSchema;
import dev.clipsplatform.data.query.ir.Literal;
import dev.clipsplatform.data.query.ir.LiteralType;
import dev.clipsplatform.data.query.ir.Metric;
import dev.clipsplatform.data.query.ir.MetricOp;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.ir.Source;
import dev.clipsplatform.data.query.ir.TextPattern;
import dev.clipsplatform.data.query.ir.TimeField;
import dev.clipsplatform.data.query.ir.TimeRange;
import dev.clipsplatform.data.query.source.AttackSource;
import dev.clipsplatform.data.query.source.EntitySource;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 유효한 IR인지 검사한다. 통과하면 엔진이 실행해도 되는 질의다.
 *
 * <p>엔진은 유효한 IR만 받는다(spec/interfaces/query-engine.md §1). 그래서 실행 전에 이 검사를
 * 반드시 거친다. {@link QueryExecutor}가 호출하므로 호출자가 건너뛸 수 없다.
 *
 * <p>거절은 {@link IrException}이고, 문제 유형은 spec/openapi/common.yaml §1의 등록부를 쓴다.
 * 오류 메시지에는 사용자 입력에서 온 이름·값만 담고 내부 구조는 담지 않는다.
 *
 * <p>불변이므로 스레드 안전하다.
 */
public final class QueryValidator {

    private final FieldRegistry fields;
    private final QueryLimits limits;
    /** 이 검사기가 보는 원천. 원천마다 이름 공간이 달라(4.12) 원천마다 검사기를 하나씩 둔다. */
    private final Source source;
    /** 원천 attacks 질의를 보는 검사기. 이 검사기가 그 원천이면 자기 자신이다. */
    private final QueryValidator attacks;
    /** 원천 entities 질의를 보는 검사기. 이 검사기가 그 원천이면 자기 자신이다. */
    private final QueryValidator entities;

    /**
     * @param fields 유효한 필드 이름의 출처(원천 {@code records})
     * @param limits 필터 트리 상한 (미결정 I6)
     */
    public QueryValidator(FieldRegistry fields, QueryLimits limits) {
        this.fields = fields;
        this.limits = limits;
        this.source = Source.RECORDS;
        this.attacks = new QueryValidator(limits, Source.ATTACKS, AttackSource.REGISTRY);
        this.entities = new QueryValidator(limits, Source.ENTITIES, EntitySource.REGISTRY);
    }

    /** 원천 검사기. 이름 공간은 spec/ir/sources.json의 그 원천(4.12)이다. */
    private QueryValidator(QueryLimits limits, Source source, FieldRegistry fields) {
        this.fields = fields;
        this.limits = limits;
        this.source = source;
        this.attacks = source == Source.ATTACKS ? this : null;
        this.entities = source == Source.ENTITIES ? this : null;
    }

    /**
     * 질의의 원천을 검사하고 그 원천의 검사기를 고른다 (spec/ir/README.md §4 4.12·4.14).
     *
     * <p>엔진이 원천을 못 하면 실행 전에 거절한다(4.14) — 엔진이 모르는 원천을 레코드로 조용히 읽지 않게. 원천 attacks·entities의
     * 시각 칸은 {@code event_time}에서 나오므로 {@code time_range.field}는 그것만 받는다(4.12).
     */
    private QueryValidator forSource(Source requested, TimeRange timeRange, Capabilities capabilities)
            throws IrException {
        if (!capabilities.supportsSource(requested)) {
            throw new IrException(ProblemTypes.UNSUPPORTED_CAPABILITY, "/source",
                    "이 엔진은 원천 " + requested.wireName() + "을(를) 지원하지 않는다");
        }
        return switch (requested) {
            case RECORDS -> {
                if (this.source != Source.RECORDS) {
                    // 원천 검사기는 그 원천의 질의만 넘겨받는다(아래 validate의 위임). 여기 오면 위임이 틀린 것이다.
                    throw new IllegalStateException("원천 " + this.source.wireName() + " 검사기가 records 질의를 받았다");
                }
                yield this;
            }
            case ATTACKS, ENTITIES -> {
                if (timeRange.field() != TimeField.EVENT_TIME) {
                    throw new IrException(ProblemTypes.INVALID_TIME_RANGE, "/time_range/field",
                            "원천 " + requested.wireName() + "의 시간 축은 event_time뿐이다");
                }
                if (this.source != Source.RECORDS && this.source != requested) {
                    throw new IllegalStateException("원천 " + this.source.wireName() + " 검사기가 "
                            + requested.wireName() + " 질의를 받았다");
                }
                yield requested == Source.ATTACKS ? attacks : entities;
            }
        };
    }

    /**
     * 검색 질의를 검사한다.
     *
     * @param query 스키마를 통과한 IR
     * @param capabilities 실행할 엔진이 할 수 있는 것
     * @throws IrException 거절한다. {@code problemType}이 이유를 가리킨다
     */
    public void validate(SearchQuery query, Capabilities capabilities) throws IrException {
        // S13 검사 순서(spec/ir/README.md §4 4.15 아래): IR 규칙을 엔진 능력보다 먼저 — 능력을 모두 연 첫 번째 검사가 IR 규칙만
        // 거절하고, 두 번째 검사가 실제 능력을 본다. 그래서 같은 질의의 오류 종류가 엔진마다 갈리지 않는다(예: 목록 칸 = 늘
        // field-type-mismatch, 엔진이 그 칸을 unsupportedFieldUses에 적었어도).
        check(query, permissive(capabilities, Optional.empty()));
        check(query, capabilities);
    }

    private void check(SearchQuery query, Capabilities capabilities) throws IrException {
        QueryValidator chosen = forSource(query.source(), query.timeRange(), capabilities);
        if (chosen != this) {
            chosen.check(query, capabilities);
            return;
        }
        validateTimeRange(query.timeRange());
        validateFilter(query.filter(), capabilities);
        if (query.effectiveSort().size() > capabilities.maxSortKeys()) {
            throw new IrException(ProblemTypes.UNSUPPORTED_CAPABILITY, "/sort",
                    "이 엔진의 정렬 키 상한은 " + capabilities.maxSortKeys() + "개다");
        }
        for (int i = 0; i < query.effectiveSort().size(); i++) {
            String field = query.effectiveSort().get(i).field();
            // sort를 생략하면 기본 정렬(event_time desc, attacks는 attack_started_at desc, entities는 entity_first_seen desc)이 쓰인다. 그때도 엔진이 그 필드로
            // 정렬할 수 있어야 한다.
            String pointer = query.sort().isEmpty() ? "/sort" : "/sort/" + i;
            requireField(field, pointer);
            requireFieldUse(field, FieldUse.SORT, capabilities, pointer);
        }
        for (String field : query.fields()) {
            requireField(field, "/fields");
        }
        if (query.cursor().isPresent() && !capabilities.cursorPaging()) {
            throw new IrException(ProblemTypes.UNSUPPORTED_CAPABILITY, "/page/cursor",
                    "이 엔진은 커서 페이징을 지원하지 않는다");
        }
    }

    /**
     * 건수 질의를 검사한다.
     *
     * @param query 스키마를 통과한 IR
     * @param capabilities 실행할 엔진이 할 수 있는 것
     * @throws IrException 거절한다
     */
    public void validate(CountQuery query, Capabilities capabilities) throws IrException {
        check(query, permissive(capabilities, Optional.empty()));
        check(query, capabilities);
    }

    private void check(CountQuery query, Capabilities capabilities) throws IrException {
        QueryValidator chosen = forSource(query.source(), query.timeRange(), capabilities);
        if (chosen != this) {
            chosen.check(query, capabilities);
            return;
        }
        validateTimeRange(query.timeRange());
        validateFilter(query.filter(), capabilities);
    }

    /**
     * 집계 질의를 검사한다.
     *
     * @param query 스키마를 통과한 IR
     * @param capabilities 실행할 엔진이 할 수 있는 것
     * @param maxRows 결과 행 수 상한. 차원 × limit이 이를 넘으면 실행 전에 거절한다
     *     (spec/interfaces/query-engine.md §4.8)
     * @throws IrException 거절한다
     */
    public void validate(AggregationQuery query, Capabilities capabilities, long maxRows) throws IrException {
        Optional<String> interval = query.aggregation() instanceof Aggregation.TimeSeries timeSeries
                ? Optional.of(timeSeries.interval().wireName()) : Optional.empty();
        check(query, permissive(capabilities, interval), maxRows);
        check(query, capabilities, maxRows);
    }

    /**
     * IR 규칙만 보는 첫 검사의 능력: 모든 연산·원천을 하고 필드별 제약이 없는 엔진. 상한(차원·정렬 키 수)은 IR 스키마 상한이다.
     * 질의의 간격 하나만 더하면 간격 검사도 IR 규칙(형식)만 남는다.
     */
    private static Capabilities permissive(Capabilities actual, Optional<String> interval) {
        Set<String> intervals = new HashSet<>(actual.intervals());
        interval.ifPresent(intervals::add);
        Set<String> sources = new HashSet<>();
        for (Source source : Source.values()) {
            sources.add(source.wireName());
        }
        return new Capabilities(ALL_FILTER_OPS, ALL_AGGREGATION_KINDS, ALL_METRIC_OPS, Set.copyOf(intervals),
                IrSchema.GROUP_BY_FIELDS_MAX_ITEMS, Math.max(IrSchema.SORT_MAX_ITEMS, IrSchema.AGG_SORT_MAX_ITEMS),
                true, true, actual.reportsScannedRows(), actual.hasRollups(), actual.storesRaw(), true, Map.of(),
                Set.copyOf(sources));
    }

    private static final Set<String> ALL_FILTER_OPS = Set.of("and", "or", "not", "eq", "ne", "lt", "lte", "gt", "gte",
            "in", "range", "contains", "starts_with", "ends_with", "wildcard", "regex", "exists");
    private static final Set<String> ALL_AGGREGATION_KINDS = Set.of("count", "distinct_count", "top_n", "time_series",
            "group_by");
    private static final Set<String> ALL_METRIC_OPS = allMetricOps();

    private static Set<String> allMetricOps() {
        Set<String> out = new HashSet<>();
        for (MetricOp op : MetricOp.values()) {
            out.add(op.wireName());
        }
        return Set.copyOf(out);
    }

    private void check(AggregationQuery query, Capabilities capabilities, long maxRows) throws IrException {
        QueryValidator chosen = forSource(query.source(), query.timeRange(), capabilities);
        if (chosen != this) {
            chosen.check(query, capabilities, maxRows);
            return;
        }
        validateTimeRange(query.timeRange());
        validateFilter(query.filter(), capabilities);
        Aggregation aggregation = query.aggregation();
        if (source == Source.ENTITIES && aggregation instanceof Aggregation.TimeSeries) {
            // 4.13: 개체 행은 이미 날을 모은 값이라 버킷 축이 없다(sources.json entities.aggregation_kinds). 원천 attacks는
            // S13부터 시작 시각 버킷으로 받는다(§3.3 "시계열").
            throw new IrException(ProblemTypes.UNSUPPORTED_CAPABILITY, "/aggregation/kind",
                    "원천 " + source.wireName() + "는 time_series를 지원하지 않는다");
        }
        if (!capabilities.aggregationKinds().contains(aggregation.kind().wireName())) {
            throw new IrException(ProblemTypes.UNSUPPORTED_CAPABILITY, "/aggregation/kind",
                    "이 엔진은 집계 " + aggregation.kind().wireName() + "를 지원하지 않는다");
        }
        switch (aggregation) {
            case Aggregation.Count ignored -> {
                // 검사할 것이 없다. 1행 1열이다.
            }
            case Aggregation.DistinctCount distinctCount -> {
                requireAggregatable(distinctCount.field(), "/aggregation/field");
                requireFieldUse(distinctCount.field(), FieldUse.METRIC, capabilities, "/aggregation/field");
                requireDistinctCountSupported(distinctCount.approximateAllowed(), capabilities,
                        "/aggregation/approximate");
            }
            case Aggregation.TopN topN -> {
                requireAggregatable(topN.field(), "/aggregation/field");
                requireFieldUse(topN.field(), FieldUse.DIMENSION, capabilities, "/aggregation/field");
                validateMetrics(List.of(topN.effectiveMetric()), capabilities, "/aggregation/metric");
                requireRowBudget(topN.limit(), maxRows, "/aggregation/limit");
            }
            case Aggregation.TimeSeries timeSeries -> {
                if (!capabilities.intervals().contains(timeSeries.interval().wireName())) {
                    throw new IrException(ProblemTypes.UNSUPPORTED_CAPABILITY, "/aggregation/interval",
                            "이 엔진은 간격 " + timeSeries.interval().wireName() + "를 지원하지 않는다");
                }
                validateMetrics(timeSeries.metrics(), capabilities, "/aggregation/metrics");
                for (int i = 0; i < timeSeries.groupBy().size(); i++) {
                    String field = timeSeries.groupBy().get(i);
                    requireAggregatable(field, "/aggregation/group_by/" + i);
                    requireFieldUse(field, FieldUse.DIMENSION, capabilities, "/aggregation/group_by/" + i);
                }
                requireNoAliasClash(timeSeries.groupBy(), timeSeries.metrics());
                // 버킷 수 × 계열 수가 행 수다. 버킷 수는 기간 ÷ 간격으로 미리 안다.
                long buckets = bucketCount(query.timeRange(), timeSeries.interval().micros());
                long series = timeSeries.limit().map(Integer::longValue).orElse(1L);
                requireRowBudget(buckets * series, maxRows, "/aggregation/interval");
            }
            case Aggregation.GroupBy groupBy -> {
                if (groupBy.fields().size() > capabilities.maxGroupByFields()) {
                    throw new IrException(ProblemTypes.UNSUPPORTED_CAPABILITY, "/aggregation/fields",
                            "이 엔진의 차원 상한은 " + capabilities.maxGroupByFields() + "개다");
                }
                for (int i = 0; i < groupBy.fields().size(); i++) {
                    String field = groupBy.fields().get(i);
                    requireAggregatable(field, "/aggregation/fields/" + i);
                    requireFieldUse(field, FieldUse.DIMENSION, capabilities, "/aggregation/fields/" + i);
                }
                validateMetrics(groupBy.metrics(), capabilities, "/aggregation/metrics");
                requireNoAliasClash(groupBy.fields(), groupBy.metrics());
                validateHaving(groupBy);
                validateAggSort(groupBy, capabilities);
                requireRowBudget(groupBy.limit(), maxRows, "/aggregation/limit");
            }
        }
    }

    /** 시간 범위는 반열린 구간이므로 {@code from < to}여야 한다 (spec/ir/README.md §4.7). */
    private void validateTimeRange(TimeRange timeRange) throws IrException {
        if (!timeRange.from().isBefore(timeRange.to())) {
            throw new IrException(ProblemTypes.INVALID_TIME_RANGE, "/time_range",
                    "시간 범위는 from < to여야 한다");
        }
    }

    private void validateFilter(Optional<FilterNode> filter, Capabilities capabilities) throws IrException {
        if (filter.isEmpty()) {
            return;
        }
        // 노드 수는 한 번 세고 깊이는 내려가며 센다. 둘 다 상한이 있어야 한다: 깊이만 막으면
        // 폭이 넓은 트리로, 노드 수만 막으면 좁고 깊은 트리로 자원을 소모할 수 있다.
        int[] nodeCount = {0, 0};
        walk(filter.get(), 1, nodeCount, capabilities, "/filter");
    }

    private void walk(FilterNode node, int depth, int[] nodeCount, Capabilities capabilities, String pointer)
            throws IrException {
        if (depth > limits.maxFilterDepth()) {
            throw new IrException(ProblemTypes.QUERY_TOO_COMPLEX, pointer,
                    "필터 트리의 깊이 상한은 " + limits.maxFilterDepth() + "단이다");
        }
        if (++nodeCount[0] > limits.maxFilterNodes()) {
            throw new IrException(ProblemTypes.QUERY_TOO_COMPLEX, pointer,
                    "필터 트리의 노드 수 상한은 " + limits.maxFilterNodes() + "개다");
        }
        if (node instanceof FilterNode.Pattern pattern) {
            // 무늬 문법·상한(4.18·4.19)은 IR 규칙이라 엔진 능력(4.10)보다 먼저 본다(§4 검사 순서 ②) — 오류가 엔진마다 갈리지 않게.
            if (++nodeCount[1] > TextPattern.MAX_PATTERN_NODES) {
                throw new IrException(ProblemTypes.QUERY_TOO_COMPLEX, pointer,
                        "질의 하나의 무늬(wildcard·regex) 노드는 " + TextPattern.MAX_PATTERN_NODES + "개까지다");
            }
            TextPattern.compile(pattern.patternOp(), pattern.pattern(), pointer);
        }
        if (!capabilities.filterOps().contains(node.op())) {
            throw new IrException(ProblemTypes.UNSUPPORTED_CAPABILITY, pointer + "/op",
                    "이 엔진은 필터 " + node.op() + "를 지원하지 않는다");
        }
        switch (node) {
            case FilterNode.And and -> walkChildren(and.nodes(), depth, nodeCount, capabilities, pointer);
            case FilterNode.Or or -> walkChildren(or.nodes(), depth, nodeCount, capabilities, pointer);
            case FilterNode.Not not -> walk(not.node(), depth + 1, nodeCount, capabilities, pointer + "/node");
            case FilterNode.Compare compare -> validateCompare(compare, pointer);
            case FilterNode.In in -> validateIn(in, pointer);
            case FilterNode.Range range -> validateRange(range, pointer);
            case FilterNode.Match match -> validateMatch(match, capabilities, pointer);
            case FilterNode.Pattern pattern -> validatePattern(pattern, capabilities, pointer);
            case FilterNode.Exists exists -> requireField(exists.field(), pointer + "/field");
        }
    }

    private void walkChildren(List<FilterNode> children, int depth, int[] nodeCount,
            Capabilities capabilities, String pointer) throws IrException {
        for (int i = 0; i < children.size(); i++) {
            walk(children.get(i), depth + 1, nodeCount, capabilities, pointer + "/nodes/" + i);
        }
    }

    private void validateCompare(FilterNode.Compare compare, String pointer) throws IrException {
        FieldDefinition field = requireSearchable(compare.field(), pointer + "/field");
        requireLiteralCompatible(field, compare.value(), pointer + "/value");
        // 타입이 여럿인 필드는 "리터럴을 받으면서 순서 비교도 되는" 타입이 하나라도 있어야 한다.
        // 두 조건을 따로 보면 int64 리터럴과 string의 순서 비교처럼 서로 다른 타입이 각각 통과시킨다.
        if (compare.compareOp().requiresOrdering() && !field.acceptsOrdered(compare.value().type())) {
            throw new IrException(ProblemTypes.FIELD_TYPE_MISMATCH, pointer,
                    "순서 비교(" + compare.op() + ")를 " + field.typeLabel() + " 필드에 쓸 수 없다");
        }
    }

    private void validateIn(FilterNode.In in, String pointer) throws IrException {
        FieldDefinition field = requireSearchable(in.field(), pointer + "/field");
        LiteralType first = in.values().get(0).type();
        for (int i = 0; i < in.values().size(); i++) {
            Literal value = in.values().get(i);
            if (value.type() != first) {
                throw new IrException(ProblemTypes.LITERAL_TYPE_MISMATCH, pointer + "/values/" + i,
                        "in의 값은 모두 같은 타입이어야 한다: " + first.wireName() + ", " + value.type().wireName());
            }
            requireLiteralCompatible(field, value, pointer + "/values/" + i);
        }
    }

    private void validateRange(FilterNode.Range range, String pointer) throws IrException {
        FieldDefinition field = requireSearchable(range.field(), pointer + "/field");
        if (!field.ordered()) {
            throw new IrException(ProblemTypes.FIELD_TYPE_MISMATCH, pointer,
                    "범위 비교를 " + field.typeLabel() + " 필드에 쓸 수 없다");
        }
        if (range.from().isPresent() && range.to().isPresent()
                && range.from().get().type() != range.to().get().type()) {
            throw new IrException(ProblemTypes.LITERAL_TYPE_MISMATCH, pointer,
                    "range의 from과 to는 같은 타입이어야 한다");
        }
        if (range.from().isPresent()) {
            requireLiteralCompatible(field, range.from().get(), pointer + "/from");
            requireOrderedLiteral(field, range.from().get(), pointer + "/from");
        }
        if (range.to().isPresent()) {
            requireLiteralCompatible(field, range.to().get(), pointer + "/to");
            requireOrderedLiteral(field, range.to().get(), pointer + "/to");
        }
    }

    private void validateMatch(FilterNode.Match match, Capabilities capabilities, String pointer)
            throws IrException {
        FieldDefinition field = requireSearchable(match.field(), pointer + "/field");
        if (!field.textual()) {
            throw new IrException(ProblemTypes.FIELD_TYPE_MISMATCH, pointer,
                    "부분 일치를 " + field.typeLabel() + " 필드에 쓸 수 없다");
        }
        if (match.caseSensitive() && !capabilities.caseSensitiveMatch()) {
            throw new IrException(ProblemTypes.UNSUPPORTED_CAPABILITY, pointer + "/case_sensitive",
                    "이 엔진은 대소문자를 구분하는 부분 일치를 지원하지 않는다");
        }
    }

    /** 무늬 일치(S15, §3.7 3.42·4.5): 문자열 필드만. 대소문자 구분은 부분 일치와 같은 능력이다. */
    private void validatePattern(FilterNode.Pattern pattern, Capabilities capabilities, String pointer)
            throws IrException {
        FieldDefinition field = requireSearchable(pattern.field(), pointer + "/field");
        if (!field.textual()) {
            throw new IrException(ProblemTypes.FIELD_TYPE_MISMATCH, pointer,
                    "무늬 일치(" + pattern.op() + ")를 " + field.typeLabel() + " 필드에 쓸 수 없다");
        }
        if (pattern.caseSensitive() && !capabilities.caseSensitiveMatch()) {
            throw new IrException(ProblemTypes.UNSUPPORTED_CAPABILITY, pointer + "/case_sensitive",
                    "이 엔진은 대소문자를 구분하는 무늬 일치를 지원하지 않는다");
        }
    }

    private void validateMetrics(List<Metric> metrics, Capabilities capabilities, String pointer)
            throws IrException {
        Set<String> columns = new HashSet<>();
        for (int i = 0; i < metrics.size(); i++) {
            Metric metric = metrics.get(i);
            String metricPointer = metrics.size() == 1 ? pointer : pointer + "/" + i;
            if (!capabilities.metricOps().contains(metric.op().wireName())) {
                throw new IrException(ProblemTypes.UNSUPPORTED_CAPABILITY, metricPointer + "/op",
                        "이 엔진은 지표 " + metric.op().wireName() + "를 지원하지 않는다");
            }
            if (metric.field().isPresent()) {
                FieldDefinition field = requireAggregatable(metric.field().get(), metricPointer + "/field");
                requireFieldUse(metric.field().get(), FieldUse.METRIC, capabilities, metricPointer + "/field");
                switch (metric.op()) {
                    case SUM -> {
                        if (!field.numeric()) {
                            throw new IrException(ProblemTypes.FIELD_TYPE_MISMATCH, metricPointer + "/field",
                                    "sum은 수 타입 필드에만 쓴다: " + field.typeLabel());
                        }
                    }
                    case DISTINCT_COUNT -> {
                        requireDistinctCountSupported(metric.approximateAllowed(), capabilities,
                                metricPointer + "/approximate");
                    }
                    // spec/ir/README.md 4.11: 별칭은 가리키는 필드의 타입으로 본다 — requireAggregatable이 별칭을 푼 정의를 준다.
                    case MIN, MAX -> {
                        if (!field.extremable()) {
                            throw new IrException(ProblemTypes.FIELD_TYPE_MISMATCH, metricPointer + "/field",
                                    metric.op().wireName() + "은(는) int32·int64·double·timestamp 필드에만 쓴다: "
                                            + field.typeLabel());
                        }
                    }
                    // 4.17: percentile도 avg와 같은 수 타입만(3.30).
                    case AVG, PERCENTILE -> {
                        if (!field.averageable()) {
                            throw new IrException(ProblemTypes.FIELD_TYPE_MISMATCH, metricPointer + "/field",
                                    metric.op().wireName() + "는 int32·int64·double 필드에만 쓴다: " + field.typeLabel());
                        }
                    }
                    case COUNT -> throw new IrException(ProblemTypes.BAD_REQUEST, metricPointer,
                            "count에는 field를 쓰지 않는다");
                }
            }
            if (!columns.add(metric.columnName())) {
                throw new IrException(ProblemTypes.BAD_REQUEST, metricPointer,
                        "지표 컬럼 이름이 겹친다: " + metric.columnName());
            }
        }
    }

    /**
     * 집계 뒤 조건(spec/ir/README.md §3.6, 4.16): key는 지표 칸 이름(차원·없는 이름은 {@code unknown-sort-key}), 리터럴은 지표
     * 결과 타입에 맞게 — 수 지표(count·distinct_count·sum·avg·percentile, 수 필드의 min·max)는 int64·double, 시각 필드의 min·max는
     * timestamp(3.38). 그 밖(문자열·IP 필드의 min·max는 4.11로 이미 거절된다)은 {@code field-type-mismatch}.
     */
    private void validateHaving(Aggregation.GroupBy groupBy) throws IrException {
        for (int i = 0; i < groupBy.having().size(); i++) {
            HavingCondition condition = groupBy.having().get(i);
            String pointer = "/aggregation/having/" + i;
            Optional<Metric> metric = groupBy.metrics().stream()
                    .filter(m -> m.columnName().equals(condition.key())).findFirst();
            if (metric.isEmpty()) {
                throw new IrException(ProblemTypes.UNKNOWN_SORT_KEY, pointer + "/key",
                        "having 키는 지표 칸이어야 한다(차원 조건은 filter): " + SafeText.safe(condition.key()));
            }
            boolean timestamp = (metric.get().op() == MetricOp.MIN || metric.get().op() == MetricOp.MAX)
                    && fields.find(metric.get().field().orElseThrow())
                            .map(field -> field.type() == FieldType.TIMESTAMP).orElse(false);
            LiteralType type = condition.value().type();
            boolean fits = timestamp ? type == LiteralType.TIMESTAMP
                    : type == LiteralType.INT64 || type == LiteralType.DOUBLE;
            if (!fits) {
                throw new IrException(ProblemTypes.FIELD_TYPE_MISMATCH, pointer + "/value",
                        "having " + condition.key() + "에는 " + (timestamp ? "timestamp" : "int64·double")
                                + " 리터럴을 쓴다: " + type.wireName());
            }
        }
    }

    /**
     * 집계 정렬 키가 차원 이름이거나 지표 컬럼 이름인지 본다 (spec/ir/README.md §4.9).
     */
    private void validateAggSort(Aggregation.GroupBy groupBy, Capabilities capabilities) throws IrException {
        if (groupBy.sort().size() > capabilities.maxSortKeys()) {
            throw new IrException(ProblemTypes.UNSUPPORTED_CAPABILITY, "/aggregation/sort",
                    "이 엔진의 정렬 키 상한은 " + capabilities.maxSortKeys() + "개다");
        }
        List<String> known = new ArrayList<>(groupBy.fields());
        for (Metric metric : groupBy.metrics()) {
            known.add(metric.columnName());
        }
        for (int i = 0; i < groupBy.sort().size(); i++) {
            AggSortKey key = groupBy.sort().get(i);
            if (!known.contains(key.key())) {
                throw new IrException(ProblemTypes.UNKNOWN_SORT_KEY, "/aggregation/sort/" + i,
                        "정렬 키가 차원도 지표도 아니다: " + key.key());
            }
        }
    }

    /** {@code alias}가 차원 이름과 겹치면 거절한다 (spec/ir/README.md §5 마지막 줄). */
    private void requireNoAliasClash(List<String> dimensions, List<Metric> metrics) throws IrException {
        for (Metric metric : metrics) {
            if (dimensions.contains(metric.columnName())) {
                throw new IrException(ProblemTypes.BAD_REQUEST, "/aggregation/metrics",
                        "지표 컬럼 이름이 차원 이름과 겹친다: " + metric.columnName());
            }
        }
    }

    /**
     * 엔진이 미리 알린 필드별 미지원 쓰임과 대조한다 (query-engine.md §5.6). 실행 전에 거절해야 엔진이 비슷한 것으로
     * 바꿔 실행하는 일(§5.7)도, 실행 중 거절로 자원을 쓰는 일도 없다.
     *
     * <p>맵의 키는 IR 이름 그대로다(§5.8). 질의가 별칭을 썼으면 원 필드 이름으로도 본다 — 별칭으로 우회하지 못하게
     * 한다. 이름은 {@link #requireField}가 이미 확인했으므로 {@code detail}에 그대로 담아도 된다.
     */
    private void requireFieldUse(String name, FieldUse use, Capabilities capabilities, String pointer)
            throws IrException {
        // §5.10: unsupportedFieldUses의 키는 records 원천의 필드만 가리킨다. 원천을 알린 엔진은 그 원천의 모든 쓰임을 한다.
        if (source == Source.RECORDS) {
            String canonical = fields.find(name).map(FieldDefinition::name).orElse(name);
            if (!capabilities.supportsFieldUse(name, use) || !capabilities.supportsFieldUse(canonical, use)) {
                throw new IrException(ProblemTypes.UNSUPPORTED_CAPABILITY, pointer,
                        "이 엔진은 필드 " + name + "을(를) " + use.irName() + "(으)로 쓰는 것을 지원하지 않는다");
            }
        }
        // 4.15는 IR 규칙이다. validate의 첫 검사(능력을 모두 연 검사)에서 여기가 먼저 걸리므로, 엔진이 목록 칸을
        // unsupportedFieldUses에 적었어도 오류는 늘 field-type-mismatch다(S13 검사 순서).
        requireNotList(name, use, pointer);
    }

    /**
     * spec/ir/README.md §4 4.15: 목록 필드({@code string[]}·{@code int64[]})는 차원·검색 정렬 키·지표 필드로 쓸 수 없다. 필터와
     * 검색 {@code fields}에는 쓴다. 엔진 능력이 아니라 IR 규칙이라 원천·엔진과 무관하게 <b>이 한 곳</b>에서 거절한다 — 정렬·차원·지표의
     * 모든 쓰임이 {@link #requireFieldUse}를 지나므로 여기서 부른다. 별칭은 가리키는 필드의 정의로 본다({@code find}가 푼다).
     * 원천 attacks의 목록 칸은 spec/ir/sources.json {@code filter_only}이고 {@link AttackSource}가 같은 타입으로 옮겨 두었다.
     */
    private void requireNotList(String name, FieldUse use, String pointer) throws IrException {
        Optional<FieldDefinition> field = fields.find(name);
        if (field.isPresent() && field.get().list()) {
            throw new IrException(ProblemTypes.FIELD_TYPE_MISMATCH, pointer,
                    "목록 필드 " + name + "(" + field.get().typeLabel() + ")는 필터와 검색 fields에만 쓴다 — "
                            + use.irName() + "(으)로 쓸 수 없다");
        }
    }

    private void requireDistinctCountSupported(boolean approximateAllowed, Capabilities capabilities,
            String pointer) throws IrException {
        // 정확 집계를 근사로 바꿔 실행하면 안 된다. 그것은 미지원이다 (§5.3).
        if (!approximateAllowed && !capabilities.exactDistinctCount()) {
            throw new IrException(ProblemTypes.UNSUPPORTED_CAPABILITY, pointer,
                    "이 엔진은 정확한 distinct_count를 지원하지 않는다");
        }
    }

    /** 결과 행 수가 상한 안인지 미리 본다 (§4.8). 부분 결과를 성공으로 돌려주지 않기 위해서다. */
    private void requireRowBudget(long rows, long maxRows, String pointer) throws IrException {
        if (rows > maxRows) {
            throw new IrException(ProblemTypes.LIMIT_EXCEEDED, pointer,
                    "집계 결과 행 수가 상한을 넘는다: " + rows + " > " + maxRows);
        }
    }

    private void requireLiteralCompatible(FieldDefinition field, Literal value, String pointer)
            throws IrException {
        if (!field.accepts(value.type())) {
            throw new IrException(ProblemTypes.FIELD_TYPE_MISMATCH, pointer,
                    field.name() + "은(는) " + field.typeLabel() + " 필드다. "
                            + value.type().wireName() + " 리터럴을 쓸 수 없다");
        }
    }

    private static void requireOrderedLiteral(FieldDefinition field, Literal value, String pointer)
            throws IrException {
        if (!field.acceptsOrdered(value.type())) {
            throw new IrException(ProblemTypes.FIELD_TYPE_MISMATCH, pointer,
                    "범위 비교를 " + field.name() + "의 " + value.type().wireName() + " 값에 쓸 수 없다");
        }
    }

    private FieldDefinition requireSearchable(String name, String pointer) throws IrException {
        FieldDefinition field = requireField(name, pointer);
        if (!field.searchable()) {
            throw new IrException(ProblemTypes.FIELD_TYPE_MISMATCH, pointer,
                    "조건으로 쓸 수 없는 필드다: " + name);
        }
        return field;
    }

    private FieldDefinition requireAggregatable(String name, String pointer) throws IrException {
        FieldDefinition field = requireField(name, pointer);
        if (!field.aggregatable()) {
            throw new IrException(ProblemTypes.FIELD_TYPE_MISMATCH, pointer,
                    "집계에 쓸 수 없는 필드다: " + name);
        }
        return field;
    }

    /**
     * 필드가 실제로 있는지 본다 (spec/ir/README.md §4.6).
     *
     * <p>이 검사가 테넌트 격리의 보조 장치이기도 하다. 레지스트리가 {@code tenant_id}를 내놓지 않으므로({@code SchemaFieldRegistry})
     * 질의가 그 이름을 조건으로 쓰면 여기서 거절된다 (ADR-0002).
     */
    private FieldDefinition requireField(String name, String pointer) throws IrException {
        return fields.find(name).orElseThrow(() -> new IrException(ProblemTypes.UNKNOWN_FIELD, pointer,
                "모르는 필드 이름이다: " + name));
    }

    private static long bucketCount(TimeRange timeRange, long intervalMicros) {
        long micros = (timeRange.to().getEpochSecond() - timeRange.from().getEpochSecond()) * 1_000_000L;
        return Math.max(1L, micros / intervalMicros + 1);
    }
}
