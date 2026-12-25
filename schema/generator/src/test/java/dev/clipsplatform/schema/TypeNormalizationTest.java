package dev.clipsplatform.schema;

import dev.clipsplatform.data.schema.suggest.content.SourceSchema;
import dev.clipsplatform.data.schema.suggest.content.StandardType;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 타입 표준화 (A1 산출물 §1, 완료 기준 4).
 *
 * <p>원천의 타입 표기는 13가지다. 전부 표준 타입으로 매핑되거나, 매핑할 수 없다고 선언된 뒤
 * 개별 결정(type-overrides.json)으로 덮여야 한다. 그러지 않으면 빌드가 실패한다.
 */
class TypeNormalizationTest {

    @Test
    @DisplayName("원천 130개 모듈의 모든 칸이 표준 타입으로 해석된다")
    void everySourceFieldResolves() {
        Registry registry = TestSchema.registry();
        SourceSchema source = registry.source();
        int fieldCount = 0;
        for (var module : source.modules().entrySet()) {
            for (SourceSchema.SourceField field : module.getValue().fields()) {
                // 해석에 실패하면 예외가 난다. 레지스트리 로딩이 이미 전체를 돌지만,
                // 이 테스트가 실패 자리를 분명히 보여 준다.
                registry.types().resolve(module.getKey(), field);
                fieldCount++;
            }
        }
        assertEquals(3909, fieldCount, "원천의 칸 수가 바뀌었다. 표준화 대상이 달라졌는지 확인한다");
    }

    @Test
    @DisplayName("원천에 쓰인 13가지 표기가 매핑표나 개별 결정으로 모두 덮인다")
    void allThirteenNotationsAreCovered() {
        Registry registry = TestSchema.registry();
        Set<String> notations = new LinkedHashSet<>();
        registry.source().modules().forEach((key, module) ->
                module.fields().forEach(field -> notations.add(field.notation())));

        assertEquals(13, notations.size(), "원천의 타입 표기 수가 13가지에서 바뀌었다: " + notations);

        Set<String> mapped = new LinkedHashSet<>(registry.types().mappedNotations());
        Set<String> unmappable = new LinkedHashSet<>(registry.types().unmappableNotations());
        for (String notation : notations) {
            assertTrue(mapped.contains(notation) || unmappable.contains(notation),
                    "표기 '" + notation + "'이 types.json에 없다");
        }
        assertEquals(Set.of("유형"), unmappable,
                "매핑할 수 없다고 선언한 표기가 바뀌었다. 바뀌면 개별 결정도 함께 본다");
    }

    @Test
    @DisplayName("매핑표에 없는 표기는 조용히 string이 되지 않고 빌드를 실패시킨다")
    void unknownNotationFails() {
        SourceSchema.SourceField field = new SourceSchema.SourceField(
                0, "data", "mystery", "mystery", "정체불명", "", "알 수 없는 표기", "",
                Optional.empty(), "");
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> TestSchema.registry().types().resolve("가짜모듈", field));
        assertTrue(failure.getMessage().contains("표준 타입으로 매핑할 수 없다"), failure.getMessage());
        assertTrue(failure.getMessage().contains("mystery"), failure.getMessage());
    }

    @Test
    @DisplayName("'유형' 표기는 개별 결정이 있어야만 해석된다")
    void unmappableNotationNeedsOverride() {
        Registry registry = TestSchema.registry();
        // 개별 결정이 있는 쪽: 해석된다.
        SourceSchema.SourceModule module = registry.source().module("ipsec_vpn_state");
        SourceSchema.SourceField typeField = module.field("type").orElseThrow();
        assertEquals("유형", typeField.notation());
        assertEquals(StandardType.INT32, registry.types().resolve("ipsec_vpn_state", typeField));

        // 같은 표기를 쓰는 다른 모듈을 가정하면: 실패한다.
        assertThrows(IllegalStateException.class,
                () -> registry.types().resolve("개별결정없는모듈", typeField));
    }

    @Test
    @DisplayName("searchIndex가 빈 칸도 이름으로 질의할 수 있다")
    void emptySearchIndexDoesNotHideField() {
        Registry registry = TestSchema.registry();
        long emptyAcrossSource = registry.source().modules().values().stream()
                .flatMap(module -> module.fields().stream())
                .filter(field -> field.searchIndex().isBlank())
                .count();
        assertEquals(414, emptyAcrossSource,
                "searchIndex가 빈 칸 수가 바뀌었다. schema/README.md의 설명도 함께 고친다");

        // PoC 모듈에서 searchIndex가 빈 칸은 매핑되었거나 원래 이름으로 남아 있어야 한다.
        for (Registry.ResolvedModule module : registry.resolvedModules()) {
            for (Registry.ResolvedColumn column : module.columns()) {
                if (!column.source().searchIndex().isBlank()) {
                    continue;
                }
                assertFalse(column.source().uniqueName().isBlank(),
                        "이름이 없는 칸은 질의할 수 없다: " + module.moduleKey());
                assertTrue(column.fieldId() > 0,
                        "searchIndex가 비어도 field_id는 있어야 한다: " + module.moduleKey()
                                + "." + column.source().uniqueName());
            }
        }
    }
}
