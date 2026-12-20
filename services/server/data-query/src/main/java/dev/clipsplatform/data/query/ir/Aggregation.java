package dev.clipsplatform.data.query.ir;

import java.util.List;
import java.util.Optional;

/** 집계. {@code kind}가 종류를 정한다. */
public sealed interface Aggregation {

    AggregationKind kind();

    /** 조건에 맞는 레코드 수 하나. 결과는 1행 1열이다. */
    record Count() implements Aggregation {

        @Override
        public AggregationKind kind() {
            return AggregationKind.COUNT;
        }
    }

    /**
     * 고유값 개수. 결과는 1행 1열이다.
     *
     * @param field 대상 필드
     * @param approximate 생략하면 true(근사 허용)
     */
    record DistinctCount(String field, Optional<Boolean> approximate) implements Aggregation {

        @Override
        public AggregationKind kind() {
            return AggregationKind.DISTINCT_COUNT;
        }

        public boolean approximateAllowed() {
            return approximate.orElse(Boolean.TRUE);
        }
    }

    /**
     * Top-N. 차원 하나 기준이다.
     *
     * @param field 차원 필드
     * @param metric 순위를 정하는 지표. 생략하면 {@code count}
     * @param order 방향. 생략하면 {@code desc}
     * @param limit 행 수
     */
    record TopN(String field, Optional<Metric> metric, Optional<SortOrder> order, int limit) implements Aggregation {

        @Override
        public AggregationKind kind() {
            return AggregationKind.TOP_N;
        }

        public Metric effectiveMetric() {
            return metric.orElseGet(Metric::count);
        }

        public SortOrder effectiveOrder() {
            return order.orElse(SortOrder.DEFAULT);
        }
    }

    /**
     * 시계열. 버킷 경계는 UTC 기준으로 내림하고, 비어 있는 버킷은 돌려주지 않는다.
     *
     * @param interval 간격
     * @param metrics 지표 1~8개
     * @param groupBy 계열을 나누는 차원. 비어 있으면 계열이 하나다
     * @param limit {@code groupBy}가 있을 때 계열 수 상한
     */
    record TimeSeries(Interval interval, List<Metric> metrics, List<String> groupBy, Optional<Integer> limit)
            implements Aggregation {

        public TimeSeries {
            metrics = List.copyOf(metrics);
            groupBy = List.copyOf(groupBy);
        }

        @Override
        public AggregationKind kind() {
            return AggregationKind.TIME_SERIES;
        }
    }

    /**
     * 다차원 집계. 차원 1~4개, 지표 1~8개의 표를 돌려준다.
     *
     * @param fields 차원
     * @param metrics 지표
     * @param sort 정렬. 비어 있으면 첫 지표 내림차순
     * @param limit 행 수
     * @param having 집계 뒤 조건(S13, 0~4개, 모두 참). 비어 있으면 조건 없음
     */
    record GroupBy(List<String> fields, List<Metric> metrics, List<AggSortKey> sort, int limit,
            List<HavingCondition> having) implements Aggregation {

        public GroupBy {
            fields = List.copyOf(fields);
            metrics = List.copyOf(metrics);
            sort = List.copyOf(sort);
            having = List.copyOf(having);
        }

        /** 집계 뒤 조건이 없는 묶기(S13 전 모양). */
        public GroupBy(List<String> fields, List<Metric> metrics, List<AggSortKey> sort, int limit) {
            this(fields, metrics, sort, limit, List.of());
        }

        @Override
        public AggregationKind kind() {
            return AggregationKind.GROUP_BY;
        }

        /** 정렬을 생략했을 때의 기본값: 첫 지표 내림차순. */
        public List<AggSortKey> effectiveSort() {
            return sort.isEmpty()
                    ? List.of(new AggSortKey(metrics.get(0).columnName(), SortOrder.DESC))
                    : sort;
        }
    }
}
