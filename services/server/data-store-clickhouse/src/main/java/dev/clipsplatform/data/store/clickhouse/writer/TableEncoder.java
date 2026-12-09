package dev.clipsplatform.data.store.clickhouse.writer;

import dev.clipsplatform.data.schema.FieldIds;
import dev.clipsplatform.data.schema.FieldIds.FieldMeta;
import dev.clipsplatform.data.store.FieldCursor;
import dev.clipsplatform.data.store.FieldType;
import dev.clipsplatform.data.store.StoredRecord;
import dev.clipsplatform.data.query.FieldValueType;
import dev.clipsplatform.data.query.fields.StringEquality;
import dev.clipsplatform.data.store.clickhouse.ddl.DeviceMap;
import dev.clipsplatform.data.store.clickhouse.ddl.EqualityKeys;
import dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout;
import dev.clipsplatform.data.store.clickhouse.ddl.StoredColumn;
import dev.clipsplatform.data.store.clickhouse.http.RowBinaryBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 원본 테이블 하나에 넣을 행을 RowBinary로 쌓는다.
 *
 * <p>컬럼 순서와 값의 출처는 {@link StorageLayout.Table}(DDL과 같은 출처)에서 온다. 손으로 적은 컬럼 목록이 없다.
 *
 * <p>데이터 경로다. 레코드마다 객체를 만들지 않는다: 공통·카테고리 필드 값은 재사용하는 스크래치 버퍼에 RowBinary로
 * 미리 써 두고 위치만 기억하며, 장비 고유 필드는 Map 컬럼마다의 재사용 버퍼에 쌓는다.
 *
 * <p>스레드 안전하지 않다. writer 스레드 하나가 쓴다.
 */
final class TableEncoder {

    /** 거절 이유. {@code RejectedRecord.reason}에 그대로 들어간다(비밀정보·값을 담지 않는다). */
    static final String FIELD_TYPE_MISMATCH = "field_type_mismatch";
    static final String UNKNOWN_FIELD = "unknown_field";
    static final String DUPLICATE_FIELD = "duplicate_field";
    static final String EVENT_TIME_OUT_OF_RANGE = "event_time_out_of_range";
    static final String BAD_IP_LENGTH = "bad_ip_length";
    static final String INT32_OVERFLOW = "int32_overflow";

    private final StorageLayout.Table table;
    private final DeviceFields devices;
    private final String insertSql;
    private final StoredColumn[] columns;
    /** field_id → FIELD 컬럼의 슬롯 번호. 없으면 -1. 공통·카테고리 field_id는 {@link DeviceFields#DEVICE_FROM} 아래다. */
    private final int[] slotByFieldId;
    private final FieldIds.FieldType[] slotTypes;
    /** 슬롯의 비교 키 규칙. 키 컬럼이 없으면 {@code null}. */
    private final StringEquality[] slotRules;
    private final EqualityKeys.Fold[] slotFolds;
    private final long maxFutureSkewMicros;
    private final long retentionMicros;

    // 레코드 하나 동안만 쓰는 재사용 상태.
    private final RowBinaryBuffer scratch = new RowBinaryBuffer(4096);
    private final int[] slotStart;
    private final int[] slotEnd;
    /** 비교 키(값과 다를 때만). 없으면 -1. */
    private final int[] keyStart;
    private final int[] keyEnd;
    private final RowBinaryBuffer strKeyMap = new RowBinaryBuffer(256);
    private int strKeyCount;
    private final RowBinaryBuffer strListKeyMap = new RowBinaryBuffer(256);
    private int strListKeyCount;
    private final RowBinaryBuffer[] maps = new RowBinaryBuffer[DeviceMap.values().length];
    private final int[] mapCounts = new int[DeviceMap.values().length];
    private final RowBinaryBuffer rawMap = new RowBinaryBuffer(256);
    private int rawMapCount;

    /** 이 테이블의 배치 버퍼. */
    final RowBinaryBuffer rows = new RowBinaryBuffer(1 << 20);
    int rowCount;
    long firstOffset = -1;
    long lastOffset = -1;

