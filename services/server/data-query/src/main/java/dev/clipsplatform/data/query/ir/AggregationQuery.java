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
 * @param source 읽는 행의 종류(S8). 생략된 IR은 {@link Source#RECORDS}
 */
public record AggregationQuery(
        Optional<String> comment,
        TimeRange timeRange,
        Optional<FilterNode> filter,
        Aggregation aggregation,
        Source source) {

    public AggregationQuery {
        Objects.requireNonNull(timeRange, "timeRange");
        Objects.requireNonNull(aggregation, "aggregation");
        Objects.requireNonNull(source, "source");
    }

    /** 레코드 원천 질의. S8 이전 구성요소만 받는다 — 호출하는 코드가 바뀌지 않게 남긴다. */
    public AggregationQuery(Optional<String> comment, TimeRange timeRange, Optional<FilterNode> filter,
            Aggregation aggregation) {
        this(comment, timeRange, filter, aggregation, Source.DEFAULT);
    }
}
