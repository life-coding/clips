package dev.clipsplatform.data.query.catalog;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 범위 하나에 대해 이미 골라진 프리셋. spec/openapi/data-query.yaml {@code SearchPreset}의 내용이다.
 *
 * @param schemaVersion 프리셋을 만든 스키마 레지스트리 버전
 * @param category 실제로 쓴 카테고리. 요청에 {@code module_id}만 있었으면 모듈의 카테고리다. 쓰지 않았으면 빈 값
 * @param deviceType 실제로 쓴 장비 유형 코드
 * @param moduleId 실제로 쓴 모듈 코드
 * @param defaultColumns 결과 표 기본 컬럼. 순서가 표시 순서다
 * @param popularFields 자주 쓰는 필드. 순서가 표시 순서다
 * @param histogramSplit 히스토그램 분할 필드. 빈 값이면 분할하지 않는다
 * @param sources 항목마다 고른 단계
 * @param tag 버전 태그. HTTP {@code ETag}의 원천이고 불투명 값이다
 */
public record SelectedPreset(
        long schemaVersion,
        Optional<String> category,
        Optional<Long> deviceType,
        Optional<Long> moduleId,
        List<String> defaultColumns,
        List<String> popularFields,
        Optional<String> histogramSplit,
        Sources sources,
        String tag) {

    public SelectedPreset {
        defaultColumns = List.copyOf(defaultColumns);
        popularFields = List.copyOf(popularFields);
        Objects.requireNonNull(sources, "sources");
    }

    /**
     * 항목마다 고른 단계.
     *
     * @param defaultColumns {@code default_columns}의 출처
     * @param popularFields {@code popular_fields}의 출처
     * @param histogramSplit {@code histogram_split}의 출처
     */
    public record Sources(PresetLevel defaultColumns, PresetLevel popularFields, PresetLevel histogramSplit) {
    }
}
