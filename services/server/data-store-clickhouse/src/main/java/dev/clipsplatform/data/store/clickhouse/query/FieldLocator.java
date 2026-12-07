package dev.clipsplatform.data.store.clickhouse.query;

import dev.clipsplatform.data.query.FieldUse;
import dev.clipsplatform.data.query.FieldValueType;
import dev.clipsplatform.data.query.fields.FieldType;
import dev.clipsplatform.data.query.fields.RuntimeDeviceField;
import dev.clipsplatform.data.query.fields.RuntimeFieldSource;
import dev.clipsplatform.data.query.fields.StringEquality;
import dev.clipsplatform.data.schema.FieldIds;
import dev.clipsplatform.data.schema.FieldIds.FieldMeta;
import dev.clipsplatform.data.schema.Modules;
import dev.clipsplatform.data.schema.Parsers;
import dev.clipsplatform.data.store.clickhouse.ddl.DeviceMap;
import dev.clipsplatform.data.store.clickhouse.ddl.EqualityKeys;
import dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout;
import dev.clipsplatform.data.store.clickhouse.ddl.StoredColumn;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 질의의 필드 이름 → 테이블 안에서 값이 있는 자리(컬럼 또는 Map 항목). 스키마 생성물과 {@link StorageLayout}에서 만든다.
 *
 * <p>이름 해석 순서는 schema/README.md §7과 같다: 공통·카테고리 필드(별칭은 원 필드로) &gt; 장비 고유 필드. 장비 고유
 * 칸은 질의 이름({@code Parsers.Column.queryName})으로 찾는다 — 공통 이름과 겹치는 칸은 {@code dev.<이름>}이라 둘이
 * 섞이지 않는다(A5). 장비 고유 이름은 모듈마다 타입이 다를 수 있으므로 자리가 여럿일 수 있다(타입별 Map). 같은 Map에
 * 타입이 둘인 경우(string과 country)는 {@code module_id} 조건으로 가른다.
 *
 * <p>실행 중 등록한 사용자 로그 유형(module_id 10억 이상)의 장비 칸은 {@link RuntimeFieldSource}에서 더한다(H13).
 * 빌드 표에 없는 이름에만 쓴다 — 빌드 칸과 이름이 같으면 같은 Map 키라 빌드 자리가 그 값도 찾는다.
 *
 * <p>스레드 안전하다. 빌드 부분은 불변이고, 실행 중 부분은 공급원 버전마다 새로 만들어 통째로 바꾼다.
 */
final class FieldLocator {

