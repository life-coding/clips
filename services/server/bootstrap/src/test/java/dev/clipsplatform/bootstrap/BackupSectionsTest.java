package dev.clipsplatform.bootstrap;

// 설정 백업 범위 목록(BackupAssembly.sections)의 이름·순서·모양 (OP2, J42 후속 — 저장된 검색을 넣었다). DB 없이 본다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.platform.backup.BackupSection;
import dev.clipsplatform.platform.backup.BackupTable;
import java.time.Clock;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class BackupSectionsTest {

    @Test
    @DisplayName("범위는 아래 계층 먼저이고 저장된 검색(data)은 전송 뒤·보고서(app) 앞이다")
    void orderAndNames() {
        List<BackupSection> sections = BackupAssembly.sections(Clock.systemUTC());
        assertEquals(List.of("iam", "device", "ingest-config", "alerting", "forwarding", "saved-search", "report"),
                sections.stream().map(BackupSection::name).toList());
        for (BackupSection section : sections) {
            assertTrue(BackupSection.NAME.matcher(section.name()).matches(), section.name());
            assertTrue(BackupSection.QUALIFIED.matcher(section.historyTable()).matches(), section.historyTable());
            for (BackupTable table : section.tables()) {
                assertTrue(BackupSection.QUALIFIED.matcher(table.name()).matches(), table.name());
            }
        }
    }

    @Test
    @DisplayName("저장된 검색 범위: data.saved_search 하나, 비밀 칸 없음, 이력 표는 data.query_schema_history")
    void savedSearchSection() {
        BackupSection saved = BackupAssembly.sections(Clock.systemUTC()).stream()
                .filter(section -> section.name().equals("saved-search")).findFirst().orElseThrow();
        assertEquals("data.query_schema_history", saved.historyTable());
        assertEquals(List.of(BackupTable.of("data.saved_search")), saved.tables());
    }
}
