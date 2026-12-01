package dev.clipsplatform.data.query.ir;

import java.util.Objects;
import java.util.Optional;

/**
 * 집계 질의 IR 전체. {@code POST /api/v1/stats/query}의 본문에 담긴다.
 *
 * @param comment 사람이 읽는 설명
 * @param timeRange 필수
 * @param filter 검색과 같은 필터 트리
 * @param aggregation 집계
 */
public record AggregationQuery(
        Optional<String> comment,
        TimeRange timeRange,
        Optional<FilterNode> filter,
        Aggregation aggregation) {

    public AggregationQuery {
        Objects.requireNonNull(timeRange, "timeRange");
        Objects.requireNonNull(aggregation, "aggregation");
    }
}
