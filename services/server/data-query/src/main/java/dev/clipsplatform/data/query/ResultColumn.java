package dev.clipsplatform.data.query;

/**
 * 집계 결과 컬럼 하나.
 *
 * @param name 컬럼 이름. 규칙은 spec/ir/README.md §5
 * @param role 차원·버킷·지표
 * @param type 값 타입
 * @param approximate 근사값이면 true
 */
public record ResultColumn(String name, ColumnRole role, FieldValueType type, boolean approximate) {
}
