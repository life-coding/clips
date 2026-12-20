package dev.clipsplatform.data.store.clickhouse.writer;

import dev.clipsplatform.data.schema.FieldIds;
import dev.clipsplatform.data.schema.Modules;
import dev.clipsplatform.data.schema.Parsers;
import dev.clipsplatform.data.query.FieldValueType;
import dev.clipsplatform.data.query.fields.StringEquality;
import dev.clipsplatform.data.store.clickhouse.ddl.DeviceMap;
import dev.clipsplatform.data.store.clickhouse.ddl.EqualityKeys;

/**
 * 장비 고유 field_id → (모듈, 칸 이름, Map). 스키마 생성물({@code Parsers})에서 만든다.
 *
 * <p>데이터 경로에서 field_id마다 찾으므로 박싱이 없는 배열 색인으로 둔다. 장비 고유 번호는
 * {@value #DEVICE_FROM}부터 모듈마다 1000칸 블록이라(schema/README.md §4) 배열은 수만 칸이다.
 *
 * <p>불변이고 스레드 안전하다.
 */
final class DeviceFields {

    /** 장비 고유 필드 번호 블록의 시작 (schema/model/field-ids.json {@code blocks.device_from}). */
    static final int DEVICE_FROM = 100_000;
    /** 배열 상한. 생성물이 이보다 큰 번호를 내면 만들 때 실패한다. */
    private static final int MAX_SPAN = 1 << 20;

    /**
     * @param name  Map 키. 칸의 질의 이름({@code Parsers.Column.queryName}, A5 — 겹치는 칸은 {@code dev.<이름>})
     * @param raw   true면 변환 실패 원문(device_raw)이고 {@code map}은 쓰지 않는다
     * @param type  칸의 표준 타입. raw면 STRING
     * @param rule  문자열 비교 규칙(EqualityKeys). 문자열이 아니면 쓰지 않는다
     * @param fold  비교 키 방식. {@code NONE}이면 키를 저장하지 않는다
     */
    record Slot(int moduleId, String name, DeviceMap map, FieldIds.FieldType type, boolean raw,
            StringEquality rule, EqualityKeys.Fold fold) {

        FieldValueType valueType() {
            return EqualityKeys.valueType(type);
        }
    }

    private final Slot[] slots;

    private DeviceFields(Slot[] slots) {
        this.slots = slots;
    }

    static DeviceFields fromSchema() {
        int max = DEVICE_FROM;
        for (Modules.Module module : Modules.MODULES) {
            for (Parsers.Column column : Parsers.columnsOf(module.id())) {
                max = Math.max(max, Math.max(column.fieldId(), column.rawFieldId()));
            }
        }
        if (max - DEVICE_FROM >= MAX_SPAN) {
            throw new IllegalStateException("장비 고유 field_id 범위가 너무 넓다: " + max);
        }
        Slot[] slots = new Slot[max - DEVICE_FROM + 1];
        for (Modules.Module module : Modules.MODULES) {
            for (Parsers.Column column : Parsers.columnsOf(module.id())) {
                // 매핑된 칸(mapped)은 공통·카테고리 필드로 옮겨지므로 장비 고유 번호로 오지 않는다. 그래도 오면
                // 그 이름으로 저장한다 — 값을 버리지 않는다.
                StringEquality rule = EqualityKeys.rule(column.queryName());
                FieldValueType valueType = EqualityKeys.valueType(column.type());
                // 매핑된 칸(mapped)은 공통·카테고리 필드로 옮겨져 장비 고유 이름으로 질의되지 않는다(이름이 별칭이면
                // 별칭이 이긴다). 비교 키를 두지 않는다 — Go writer(D1)와 같은 규칙이다(columns.json device_fields[].key).
                boolean text = !column.mapped() && (valueType == FieldValueType.STRING || valueType == FieldValueType.COUNTRY
                        || valueType == FieldValueType.STRING_LIST);
                put(slots, column.fieldId(), new Slot(module.id(), column.queryName(),
                        DeviceMap.forType(column.type()), column.type(), false, rule,
                        text ? EqualityKeys.fold(rule, valueType) : EqualityKeys.Fold.NONE));
                if (column.rawFieldId() > 0) {
                    put(slots, column.rawFieldId(), new Slot(module.id(), column.queryName(), null,
                            FieldIds.FieldType.STRING, true, rule, EqualityKeys.Fold.NONE));
                }
            }
        }
        return new DeviceFields(slots);
    }

    private static void put(Slot[] slots, int fieldId, Slot slot) {
        if (fieldId < DEVICE_FROM) {
            throw new IllegalStateException("장비 고유 번호 블록 밖: " + fieldId);
        }
        if (slots[fieldId - DEVICE_FROM] != null) {
            throw new IllegalStateException("field_id가 겹친다: " + fieldId);
        }
        slots[fieldId - DEVICE_FROM] = slot;
    }

    /** @return 없으면 {@code null} (데이터 경로라 Optional을 만들지 않는다) */
    Slot slot(int fieldId) {
        int index = fieldId - DEVICE_FROM;
        return index >= 0 && index < slots.length ? slots[index] : null;
    }
}
