package dev.clipsplatform.schema;

import dev.clipsplatform.data.schema.suggest.content.Content;
import dev.clipsplatform.data.schema.suggest.content.SourceSchema;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * module-id 대장의 "코드 재사용 금지" (A8). 원천에서 지운 모듈은 대장에 retired로 남고 코드를 계속 묶는다.
 */
class ModuleIdLedgerTest {

    @TempDir
    Path dir;

    @Test
    @DisplayName("커밋된 대장: 지운 TG 모듈 29개가 retired로 남는다")
    void committedLedgerKeepsRetiredModules() {
        ModuleIdLedger ledger = TestSchema.registry().moduleIds();
        assertEquals(29, ledger.retired().size());
        ledger.retired().values().forEach(m -> assertEquals("TG", m.device(), m.toString()));
        assertTrue(ledger.retired().containsKey("tgFirewallAllow"));
        assertEquals(1020, ledger.retired().get("tgFirewallAllow").moduleId());
        assertFalse(ledger.moduleIds().containsKey("tgFirewallAllow"), "폐기 모듈은 활성 목록에 없다");
    }

    @Test
    @DisplayName("원천에서 사라진 모듈은 retired로 남고, 같은 번호의 새 모듈은 겹침으로 실패한다")
    void retiredCodeIsNotReused() throws IOException {
        Path ledgerFile = dir.resolve("module-id.json");
        Files.writeString(ledgerFile, """
                { "modules": [
                  { "module_id": 1020, "module": "oldAllow", "source_log_id": "1020", "device": "TG", "log_name": "옛 로그" },
                  { "module_id": 1000000, "module": "oldEvent", "source_log_id": "event", "device": "TG", "log_name": "옛 이벤트" }
                ] }
                """, StandardCharsets.UTF_8);

        ModuleIdLedger kept = ModuleIdLedger.loadAndFill(ledgerFile, source("""
                "newEvent": { "logId": "evt", "logName": "새 이벤트", "device": "NGFW", "fields": [] }
                """));
        assertEquals(2, kept.retired().size());
        assertEquals(1000001, kept.moduleId("newEvent"), "부여 블록의 다음 번호는 폐기 코드 뒤다");
        assertTrue(kept.changed(), "폐기 표시가 새로 붙었으므로 대장이 바뀐다");
        String json = Content.toJsonText(kept.toJson(source("""
                "newEvent": { "logId": "evt", "logName": "새 이벤트", "device": "NGFW", "fields": [] }
                """)));
        assertTrue(json.contains("\"retired\" : true") || json.contains("\"retired\": true"), json);

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> ModuleIdLedger.loadAndFill(ledgerFile,
                source("""
                        "newAllow": { "logId": "1020", "logName": "새 허용 로그", "device": "NGFW", "fields": [] }
                        """)));
        assertTrue(e.getMessage().contains("1020"), e.getMessage());
    }

    private SourceSchema source(String modules) throws IOException {
        Path file = dir.resolve("log-schema-" + System.nanoTime() + ".json");
        Files.writeString(file, "{" + modules + "}", StandardCharsets.UTF_8);
        return SourceSchema.load(file);
    }
}
