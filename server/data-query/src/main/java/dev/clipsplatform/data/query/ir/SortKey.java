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
}