    TableEncoder(StorageLayout.Table table, DeviceFields devices, long maxFutureSkewMicros) {
        this.table = table;
        this.devices = devices;
        this.maxFutureSkewMicros = maxFutureSkewMicros;
        this.retentionMicros = table.retentionDays() * 86_400_000_000L;
        List<StoredColumn> insertable = table.columns().stream().filter(StoredColumn::insertable).toList();
        this.columns = insertable.toArray(new StoredColumn[0]);
        this.slotByFieldId = new int[DeviceFields.DEVICE_FROM];
        Arrays.fill(slotByFieldId, -1);
        List<FieldIds.FieldType> types = new ArrayList<>();
        List<StringEquality> rules = new ArrayList<>();
        List<EqualityKeys.Fold> folds = new ArrayList<>();
        for (StoredColumn column : insertable) {
            if (column.source() == StoredColumn.Source.FIELD) {
                FieldMeta meta = FieldIds.metaById(column.fieldId()).orElseThrow();
                slotByFieldId[column.fieldId()] = types.size();
                types.add(meta.type());
                boolean keyed = table.keyColumn(column.name()).isPresent();
                StringEquality rule = EqualityKeys.rule(meta.name());
                rules.add(keyed ? rule : null);
                folds.add(keyed ? EqualityKeys.fold(rule, EqualityKeys.valueType(meta.type())) : EqualityKeys.Fold.NONE);
            }
        }
        this.slotTypes = types.toArray(new FieldIds.FieldType[0]);
        this.slotRules = rules.toArray(new StringEquality[0]);
        this.slotFolds = folds.toArray(new EqualityKeys.Fold[0]);
        this.slotStart = new int[slotTypes.length];
        this.slotEnd = new int[slotTypes.length];
        this.keyStart = new int[slotTypes.length];
        this.keyEnd = new int[slotTypes.length];
        for (int i = 0; i < maps.length; i++) {
            maps[i] = new RowBinaryBuffer(1024);
        }
        this.insertSql = "INSERT INTO `" + table.name() + "` ("
                + insertable.stream().map(c -> "`" + c.name() + "`").collect(Collectors.joining(", "))
                + ") FORMAT RowBinary";
    }

    String tableName() {
        return table.name();
    }

    String insertSql() {
        return insertSql;
    }

    /** 배치를 비운다. */
    void clear() {
        rows.reset();
        rowCount = 0;
        firstOffset = -1;
        lastOffset = -1;
    }

    /**
     * 레코드 하나를 행으로 쌓는다.
     *
     * @return 거절 이유. 받았으면 {@code null} (데이터 경로에서 할당을 피하려 Optional을 쓰지 않는다)
     */
    String encode(String stream, String generation, StoredRecord record) {
        long eventTime = record.eventTimeMicros();
        long recvTime = record.recvTimeMicros();
        // 기준은 recv_time이다. 같은 배치를 다시 받아도 같은 결정이 나와야 insert 토큰이 같다.
        if (eventTime > recvTime + maxFutureSkewMicros || eventTime < recvTime - retentionMicros) {
            return EVENT_TIME_OUT_OF_RANGE;
        }
        String reason = collect(record);
        if (reason != null) {
            return reason;
        }
        int mark = rows.length();
        for (StoredColumn column : columns) {
            switch (column.source()) {
                case JOURNAL_STREAM -> rows.writeString(stream);
                case JOURNAL_GENERATION -> rows.writeString(generation);
                case JOURNAL_OFFSET -> rows.writeInt64(record.offset());
                case HEADER -> writeHeader(column.fieldId(), record);
                case SCHEMA_VERSION -> rows.writeInt32(record.schemaVersion());
                case FLAGS -> rows.writeInt32(record.flags());
                // UInt8: 런너가 X2(expand.md §4.4)로 0..63에 묶었다.
                case EXPAND_INDEX -> rows.writeByte(record.expandIndex());
                case FIELD -> {
                    int slot = slotByFieldId[column.fieldId()];
                    if (slotStart[slot] < 0) {
                        rows.writeNull();
                    } else {
                        rows.notNull();
                        rows.append(scratch, slotStart[slot], slotEnd[slot]);
                    }
                }
                case DEVICE_MAP -> {
                    int map = mapIndex(column.name());
                    rows.writeVarUInt(mapCounts[map]);
                    rows.append(maps[map], 0, maps[map].length());
                }
                case FIELD_KEY -> {
                    int slot = slotByFieldId[column.fieldId()];
                    if (keyStart[slot] < 0) {
                        rows.writeNull();
                    } else {
                        rows.notNull();
                        rows.append(scratch, keyStart[slot], keyEnd[slot]);
                    }
                }
                case DEVICE_KEY_MAP -> {
                    boolean list = column.name().equals(DeviceMap.STR_LIST_KEY_COLUMN);
                    RowBinaryBuffer keys = list ? strListKeyMap : strKeyMap;
                    rows.writeVarUInt(list ? strListKeyCount : strKeyCount);
                    rows.append(keys, 0, keys.length());
                }
                case DEVICE_RAW_MAP -> {
                    rows.writeVarUInt(rawMapCount);
                    rows.append(rawMap, 0, rawMap.length());
                }
                case RAW -> {
                    byte[] raw = record.raw();
                    rows.writeBytes(raw, 0, raw.length);
                }
                case ALIAS -> throw new IllegalStateException("ALIAS는 넣지 않는다");
            }
        }
        if (rows.length() < mark) {
            throw new IllegalStateException("행 쓰기가 되돌아갔다");
        }
        rowCount++;
        if (firstOffset < 0) {
            firstOffset = record.offset();
        }
        lastOffset = record.offset();
        return null;
    }

