package dev.clipsplatform.schema.suggest;

import dev.clipsplatform.data.schema.suggest.BoundedJson;
import dev.clipsplatform.data.schema.suggest.FieldInput;
import dev.clipsplatform.data.schema.suggest.InputLimits;
import dev.clipsplatform.data.schema.suggest.ModuleInput;
import dev.clipsplatform.data.schema.suggest.NameTokens;
import dev.clipsplatform.data.schema.suggest.ValueShape;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 입력은 적대적이라고 가정한다 (작업 A7 완료 기준, docs/coding-rules.md §3.1): 크기·칸 수·길이 상한, 경로 조작 방지,
 * 보고서 표를 깨는 이름.
 */
class HostileInputTest {

    private static FieldInput named(int column, String name) {
        return new FieldInput(column, name, "", "", "", Optional.empty(), "", Optional.empty());
    }

    @Test
    void 경로를_바꾸는_모듈_키를_거절한다() {
        for (String key : List.of("../escape", "a/b", "a\\b", "C:evil", ".hidden", "..", "", " lead", "tab\tkey",
                "nul\u0000")) {
            assertFalse(ModuleInput.isSafeKey(key), key);
            assertThrows(IllegalArgumentException.class, () -> new ModuleInput(key, "", "", List.of()));
        }
        assertTrue(ModuleInput.isSafeKey("Global System Quarantine_Block"), "원천에 있는 공백 키는 받는다");
        assertTrue(ModuleInput.isSafeKey("Anti-Spoofing_Protection_DNS_Status"));
    }

    @Test
    void 출력_디렉터리_밖의_파일_이름을_거절한다(@TempDir Path dir) {
        assertThrows(IllegalArgumentException.class, () -> MappingDraftMain.resolveInside(dir, "../x.json"));
        assertThrows(IllegalArgumentException.class, () -> MappingDraftMain.resolveInside(dir, "sub/x.json"));
        assertEquals(dir.resolve("ok.json"), MappingDraftMain.resolveInside(dir, "ok.json"));
    }

    @Test
    void 칸_수_상한을_넘으면_거절한다() {
        List<FieldInput> fields = new ArrayList<>();
        for (int i = 0; i <= InputLimits.MAX_FIELDS_PER_MODULE; i++) {
            fields.add(named(i, "f" + i));
        }
        assertThrows(IllegalArgumentException.class, () -> new ModuleInput("big", "", "", fields));
    }

    @Test
    void 길이_상한을_넘는_문자열과_겹치는_칸_이름을_거절한다() {
        String longName = "a".repeat(InputLimits.MAX_NAME_CHARS + 1);
        assertThrows(IllegalArgumentException.class, () -> named(0, longName));
        String longText = "x".repeat(InputLimits.MAX_TEXT_CHARS + 1);
        assertThrows(IllegalArgumentException.class, () -> new FieldInput(0, "n", "", "", "", Optional.empty(),
                longText, Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new FieldInput(0, "n", "", "", "", Optional.empty(), "",
                Optional.of(longText)));
        assertThrows(IllegalArgumentException.class, () -> new ModuleInput("dup", "", "",
                List.of(named(0, "same"), named(1, "same"))));
    }

    @Test
    void 크기_상한을_넘는_JSON_파일을_읽지_않는다(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("big.json");
        Files.writeString(file, "{\"a\":\"" + "x".repeat(2048) + "\"}", StandardCharsets.UTF_8);
        assertThrows(IllegalStateException.class, () -> BoundedJson.read(file, 1024));
    }

    @Test
    void 깊이_상한을_넘는_JSON을_거절한다() {
        String deep = "{\"a\":".repeat(100) + "1" + "}".repeat(100);
        assertThrows(IllegalStateException.class,
                () -> BoundedJson.parse(deep.getBytes(StandardCharsets.UTF_8), "test"));
    }

    @Test
    void 보고서_표를_깨는_문자를_이스케이프한다() {
        String cell = ReportWriter.cell("a|b\nc<script>`x`");
        assertFalse(cell.contains("\n"));
        assertFalse(cell.contains("<script>"));
        assertTrue(cell.contains("\\|"));
        assertEquals("a\\|b", ReportWriter.code("a|b"));
        assertEquals("`src_ip`", ReportWriter.code("src_ip"));
    }

    @Test
    void example_모양을_문자_단위로_가린다() {
        assertEquals(ValueShape.IPV4, ValueShape.of("192.168.0.1"));
        assertEquals(ValueShape.TEXT, ValueShape.of("999.1.1.1.1"));
        assertEquals(ValueShape.IPV6, ValueShape.of("2001:db8::1"));
        assertEquals(ValueShape.MAC, ValueShape.of("00:1a:2b:3c:4d:5e"));
        assertEquals(ValueShape.COUNTRY, ValueShape.of("KR"));
        assertEquals(ValueShape.DATE8, ValueShape.of("20251024"));
        assertEquals(ValueShape.CLOCK, ValueShape.of("15:30:12"));
        assertEquals(ValueShape.EPOCH_S, ValueShape.of("1761287412"));
        assertEquals(ValueShape.EPOCH_MS, ValueShape.of("1761287412123"));
        assertEquals(ValueShape.BASIC_ISO_MS, ValueShape.of("20251024T153012.123"));
        assertEquals(ValueShape.DECIMAL, ValueShape.of("12.5"));
        assertEquals(ValueShape.MD5, ValueShape.of("d41d8cd98f00b204e9800998ecf8427e"));
        assertEquals(ValueShape.INTEGER, ValueShape.of("99999999999999999999999999"), "넘치는 숫자도 예외 없이 모양만 본다");
        assertEquals(ValueShape.EMPTY, ValueShape.of("   "));
    }

    @Test
    void 정규화_이름은_영숫자_토큰만_남긴다() {
        assertEquals(List.of("src", "ip"), NameTokens.split("srcIp"));
        assertEquals("unknown_x", NameTokens.snake("../Unknown$X"));
        assertEquals("", NameTokens.snake("한글만"));
    }
}
