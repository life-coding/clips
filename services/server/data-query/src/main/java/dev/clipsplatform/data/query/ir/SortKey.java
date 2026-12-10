package dev.clipsplatform.data.query.ir;

/**
 * 검색 정렬 키.
 *
 * @param field 필드 이름
 * @param order 방향
 */
public record SortKey(String field, SortOrder order) {

    /** 검색 기본 정렬: 최신순 (spec/ir/README.md §3.9). */
    public static final SortKey DEFAULT = new SortKey(TimeField.EVENT_TIME.wireName(), SortOrder.DESC);

    /** 원천 {@code attacks}의 검색 기본 정렬: 시작 시각 내림차순 (spec/ir/README.md §3.3, sources.json {@code default_sort}). */
    public static final SortKey ATTACKS_DEFAULT = new SortKey("attack_started_at", SortOrder.DESC);

    /** 원천 {@code entities}의 검색 기본 정렬: 처음 본 시각 내림차순 (spec/ir/README.md §3.4, sources.json {@code default_sort}). */
    public static final SortKey ENTITIES_DEFAULT = new SortKey("entity_first_seen", SortOrder.DESC);
}
