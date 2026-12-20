package dev.clipsplatform.data.query.ir;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 검색 질의 IR 전체. {@code POST /api/v1/logs/search}의 본문에 담긴다.
 *
 * <p><b>테넌트는 질의에 담지 않는다.</b> {@code tenant_id}·{@code site_id}는 실행 계층이 주입한다
 * (ADR-0002). 그래서 이 모델에는 테넌트 자리가 없다.
 *
 * @param comment 사람이 읽는 설명. 엔진은 무시한다
 * @param timeRange 필수
 * @param filter 생략하면 시간 범위 안의 모든 레코드가 대상이다
 * @param sort 생략하면 {@link SortKey#DEFAULT}
 * @param cursor 이어 읽을 때의 커서
 * @param limit 한 페이지의 행 수. 생략하면 {@link IrSchema#DEFAULT_LIMIT}
 * @param fields 돌려받을 필드(투영). 비어 있으면 엔진의 기본 집합
 * @param source 읽는 행의 종류(S8). 생략된 IR은 {@link Source#RECORDS}
 */
public record SearchQuery(
        Optional<String> comment,
        TimeRange timeRange,
        Optional<FilterNode> filter,
        List<SortKey> sort,
        Optional<String> cursor,
        Optional<Integer> limit,
        List<String> fields,
        Source source) {

    public SearchQuery {
        Objects.requireNonNull(timeRange, "timeRange");
        Objects.requireNonNull(source, "source");
        sort = List.copyOf(sort);
        fields = List.copyOf(fields);
    }

    /** 레코드 원천 질의. S8 이전 구성요소만 받는다 — 호출하는 코드가 바뀌지 않게 남긴다. */
    public SearchQuery(Optional<String> comment, TimeRange timeRange, Optional<FilterNode> filter,
            List<SortKey> sort, Optional<String> cursor, Optional<Integer> limit, List<String> fields) {
        this(comment, timeRange, filter, sort, cursor, limit, fields, Source.DEFAULT);
    }

    /** 시간 범위와 필터만 있는 질의. */
    public static SearchQuery of(TimeRange timeRange, Optional<FilterNode> filter) {
        return new SearchQuery(Optional.empty(), timeRange, filter, List.of(), Optional.empty(),
                Optional.empty(), List.of());
    }

    /**
     * 생략된 정렬을 채운 값 (spec/ir/README.md §3.9). 원천 {@code attacks}는 시작 시각 내림차순(§3.3), {@code entities}는
     * 처음 본 시각 내림차순(§3.4).
     */
    public List<SortKey> effectiveSort() {
        if (!sort.isEmpty()) {
            return sort;
        }
        return switch (source) {
            case ATTACKS -> List.of(SortKey.ATTACKS_DEFAULT);
            case ENTITIES -> List.of(SortKey.ENTITIES_DEFAULT);
            case RECORDS -> List.of(SortKey.DEFAULT);
        };
    }

    /** 생략된 limit을 채운 값. */
    public int effectiveLimit() {
        return limit.orElse(IrSchema.DEFAULT_LIMIT);
    }

    /** 같은 조건의 건수 질의. 정렬·페이징·투영을 뺀 것이다. */
    public CountQuery toCountQuery() {
        return new CountQuery(comment, timeRange, filter, source);
    }
}
