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
     * 시계열. 버킷 경계는 {@code timeZone}이 없으면 UTC 기준으로 내림하고, 있으면 그 시간대의 자정에서 간격씩 자른다
     * (spec/ir README §3.8·3.8a, {@link TimeBuckets}). 비어 있는 버킷은 돌려주지 않는다.
     *
     * @param interval 간격
     * @param metrics 지표 1~8개
     * @param groupBy 계열을 나누는 차원. 비어 있으면 계열이 하나다
     * @param limit {@code groupBy}가 있을 때 계열 수 상한
     * @param timeZone 버킷 원점의 시간대(FX12). 비어 있으면 옛 뜻(UTC 내림)
     */
    record TimeSeries(Interval interval, List<Metric> metrics, List<String> groupBy, Optional<Integer> limit,
            Optional<java.time.ZoneId> timeZone) implements Aggregation {

        public TimeSeries {
            metrics = List.copyOf(metrics);
            groupBy = List.copyOf(groupBy);
            if (timeZone.isPresent() && !TimeBuckets.dividesDay(interval)) {
                throw new IllegalArgumentException("시간대가 있으면 간격이 하루를 나눠떨어뜨려야 한다: " + interval.wireName());
            }
        }

        /** 시간대 없는 시계열(옛 뜻 — UTC 내림). */
        public TimeSeries(Interval interval, List<Metric> metrics, List<String> groupBy, Optional<Integer> limit) {
            this(interval, metrics, groupBy, limit, Optional.empty());
        }

        /** 행 시각이 든 버킷의 시작(마이크로초). */
        public long bucketStartMicros(long micros) {
            return TimeBuckets.startMicros(micros, interval, timeZone);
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
