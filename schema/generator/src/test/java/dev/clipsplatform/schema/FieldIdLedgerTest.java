package dev.clipsplatform.schema;

import dev.clipsplatform.data.schema.suggest.content.Content;
import dev.clipsplatform.data.schema.suggest.content.StandardType;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * field_id 할당 대장 (A1 완료 기준 5: 대장이 있고 재실행해도 같은 값이 나온다).
 */
class FieldIdLedgerTest {

    @Test
    @DisplayName("같은 콘텐츠로 두 번 돌리면 같은 번호가 나온다")
    void allocationIsDeterministic() {
        Map<String, Integer> first = Registry.load(TestSchema.schemaDir()).fieldIds().assignedIds();
        Map<String, Integer> second = Registry.load(TestSchema.schemaDir()).fieldIds().assignedIds();
        assertEquals(first, second);
        assertTrue(first.size() > 900, "PoC 7개 모듈의 칸까지 번호가 붙어야 한다(A8 이후 983개): " + first.size());
    }

    @Test
    @DisplayName("커밋된 대장이 콘텐츠와 일치한다(번호가 밀리지 않았다)")
    void committedLedgerMatchesContent() {
        Registry registry = Registry.load(TestSchema.schemaDir());
        String regenerated = Content.toJsonText(registry.fieldIds().toJson());
        String committed = new String(readBytes(TestSchema.schemaDir().resolve("model/field-ids.json")),
                java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(committed, regenerated,
                "대장이 콘텐츠와 다르다. './gradlew :schema:generator:generate'로 다시 만들고 커밋한다");
    }

    @Test
    @DisplayName("번호는 0이 아니고 겹치지 않는다")
    void idsAreUniqueAndPositive() {
        Map<Integer, String> owners = new HashMap<>();
        TestSchema.registry().fieldIds().assignedIds().forEach((key, id) -> {
            assertTrue(id > 0, "field_id 0은 '미지정'이라 쓸 수 없다: " + key);
            assertNull(owners.put(id, key), "field_id가 겹친다: " + id + " (" + owners.get(id) + ", " + key + ")");
        });
    }

    @Test
    @DisplayName("계층마다 정해진 번호 블록 안에 있다")
    void idsStayInTheirBlocks() {
        Registry registry = TestSchema.registry();
        registry.model().commonFields().forEach(field -> {
            int id = registry.commonFieldId(field.name());
            assertTrue(id >= 1 && id <= 999, "공통 필드 '" + field.name() + "'의 번호가 블록 밖이다: " + id);
        });
        registry.model().categories().forEach(category -> category.fields().forEach(field -> {
            int id = registry.categoryFieldId(category.name(), field.name());
            assertTrue(id >= category.fieldIdFrom() && id <= category.fieldIdTo(),
                    "카테고리 필드 '" + category.name() + "." + field.name() + "'의 번호가 블록 밖이다: " + id);
        }));
        registry.resolvedModules().forEach(module -> module.columns().forEach(column ->
                assertTrue(column.fieldId() >= FieldIdLedger.DEVICE_BLOCK_FROM,
                        "장비 고유 필드 번호가 블록 밖이다: " + module.moduleKey()
                                + "." + column.source().uniqueName() + " → " + column.fieldId())));
    }

    @Test
    @DisplayName("같은 번호로 타입을 바꾸려 하면 실패한다")
    void typeChangeOnSameIdFails() {
        FieldIdLedger ledger = FieldIdLedger.load(TestSchema.schemaDir().resolve("model/field-ids.json"));
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> ledger.allocate("event_time", "common", StandardType.STRING, 1, 999));
        assertTrue(failure.getMessage().contains("타입이 바뀌었다"), failure.getMessage());
    }

    private static byte[] readBytes(java.nio.file.Path file) {
        try {
            return java.nio.file.Files.readAllBytes(file);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException("대장 파일 읽기 실패: " + file, e);
        }
    }
}