    /**
     * 값이 있는 자리 하나.
     *
     * @param column    컬럼 이름(Map이면 Map 컬럼)
     * @param key       Map 키(장비 칸 질의 이름). 컬럼이면 {@code null}
     * @param type      값 타입. 결과 행·비교 규칙의 기준이다
     * @param nullable  컬럼이 Nullable인가(값이 없을 수 있는가)
     * @param alias     테이블마다 상수인 ALIAS 컬럼인가
     * @param modules   이 자리에 해당하는 module_id. 비었으면 제한 없음
     * @param rule      문자열 같음 규칙({@link StringEquality}). 문자열이 아니면 쓰지 않는다
     * @param keyColumn 비교 키가 든 컬럼(키가 값과 다를 때만 값이 있다). Map이면 키 Map 컬럼. 키가 없으면 {@code null}
     */
    record Location(String column, String key, FieldValueType type, boolean nullable, boolean alias,
            List<Integer> modules, StringEquality rule, String keyColumn) {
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
    /** module_id → 장비 칸 질의 이름 → 값 타입(결과 행의 타입). */
    private final Map<Integer, Map<String, FieldValueType>> deviceTypes = new HashMap<>();
    /** 테이블 이름 → 카테고리. 실행 중 칸을 테이블에 놓을 때 쓴다. */
    private final Map<String, String> categoryByTable = new HashMap<>();
    private volatile RuntimeFieldSource runtime = RuntimeFieldSource.NONE;
    private final AtomicReference<RuntimeLayer> runtimeLayer = new AtomicReference<>();

    /** 실행 중 칸 한 판: 테이블 → 이름 → 자리, 모듈 → 이름 → 타입. */
    private record RuntimeLayer(long version, Map<String, Map<String, List<Location>>> byTable,
            Map<Long, Map<String, FieldValueType>> deviceTypes) {
    }

    FieldLocator(StorageLayout layout) {
        for (FieldMeta field : FieldIds.MODEL_FIELDS) {
            canonical.put(field.name(), field.name());
        }
        for (StorageLayout.Table table : layout.tables()) {
            categoryByTable.put(table.name(), table.category());
            Map<String, List<Location>> locations = new TreeMap<>();
            for (StoredColumn column : table.columns()) {
                switch (column.source()) {
                    case HEADER, FIELD -> {
                        FieldMeta meta = FieldIds.metaById(column.fieldId()).orElseThrow();
                        String keyColumn = table.keyColumn(column.name()).map(StoredColumn::name).orElse(null);
                        locations.put(column.name(), List.of(new Location(column.name(), null, valueType(meta.type()),
                                column.source() == StoredColumn.Source.FIELD, false, List.of(),
                                EqualityKeys.rule(column.name()), keyColumn)));
                    }
                    case ALIAS -> locations.put(column.name(), List.of(new Location(column.name(), null,
                            FieldValueType.STRING, false, true, List.of(), EqualityKeys.rule(column.name()), null)));
                    default -> {
                        // 멱등 키·Map·원본·비교 키는 이름으로 질의하지 않는다.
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
                    String name = column.queryName();
                    deviceTypes.computeIfAbsent(module.id(), k -> new HashMap<>()).put(name, valueType(column.type()));
                    if (locations.containsKey(name)) {
                        // StorageLayout이 이미 막는다(A5: 겹치는 칸은 dev.<이름>). 여기 오면 생성물이 어긋난 것이다.
                        throw new IllegalStateException("장비 칸 질의 이름이 컬럼과 겹친다: " + name);
                    }
                    devices.computeIfAbsent(name, k -> new LinkedHashMap<>())
                            .computeIfAbsent(DeviceMap.forType(column.type()), k -> new LinkedHashMap<>())
                            .computeIfAbsent(valueType(column.type()), k -> new ArrayList<>())
                            .add(module.id());
                }
            }
            for (Map.Entry<String, Map<DeviceMap, Map<FieldValueType, List<Integer>>>> device : devices.entrySet()) {
                StringEquality rule = EqualityKeys.rule(device.getKey());
                List<Location> list = new ArrayList<>();
                for (Map.Entry<DeviceMap, Map<FieldValueType, List<Integer>>> map : device.getValue().entrySet()) {
                    boolean split = map.getValue().size() > 1;
                    for (Map.Entry<FieldValueType, List<Integer>> type : map.getValue().entrySet()) {
                        String keyMap = switch (map.getKey()) {
                            case STR -> DeviceMap.STR_KEY_COLUMN;
                            case STR_LIST -> DeviceMap.STR_LIST_KEY_COLUMN;
                            default -> null;
                        };
                        if (keyMap != null && EqualityKeys.fold(rule, type.getKey()) == EqualityKeys.Fold.NONE) {
                            keyMap = null;
                        }
                        list.add(new Location(map.getKey().column(), device.getKey(), type.getKey(), true, false,
                                split ? type.getValue() : List.of(), rule, keyMap));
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
        List<Location> found = locations.get(canonical(name));
        if (found != null) {
            return found;
        }
        return runtime().byTable().getOrDefault(table, Map.of()).getOrDefault(name, List.of());
    }

    /** 장비 칸 값의 결과 타입. 모르면 빈 값. */
    Optional<FieldValueType> deviceType(int moduleId, String name) {
        Map<String, FieldValueType> types = deviceTypes.get(moduleId);
        if (types == null) {
            types = runtime().deviceTypes().get(Integer.toUnsignedLong(moduleId));
        }
        return types == null ? Optional.empty() : Optional.ofNullable(types.get(name));
    }

    /** 실행 중 칸 공급원을 정한다(설정 저장소가 엔진보다 늦게 열린다). */
    void useRuntime(RuntimeFieldSource source) {
        runtime = source;
        runtimeLayer.set(null);
    }

    private RuntimeLayer runtime() {
        RuntimeFieldSource source = runtime;
        long version = source.version();
        RuntimeLayer known = runtimeLayer.get();
        if (known != null && known.version() == version) {
            return known;
        }
        Map<String, Map<String, List<Location>>> tables = new HashMap<>();
        Map<Long, Map<String, FieldValueType>> types = new HashMap<>();
        Map<String, String> tableByCategory = new HashMap<>();
        categoryByTable.forEach((table, category) -> tableByCategory.put(category, table));
        Map<String, Map<String, List<Integer>>> modulesByName = new HashMap<>();
        for (RuntimeDeviceField field : source.deviceFields()) {
            String table = tableByCategory.get(field.category());
            // 사용자 칸은 ingest 변환기가 모두 문자열로 낸다(H11 BundleConverter). 다른 타입은 아직 자리를 정하지 않는다.
            if (table == null || field.type() != FieldType.STRING || byTable.get(table).containsKey(field.name())
                    || field.moduleId() > 0xFFFF_FFFFL) {
                continue;
            }
            types.computeIfAbsent(field.moduleId(), k -> new HashMap<>()).put(field.name(), FieldValueType.STRING);
            modulesByName.computeIfAbsent(table, k -> new HashMap<>())
                    .computeIfAbsent(field.name(), k -> new ArrayList<>()).add((int) field.moduleId());
        }
        modulesByName.forEach((table, names) -> {
            Map<String, List<Location>> locations = new HashMap<>();
            names.forEach((name, modules) -> {
                StringEquality rule = EqualityKeys.rule(name);
                String keyMap = EqualityKeys.fold(rule, FieldValueType.STRING) == EqualityKeys.Fold.NONE
                        ? null : DeviceMap.STR_KEY_COLUMN;
                // 모듈 조건을 건다: 같은 Map 키를 빌드 모듈이 다른 뜻으로 쓰지 않게(이름이 빌드 표에 없으니 대개 빈 결과다).
                locations.put(name, List.of(new Location(DeviceMap.STR.column(), name, FieldValueType.STRING, true,
                        false, modules, rule, keyMap)));
            });
            tables.put(table, Collections.unmodifiableMap(locations));
        });
        RuntimeLayer built = new RuntimeLayer(version, Collections.unmodifiableMap(tables),
                Collections.unmodifiableMap(types));
        runtimeLayer.set(built);
        return built;
    }

    /**
     * 필드별로 못 하는 쓰임(S3 {@code unsupportedFieldUses}). 한 컬럼으로 정렬·묶기·집계할 수 없는 이름이다:
     * 한 테이블 안에서 자리가 둘 이상(모듈마다 타입이 다른 장비 칸), 테이블마다 타입이 다름, 목록 값.
     * 키는 IR 이름 그대로(원 필드 이름). 별칭은 검증기가 원 필드로 풀어 본다.
     */
    Map<String, Set<String>> unsupportedFieldUses() {
        Map<String, Set<FieldValueType>> types = new TreeMap<>();
        Set<String> multi = new TreeSet<>();
        for (Map<String, List<Location>> table : byTable.values()) {
            for (Map.Entry<String, List<Location>> entry : table.entrySet()) {
                if (entry.getValue().size() > 1) {
                    multi.add(entry.getKey());
                }
                for (Location loc : entry.getValue()) {
                    FieldValueType t = loc.type() == FieldValueType.INT32 ? FieldValueType.INT64 : loc.type();
                    types.computeIfAbsent(entry.getKey(), k -> new TreeSet<>()).add(t);
                }
            }
        }
        Set<String> all = Set.of(FieldUse.SORT.irName(), FieldUse.DIMENSION.irName(), FieldUse.METRIC.irName());
        Map<String, Set<String>> out = new TreeMap<>();
        for (Map.Entry<String, Set<FieldValueType>> entry : types.entrySet()) {
            Set<FieldValueType> t = entry.getValue();
            boolean list = t.contains(FieldValueType.STRING_LIST) || t.contains(FieldValueType.INT64_LIST);
            if (multi.contains(entry.getKey()) || t.size() > 1 || list) {
                out.put(entry.getKey(), all);
            }
        }
        return out;
    }

    static FieldValueType valueType(FieldIds.FieldType type) {
        return EqualityKeys.valueType(type);
    }
}
