package dev.clipsplatform.data.query.fields;

import java.util.List;
import java.util.Optional;

/**
 * 필드 하나의 설명. spec/openapi/data-query.yaml의 {@code FieldDescriptor}와 1:1이다.
 *
 * @param name 필드 이름
 * @param type 값 타입
 * @param tier 공통 모델 3계층
 * @param category {@code tier}가 {@code category}일 때의 카테고리 이름
 * @param fieldId Journal 레코드의 {@code field_id}. 장비 고유 필드에는 없을 수 있다
 * @param aliases 같은 필드를 가리키는 장비 고유 이름들. 검색 조건에 그대로 쓸 수 있다
 * @param searchable 조건으로 쓸 수 있는가. false면 결과 표시 전용이다
 * @param aggregatable 집계의 차원·지표로 쓸 수 있는가
 * @param description 사람이 읽는 설명
 * @param labelDictionary 코드값 → 라벨 사전의 이름
 */
public record FieldDefinition(
        String name,
        FieldType type,
        FieldTier tier,
        Optional<String> category,
        Optional<Integer> fieldId,
        List<String> aliases,
        boolean searchable,
        boolean aggregatable,
        Optional<String> description,
        Optional<String> labelDictionary) {

    public FieldDefinition {
        aliases = List.copyOf(aliases);
    }

    /** 조건·집계에 모두 쓸 수 있는 공통 필드. */
    public static FieldDefinition common(String name, FieldType type) {
        return new FieldDefinition(name, type, FieldTier.COMMON, Optional.empty(), Optional.empty(),
                List.of(), true, true, Optional.empty(), Optional.empty());
    }

    /** 카테고리 필드. */
    public static FieldDefinition category(String name, FieldType type, String category) {
        return new FieldDefinition(name, type, FieldTier.CATEGORY, Optional.of(category), Optional.empty(),
                List.of(), true, true, Optional.empty(), Optional.empty());
    }

    /** 장비 고유 필드. */
    public static FieldDefinition device(String name, FieldType type) {
        return new FieldDefinition(name, type, FieldTier.DEVICE, Optional.empty(), Optional.empty(),
                List.of(), true, true, Optional.empty(), Optional.empty());
    }
}
