package dev.clipsplatform.data.schema.suggest.content;

import com.fasterxml.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 타입 표준화 단계. {@code schema/types.json}의 표기 → 표준 타입 매핑표와
 * {@code schema/type-overrides.json}의 (모듈, 칸) 개별 결정을 들고 있다.
 *
 * <p>매핑할 수 없는 표기를 만나면 {@link #resolve}가 예외를 던진다. 조용히 string으로
 * 떨어뜨리지 않는다 (A1 산출물 §1). 원천은 고치지 않는다.
 */
public final class TypeTable {

    private final Map<String, StandardType> notationMap;
    private final Map<String, String> notationFormats;
    private final Map<String, String> unmappableNotations;
    private final Map<String, StandardType> overrides;
    private final Map<StandardType, String> defaultCollations;
    private final Map<StandardType, String> normalizers;

    private TypeTable(Map<String, StandardType> notationMap,
                      Map<String, String> notationFormats,
                      Map<String, String> unmappableNotations,
                      Map<String, StandardType> overrides,
                      Map<StandardType, String> defaultCollations,
                      Map<StandardType, String> normalizers) {
        this.notationMap = notationMap;
        this.notationFormats = notationFormats;
        this.unmappableNotations = unmappableNotations;
        this.overrides = overrides;
        this.defaultCollations = defaultCollations;
        this.normalizers = normalizers;
    }

    public static TypeTable load(Path typesJson, Path overridesJson) {
        JsonNode types = Content.read(typesJson);

        Map<StandardType, String> collations = new LinkedHashMap<>();
        Map<StandardType, String> normalize = new LinkedHashMap<>();
        JsonNode standardTypes = Content.requireNode(types, "standard_types", typesJson.toString());
        standardTypes.fieldNames().forEachRemaining(wireName -> {
            StandardType type = StandardType.ofWireName(wireName);
            collations.put(type, standardTypes.get(wireName).path("default_collation").asText("n/a"));
            normalize.put(type, standardTypes.get(wireName).path("normalize").asText(""));
        });
        if (collations.size() != StandardType.values().length) {
            throw new IllegalStateException(
                    "types.json의 standard_types가 표준 타입 전체를 덮지 않는다: " + collations.keySet());
        }

        Map<String, StandardType> notations = new LinkedHashMap<>();
        JsonNode notationMapNode = Content.requireNode(types, "notation_map", typesJson.toString());
        notationMapNode.fieldNames().forEachRemaining(notation -> {
            if (!Content.isComment(notation)) {
                notations.put(notation, StandardType.ofWireName(notationMapNode.get(notation).asText()));
            }
        });

        Map<String, String> formats = new LinkedHashMap<>();
        JsonNode formatsNode = types.get("notation_formats");
        if (formatsNode != null) {
            formatsNode.fieldNames().forEachRemaining(notation -> {
                if (!Content.isComment(notation)) {
                    formats.put(notation, formatsNode.get(notation).asText());
                }
            });
        }

        Map<String, String> unmappable = new LinkedHashMap<>();
        JsonNode unmappableNode = types.get("unmappable_notations");
        if (unmappableNode != null) {
            unmappableNode.fieldNames().forEachRemaining(notation -> {
                if (!Content.isComment(notation)) {
                    unmappable.put(notation, unmappableNode.get(notation).asText());
                }
            });
        }

        Map<String, StandardType> overrideMap = new LinkedHashMap<>();
        JsonNode overridesRoot = Content.read(overridesJson);
        for (JsonNode override : Content.requireNode(overridesRoot, "overrides", overridesJson.toString())) {
            String where = Content.fileNameOf(overridesJson);
            String module = Content.requireText(override, "module", where);
            String field = Content.requireText(override, "field", where);
            // 근거 없는 개별 결정을 막는다. reason 없이 타입을 덮어쓰면 다음 사람이 판단할 수 없다.
            String reason = Content.requireText(override, "reason", where + " / " + module + "." + field);
            Objects.requireNonNull(reason);
            overrideMap.put(overrideKey(module, field),
                    StandardType.ofWireName(Content.requireText(override, "type", where)));
        }

        return new TypeTable(Content.ordered(notations), Content.ordered(formats), Content.ordered(unmappable),
                Content.ordered(overrideMap), Content.ordered(collations), Content.ordered(normalize));
    }

    private static String overrideKey(String moduleKey, String fieldName) {
        return moduleKey + "." + fieldName;
    }

    /**
     * 칸 하나의 표준 타입을 정한다. 개별 결정(type-overrides.json)이 매핑표보다 앞선다.
     *
     * @throws IllegalStateException 매핑표에도 개별 결정에도 없는 표기일 때. 빌드를 실패시키는 자리다
     */
    public StandardType resolve(String moduleKey, SourceSchema.SourceField field) {
        StandardType override = overrides.get(overrideKey(moduleKey, field.fieldName()));
        if (override != null) {
            return override;
        }
        StandardType mapped = notationMap.get(field.notation());
        if (mapped != null) {
            return mapped;
        }
        String hint = unmappableNotations.getOrDefault(field.notation(),
                "types.json의 notation_map에 이 표기가 없다");
        throw new IllegalStateException(
                "타입 표기를 표준 타입으로 매핑할 수 없다: 모듈 '" + moduleKey + "', 칸 '" + field.fieldName()
                        + "', 표기 '" + field.notation() + "'. " + hint
                        + " — types.json에 표기를 추가하거나 type-overrides.json에 근거와 함께 개별 결정을 적는다");
    }

    /**
     * 표기를 시각으로 읽을 때 쓸 형식 이름.
     *
     * <p>매핑에서 {@code time} 변환을 쓰지 않는 칸(= 장비 고유 필드로 남는 timestamp 칸)도
     * 타입대로 읽히게 하려고 둔다. 형식이 없으면 빈 문자열이다.
     */
    public String timeFormat(String notation) {
        return notationFormats.getOrDefault(notation, "");
    }

    /** 표준 타입의 기본 collation (미결정 I3의 결정: 타입이 기본값을 주고 필드 정의가 덮어쓴다). */
    public String defaultCollation(StandardType type) {
        return defaultCollations.get(type);
    }

    /**
     * 표준 타입의 저장 전 정규화 이름(예: {@code upper_ascii}). 없으면 빈 문자열.
     * 필드별로 덮어쓰는 콘텐츠는 아직 없어서 타입에서만 정한다.
     */
    public String normalize(StandardType type) {
        return normalizers.get(type);
    }

    /** 매핑표에 적힌 표기 목록. 테스트가 13가지 표기를 모두 덮는지 확인하는 데 쓴다. */
    public List<String> mappedNotations() {
        return List.copyOf(notationMap.keySet());
    }

    /** 매핑할 수 없다고 선언한 표기 목록. */
    public List<String> unmappableNotations() {
        return List.copyOf(unmappableNotations.keySet());
    }
}
