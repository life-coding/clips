package dev.clipsplatform.data.store.clickhouse.query;

import dev.clipsplatform.data.query.FieldValueType;
import dev.clipsplatform.data.schema.FieldIds;
import dev.clipsplatform.data.schema.FieldIds.FieldMeta;
import dev.clipsplatform.data.schema.Modules;
import dev.clipsplatform.data.schema.Parsers;
import dev.clipsplatform.data.store.clickhouse.ddl.DeviceMap;
import dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout;
import dev.clipsplatform.data.store.clickhouse.ddl.StoredColumn;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * 질의의 필드 이름 → 테이블 안에서 값이 있는 자리(컬럼 또는 Map 항목). 스키마 생성물과 {@link StorageLayout}에서 만든다.
 *
 * <p>이름 해석 순서는 schema/README.md §7과 같다: 공통·카테고리 필드(별칭은 원 필드로) &gt; 장비 고유 필드.
 * 장비 고유 이름은 모듈마다 타입이 다를 수 있으므로 자리가 여럿일 수 있다(타입별 Map). 같은 Map에 타입이 둘인
 * 경우(string과 country)는 {@code module_id} 조건으로 가른다.
 *
 * <p>불변이고 스레드 안전하다.
 */
final class FieldLocator {

    /**
     * 값이 있는 자리 하나.
     *
     * @param column  컬럼 이름(Map이면 Map 컬럼)
     * @param key     Map 키(장비 칸 이름). 컬럼이면 {@code null}
     * @param type    값 타입. 결과 행·비교 규칙의 기준이다
     * @param nullable 컬럼이 Nullable인가(값이 없을 수 있는가)
     * @param alias   테이블마다 상수인 ALIAS 컬럼인가
     * @param modules 이 자리에 해당하는 module_id. 비었으면 제한 없음
     */
    record Location(String column, String key, FieldValueType type, boolean nullable, boolean alias,
            List<Integer> modules) {
        Location {
            modules = List.copyOf(modules);
        }

        boolean isMap() {
            return key != null;
        }
    }

    private final Map<String, String> canonical = new HashMap<>();
    /** 테이블 이름 → 필드 이름 → 자리. */
    private final Map<String, Map<String, List<Location>>> byTable = new LinkedHashMap<>();
    /** module_id → 장비 칸 이름 → 값 타입(결과 행의 타입). */
    private final Map<Integer, Map<String, FieldValueType>> deviceTypes = new HashMap<>();

    FieldLocator(StorageLayout layout) {
        for (FieldMeta field : FieldIds.MODEL_FIELDS) {
            canonical.put(field.name(), field.name());
        }
        for (StorageLayout.Table table : layout.tables()) {
            Map<String, List<Location>> locations = new TreeMap<>();
            for (StoredColumn column : table.columns()) {
                switch (column.source()) {
                    case HEADER, FIELD -> {
                        FieldMeta meta = FieldIds.metaById(column.fieldId()).orElseThrow();
                        locations.put(column.name(), List.of(new Location(column.name(), null, valueType(meta.type()),
                                column.source() == StoredColumn.Source.FIELD, false, List.of())));
                    }
                    case ALIAS -> locations.put(column.name(), List.of(new Location(column.name(), null,
                            FieldValueType.STRING, false, true, List.of())));
                    default -> {
                        // 멱등 키·Map·원본은 이름으로 질의하지 않는다.
                    }
                }
            }
            Map<String, Map<DeviceMap, Map<FieldValueType, List<Integer>>>> devices = new TreeMap<>();
            for (Modules.Module module : Modules.MODULES) {
                if (!module.category().equals(table.category())) {
                    continue;
                }
                for (Parsers.Column column : Parsers.columnsOf(module.id())) {
                    if (column.mapped()) {
                        continue;
                    }
                    deviceTypes.computeIfAbsent(module.id(), k -> new HashMap<>())
                            .put(column.name(), valueType(column.type()));
                    if (locations.containsKey(column.name())) {
                        continue; // 가려지는 이름: 컬럼이 이긴다.
                    }
                    devices.computeIfAbsent(column.name(), k -> new LinkedHashMap<>())
                            .computeIfAbsent(DeviceMap.forType(column.type()), k -> new LinkedHashMap<>())
                            .computeIfAbsent(valueType(column.type()), k -> new ArrayList<>())
                            .add(module.id());
                }
            }
            for (Map.Entry<String, Map<DeviceMap, Map<FieldValueType, List<Integer>>>> device : devices.entrySet()) {
                List<Location> list = new ArrayList<>();
                for (Map.Entry<DeviceMap, Map<FieldValueType, List<Integer>>> map : device.getValue().entrySet()) {
                    boolean split = map.getValue().size() > 1;
                    for (Map.Entry<FieldValueType, List<Integer>> type : map.getValue().entrySet()) {
                        list.add(new Location(map.getKey().column(), device.getKey(), type.getKey(), true, false,
                                split ? type.getValue() : List.of()));
                    }
                }
                locations.put(device.getKey(), List.copyOf(list));
            }
            byTable.put(table.name(), Collections.unmodifiableMap(locations));
        }
    }

    /** 별칭이면 원 필드 이름으로, 아니면 그대로. */
    String canonical(String name) {
        String known = canonical.get(name);
        if (known != null) {
            return known;
        }
        return FieldIds.idByName(name).flatMap(FieldIds::metaById).map(FieldMeta::name).orElse(name);
    }

    /** 테이블 안의 자리. 없으면 빈 목록(그 테이블의 모든 행에서 값이 없다). */
    List<Location> locate(String table, String name) {
        Map<String, List<Location>> locations = byTable.get(table);
        if (locations == null) {
            throw new IllegalArgumentException("모르는 테이블: " + table);
        }
        return locations.getOrDefault(canonical(name), List.of());
    }

    /** 테이블에서 이름으로 질의할 수 있는 모든 이름. */
    Map<String, List<Location>> all(String table) {
        return byTable.get(table);
    }

    /** 장비 칸 값의 결과 타입. 모르면 빈 값. */
    Optional<FieldValueType> deviceType(int moduleId, String name) {
        Map<String, FieldValueType> types = deviceTypes.get(moduleId);
        return types == null ? Optional.empty() : Optional.ofNullable(types.get(name));
    }

    static FieldValueType valueType(FieldIds.FieldType type) {
        return switch (type) {
            case STRING -> FieldValueType.STRING;
            case INT32 -> FieldValueType.INT32;
            case INT64 -> FieldValueType.INT64;
            case DOUBLE -> FieldValueType.DOUBLE;
            case BOOL -> FieldValueType.BOOL;
            case IP -> FieldValueType.IP;
            case COUNTRY -> FieldValueType.COUNTRY;
            case TIMESTAMP -> FieldValueType.TIMESTAMP;
            case STRING_LIST -> FieldValueType.STRING_LIST;
            case INT64_LIST -> FieldValueType.INT64_LIST;
        };
    }
}