    private void writeHeader(int fieldId, StoredRecord record) {
        switch (fieldId) {
            case FieldIds.EVENT_TIME -> rows.writeInt64(record.eventTimeMicros());
            case FieldIds.RECV_TIME -> rows.writeInt64(record.recvTimeMicros());
            case FieldIds.TENANT_ID -> rows.writeInt32(record.tenantId());
            case FieldIds.SITE_ID -> rows.writeInt32(record.siteId());
            case FieldIds.DEVICE_ID -> rows.writeInt64(record.deviceId());
            case FieldIds.DEVICE_TYPE -> rows.writeInt32(record.deviceType());
            case FieldIds.MODULE_ID -> rows.writeInt32(record.moduleId());
            default -> throw new IllegalStateException("모르는 헤더 칸: " + fieldId);
        }
    }

    /** 필드를 훑어 슬롯과 Map 버퍼를 채운다. */
    private String collect(StoredRecord record) {
        scratch.reset();
        Arrays.fill(slotStart, -1);
        Arrays.fill(keyStart, -1);
        strKeyMap.reset();
        strKeyCount = 0;
        strListKeyMap.reset();
        strListKeyCount = 0;
        for (int i = 0; i < maps.length; i++) {
            maps[i].reset();
            mapCounts[i] = 0;
        }
        rawMap.reset();
        rawMapCount = 0;
        int previousId = -1;
        FieldCursor fields = record.fields();
        while (fields.next()) {
            int id = fields.fieldId();
            if (id == previousId) {
                return DUPLICATE_FIELD;
            }
            previousId = id;
            String reason = id >= 0 && id < DeviceFields.DEVICE_FROM
                    ? collectModel(id, fields)
                    : collectDevice(id, record.moduleId(), fields);
            if (reason != null) {
                return reason;
            }
        }
        return null;
    }

    private String collectModel(int id, FieldCursor field) {
        int slot = slotByFieldId[id];
        if (slot < 0) {
            // 이 테이블의 컬럼이 아니다. 카테고리 필드(category)는 테이블이 이미 말하므로 받아 넘긴다.
            return id == FieldIds.CATEGORY ? null : UNKNOWN_FIELD;
        }
        slotStart[slot] = scratch.length();
        String reason = writeValue(scratch, slotTypes[slot], field);
        slotEnd[slot] = scratch.length();
        if (reason == null && slotRules[slot] != null) {
            String key = EqualityKeys.keyIfDifferent(slotRules[slot], slotFolds[slot],
                    EqualityKeys.valueType(slotTypes[slot]), field.stringValue());
            if (key != null) {
                keyStart[slot] = scratch.length();
                scratch.writeString(key);
                keyEnd[slot] = scratch.length();
            }
        }
        return reason;
    }

    private String collectDevice(int id, int moduleId, FieldCursor field) {
        DeviceFields.Slot slot = devices.slot(id);
        if (slot == null || slot.moduleId() != moduleId) {
            return UNKNOWN_FIELD;
        }
        if (slot.raw()) {
            if (field.type() != FieldType.STRING) {
                return FIELD_TYPE_MISMATCH;
            }
            rawMap.writeString(slot.name());
            rawMap.writeString(field.stringValue());
            rawMapCount++;
            return null;
        }
        int map = slot.map().ordinal();
        RowBinaryBuffer out = maps[map];
        int mark = out.length();
        out.writeString(slot.name());
        String reason = writeValue(out, slot.type(), field);
        if (reason != null) {
            out.truncate(mark);
            return reason;
        }
        mapCounts[map]++;
        writeDeviceKey(slot, field);
        return null;
    }

