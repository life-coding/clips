package dev.clipsplatform.bootstrap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 일별 저장 사용량의 상태 표 목록은 코드가 아니라 저장 콘텐츠(storage.properties)에서 온다(R4-28, ADR-0009). */
class ClickHouseStorageUsageTest {

    @Test
    void stateTablesComeFromTheStorageLayout() {
        assertEquals(List.of("ddos_attack_state", "entity_seen_daily"), ClickHouseStorageUsage.stateTables(StorageLayout.load()),
                "제품 저장 배치의 공격 상태 표·개체 처음 본 날 표");
    }

    @Test
    void arrayParamQuotesValidNamesOnly() {
        assertEquals("['ddos_attack_state','entity_seen_daily']",
                ClickHouseStorageUsage.arrayParam(List.of("ddos_attack_state", "entity_seen_daily")));
        assertEquals("[]", ClickHouseStorageUsage.arrayParam(List.of()));
        assertThrows(IllegalArgumentException.class, () -> ClickHouseStorageUsage.arrayParam(List.of("x') OR 1=1 --")));
    }
}
