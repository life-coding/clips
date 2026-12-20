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
    @DisplayName("이름 규칙(A9): 대문자·숫자·_·-, 글자로 시작·글자/숫자로 끝, 구분자 연속 금지, 2~32자, OTHER 예약")
    void rejectsNameAndCodeRuleViolations() throws IOException {
        for (String name : List.of("ngfw", "N", "A".repeat(33), "OTHER", "1NGFW", "_NGFW", "-NGFW",
                "NGFW_", "NGFW-", "MAIL__GW", "MAIL-_GW", "MAIL GW", "MAIL.GW", "MAIL/GW", "방화벽")) {
            String json = dictionary(entry(1, name, "x"), "");
            assertThrows(IllegalStateException.class, () -> load(json), name);
        }
        for (String entry : List.of(
                entry(1, "NGFW", "가".repeat(33)),
                entry(1, "NGFW", " "),
                entry(1000, "NGFW", "x"),
                entry(0, "NGFW", "x"))) {
            String json = dictionary(entry, "");
            assertThrows(IllegalStateException.class, () -> load(json), entry);
        }
    }

    @Test
    @DisplayName("이름 규칙(A9): 맞는 이름은 통과한다 — 내장 이름, 2자, 32자, - 와 _ 섞기, 숫자로 끝")
    void acceptsValidNames() throws IOException {
        for (String name : List.of("NGFW", "DDOS", "IPS", "SYSTEM", "ATP", "EPP", "WS", "A".repeat(32),
                "MAIL-GW", "MAIL_GW2", "WAF-V2_EDGE", "A1")) {
            DeviceTypes types = load(dictionary(entry(1, name, "x"), ""));
            assertEquals(name, types.all().get(0).name());
        }
        // 표시 이름은 자유 글자 32자(UTF-16 단위가 아니라 글자 수)
        load(dictionary(entry(1, "NGFW", "😀".repeat(32)), ""));
    }

    @Test
    @DisplayName("유일성(A9): - 와 _ 는 같은 글자로 본다 — MAIL-GW와 MAIL_GW는 겹친다")
    void separatorsAreEquivalentForUniqueness() throws IOException {
        String json = dictionary(entry(1, "MAIL-GW", "메일 게이트웨이") + "," + entry(2, "MAIL_GW", "메일"), "");
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> load(json));
        assertTrue(e.getMessage().contains("겹친다"), e.getMessage());
        assertEquals(DeviceTypes.uniquenessKey("mail-gw"), DeviceTypes.uniquenessKey("MAIL_GW"));
    }

    @Test
    @DisplayName("정규화(A9): 소문자 입력은 대문자로 저장 모양이 된다. 로케일과 무관하다")
    void normalizesInputToUppercase() {
        assertEquals("MAIL-GW", DeviceTypes.normalizeName(" mail-gw "));
        assertTrue(DeviceTypes.isValidName(DeviceTypes.normalizeName("waf_v2")));
        java.util.Locale saved = java.util.Locale.getDefault();
        try {
            java.util.Locale.setDefault(java.util.Locale.forLanguageTag("tr"));
            assertEquals("IPS", DeviceTypes.normalizeName("ips"), "터키어 로케일에서도 점 없는 I");
        } finally {
            java.util.Locale.setDefault(saved);
        }
        // OTHER는 정규화·구분자와 상관없이 예약어다
        assertEquals("OTHER", DeviceTypes.uniquenessKey("other"));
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

    private static String entry(int code, String name, String displayName) {
        return "{ \"code\": " + code + ", \"name\": \"" + name + "\", \"display_name\": \"" + displayName
                + "\", \"sort_order\": 10 }";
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
