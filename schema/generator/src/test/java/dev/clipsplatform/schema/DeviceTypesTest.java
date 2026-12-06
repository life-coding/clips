package dev.clipsplatform.schema;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 장비 유형 사전의 코드·이름 규칙 (A8). 코드는 재사용하지 않고, 지운 코드는 {@code retired_codes}에 남는다.
 * 규칙이 실제로 거절하는지를 본다 — 통과만 보면 검사가 빠져도 모른다.
 */
class DeviceTypesTest {

    @TempDir
    Path dir;

    @Test
    @DisplayName("커밋된 사전: 장비 유형 6개, 폐기 코드 2·3·6, 이름은 사용자 결정(2026-12-06)대로다")
    void committedDictionary() {
        DeviceTypes types = TestSchema.registry().deviceTypes();
        assertEquals(List.of("NGFW", "DDOS", "IPS", "SYSTEM", "ATP", "EPP"),
                types.all().stream().map(DeviceTypes.DeviceType::name).toList());
        assertEquals(List.of(1, 4, 5, 7, 8, 9), types.all().stream().map(DeviceTypes.DeviceType::code).toList());
        assertEquals(List.of(2, 3, 6), types.retired().stream().map(DeviceTypes.RetiredCode::code).toList());
        types.retired().forEach(r -> assertTrue(!r.reason().isBlank(), "폐기 이유: " + r));
    }

    @Test
    @DisplayName("폐기 기록을 지우면(빈 코드가 생기면) 실패한다")
    void rejectsGapWhenRetiredRecordIsDropped() throws IOException {
        String json = dictionary("""
                { "code": 1, "name": "NGFW", "display_name": "방화벽", "sort_order": 10 },
                { "code": 3, "name": "IPS", "display_name": "침입방지", "sort_order": 20 }
                """, "");
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> load(json));
        assertTrue(e.getMessage().contains("코드 2"), e.getMessage());
    }

    @Test
    @DisplayName("폐기 코드를 다시 쓰면 실패한다")
    void rejectsReuseOfRetiredCode() throws IOException {
        String json = dictionary("""
                { "code": 1, "name": "NGFW", "display_name": "방화벽", "sort_order": 10 },
                { "code": 2, "name": "WAF", "display_name": "웹 방화벽", "sort_order": 20 }
                """, """
                { "code": 2, "name": "NGFW_C", "reason": "옛 장비" }
                """);
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> load(json));
        assertTrue(e.getMessage().contains("두 번"), e.getMessage());
    }

    @Test
    @DisplayName("폐기 코드에는 이유가 있어야 한다")
    void rejectsRetiredCodeWithoutReason() throws IOException {
        String json = dictionary("""
                { "code": 1, "name": "NGFW", "display_name": "방화벽", "sort_order": 10 }
                """, """
                { "code": 2, "name": "NGFW_C", "reason": " " }
                """);
        assertThrows(IllegalStateException.class, () -> load(json));
    }

    @Test
    @DisplayName("이름 규칙: 대문자 식별자 2~16자, OTHER 예약, 표시 이름 32자 이하, 내장 코드 999 이하")
    void rejectsNameAndCodeRuleViolations() throws IOException {
        for (String entry : List.of(
                "{ \"code\": 1, \"name\": \"ngfw\", \"display_name\": \"x\", \"sort_order\": 10 }",
                "{ \"code\": 1, \"name\": \"N\", \"display_name\": \"x\", \"sort_order\": 10 }",
                "{ \"code\": 1, \"name\": \"ABCDEFGHIJKLMNOPQ\", \"display_name\": \"x\", \"sort_order\": 10 }",
                "{ \"code\": 1, \"name\": \"OTHER\", \"display_name\": \"x\", \"sort_order\": 10 }",
                "{ \"code\": 1, \"name\": \"NGFW\", \"display_name\": \"" + "가".repeat(33) + "\", \"sort_order\": 10 }",
                "{ \"code\": 1000, \"name\": \"NGFW\", \"display_name\": \"x\", \"sort_order\": 10 }",
                "{ \"code\": 0, \"name\": \"NGFW\", \"display_name\": \"x\", \"sort_order\": 10 }")) {
            String json = dictionary(entry, "");
            assertThrows(IllegalStateException.class, () -> load(json), entry);
        }
    }

    @Test
    @DisplayName("코드를 끝에 붙이면 통과한다")
    void acceptsAppendedCode() throws IOException {
        DeviceTypes types = load(dictionary("""
                { "code": 1, "name": "NGFW", "display_name": "방화벽", "sort_order": 10 },
                { "code": 3, "name": "WAF", "display_name": "웹 방화벽", "sort_order": 20 }
                """, """
                { "code": 2, "name": "NGFW_C", "reason": "옛 장비" }
                """));
        assertEquals(2, types.all().size());
    }

    private static String dictionary(String deviceTypes, String retiredCodes) {
        return "{ \"version\": 1, \"device_types\": [" + deviceTypes + "], \"retired_codes\": [" + retiredCodes + "] }";
    }

    private DeviceTypes load(String json) throws IOException {
        Path file = dir.resolve("device-type.json");
        Files.writeString(file, json, StandardCharsets.UTF_8);
        return DeviceTypes.load(file);
    }
}
