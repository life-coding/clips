package dev.clipsplatform.data.store.clickhouse.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.Capabilities;
import dev.clipsplatform.data.query.FieldUse;
import dev.clipsplatform.data.query.fields.FieldDefinition;
import dev.clipsplatform.data.query.fields.FieldType;
import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout;
import dev.clipsplatform.data.store.clickhouse.http.ClickHouseConnection;
import java.time.Duration;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** 필드별 미지원 신고(S3 {@code unsupportedFieldUses}). ClickHouse 없이 돈다(연결은 만들기만 하고 쓰지 않는다). */
class CapabilitiesTest {

    private static final Capabilities CAPABILITIES = new ClickHouseEngine(
            new ClickHouseConnection("http://127.0.0.1:1", "clips_f", "u", "p", Duration.ofSeconds(1),
                    Duration.ofSeconds(1)),
            StorageLayout.load()).capabilities();

    @Test
    void multiTypeAndListFieldsCannotBeSortedGroupedOrAggregated() {
        // 기대 집합을 손으로 적지 않는다: 레지스트리에서 타입이 둘 이상이거나 목록인 이름은 모두 신고되어야 한다.
        int checked = 0;
        for (FieldDefinition field : SchemaFieldRegistry.load().all()) {
            boolean multi = field.types().size() > 1;
            boolean list = field.types().contains(FieldType.STRING_LIST) || field.types().contains(FieldType.INT64_LIST);
            if (multi || list) {
                for (FieldUse use : FieldUse.values()) {
                    assertFalse(CAPABILITIES.supportsFieldUse(field.name(), use), field.name() + " " + use);
                }
                checked++;
            }
        }
        assertTrue(checked >= 4, "다중 타입 4개(A8에서 TG 모듈이 빠진 뒤) + 목록 칸이 있어야 한다: " + checked);
    }

    @Test
    void ordinaryFieldsAreNotRestricted() {
        for (String name : Set.of("src_ip", "action", "signature", "dev.attack_id", "bytes")) {
            for (FieldUse use : FieldUse.values()) {
                assertTrue(CAPABILITIES.supportsFieldUse(name, use), name + " " + use);
            }
        }
        assertEquals(Set.of("sort", "dimension", "metric"), CAPABILITIES.unsupportedFieldUses().get("reason"));
    }
}
