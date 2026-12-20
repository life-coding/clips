package dev.clipsplatform.data.query.ir;

/**
 * 집계 정렬 키.
 *
 * @param key 차원 필드 이름 또는 지표 컬럼 이름
 * @param order 방향
 */
public record AggSortKey(String key, SortOrder order) {
}