    /** 장비 문자열·문자열 목록의 비교 키를 키 Map에 넣는다(값과 다를 때만). */
    private void writeDeviceKey(DeviceFields.Slot slot, FieldCursor field) {
        if (slot.fold() == EqualityKeys.Fold.NONE) {
            return;
        }
        if (field.type() == FieldType.STRING) {
            String key = EqualityKeys.keyIfDifferent(slot.rule(), slot.fold(), slot.valueType(), field.stringValue());
            if (key != null) {
                strKeyMap.writeString(slot.name());
                strKeyMap.writeString(key);
                strKeyCount++;
            }
            return;
        }
        if (field.type() != FieldType.STRING_LIST) {
            return;
        }
        // 목록: 원소 하나라도 키가 다르면 원소 전체의 키 목록을 넣는다. 질의는 그 칸의 키 목록 또는 값 목록 하나를 본다.
        int n = field.stringListSize();
        boolean differs = false;
        for (int i = 0; i < n && !differs; i++) {
            differs = EqualityKeys.keyIfDifferent(slot.rule(), slot.fold(), FieldValueType.STRING,
                    field.stringListValue(i)) != null;
        }
        if (!differs) {
            return;
        }
        strListKeyMap.writeString(slot.name());
        strListKeyMap.writeVarUInt(n);
        for (int i = 0; i < n; i++) {
            CharSequence value = field.stringListValue(i);
            String key = EqualityKeys.keyIfDifferent(slot.rule(), slot.fold(), FieldValueType.STRING, value);
            strListKeyMap.writeString(key != null ? key : value);
        }
        strListKeyCount++;
    }

    /** 표준 타입에 맞는 Journal 값을 RowBinary로 쓴다(Nullable 표지 없이). */
    private static String writeValue(RowBinaryBuffer out, FieldIds.FieldType type, FieldCursor field) {
        FieldType actual = field.type();
        switch (type) {
            case STRING, COUNTRY -> {
                if (actual != FieldType.STRING) {
                    return FIELD_TYPE_MISMATCH;
                }
                out.writeString(field.stringValue());
            }
            case INT32 -> {
                if (actual != FieldType.INT64) {
                    return FIELD_TYPE_MISMATCH;
                }
                long v = field.longValue();
                if (v < Integer.MIN_VALUE || v > Integer.MAX_VALUE) {
                    return INT32_OVERFLOW;
                }
                out.writeInt32((int) v);
            }
            case INT64 -> {
                if (actual != FieldType.INT64) {
                    return FIELD_TYPE_MISMATCH;
                }
                out.writeInt64(field.longValue());
            }
            case DOUBLE -> {
                if (actual != FieldType.DOUBLE) {
                    return FIELD_TYPE_MISMATCH;
                }
                out.writeFloat64(field.doubleValue());
            }
            case BOOL -> {
                if (actual != FieldType.BOOL) {
                    return FIELD_TYPE_MISMATCH;
                }
                out.writeBool(field.boolValue());
            }
            case IP -> {
                if (actual != FieldType.IP) {
                    return FIELD_TYPE_MISMATCH;
                }
                if (!out.writeIpv6(field.ipValue())) {
                    return BAD_IP_LENGTH;
                }
            }
            case TIMESTAMP -> {
                if (actual != FieldType.TIMESTAMP) {
                    return FIELD_TYPE_MISMATCH;
                }
                out.writeInt64(field.timestampMicrosValue());
            }
            // 목록 값은 FieldCursor의 크기·인덱스 접근자로 읽는다(C4). 목록 객체를 만들지 않는다.
            case STRING_LIST -> {
                if (actual != FieldType.STRING_LIST) {
                    return FIELD_TYPE_MISMATCH;
                }
                int n = field.stringListSize();
                out.writeVarUInt(n);
                for (int i = 0; i < n; i++) {
                    out.writeString(field.stringListValue(i));
                }
            }
            case INT64_LIST -> {
                if (actual != FieldType.INT64_LIST) {
                    return FIELD_TYPE_MISMATCH;
                }
                int n = field.int64ListSize();
                out.writeVarUInt(n);
                for (int i = 0; i < n; i++) {
                    out.writeInt64(field.int64ListValue(i));
                }
            }
        }
        return null;
    }

    private static int mapIndex(String column) {
        for (DeviceMap map : DeviceMap.values()) {
            if (map.column().equals(column)) {
                return map.ordinal();
            }
        }
        throw new IllegalStateException("모르는 Map 컬럼: " + column);
    }
}
