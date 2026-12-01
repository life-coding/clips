package dev.clipsplatform.data.query.ir;

import java.util.Objects;
import java.util.Optional;

/**
 * 건수 질의. 검색 질의에서 {@code sort}·{@code page}·{@code limit}·{@code fields}를 뺀 것이다
 * (spec/interfaces/query-engine.md §2).
 *
 * @param comment 사람이 읽는 설명
 * @param timeRange 필수
 * @param filter 생략하면 시간 범위 안의 모든 레코드
 */
public record CountQuery(Optional<String> comment, TimeRange timeRange, Optional<FilterNode> filter) {

    public CountQuery {
        Objects.requireNonNull(timeRange, "timeRange");
    }
}
