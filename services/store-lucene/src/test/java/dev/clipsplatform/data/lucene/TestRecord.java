package dev.clipsplatform.data.lucene;

// 테스트용 Journal 레코드. 같은 레코드를 Lucene(StoredRecord 경로)과 기준 구현(MemoryRecord)에 넣어 결과를 맞춰
// 본다. 값은 문서용 주소(RFC 5737, RFC 3849)와 지어낸 값이다 — 실제 로그가 아니다(AGENTS.md §8).

import dev.clipsplatform.data.query.FieldValueType;
import dev.clipsplatform.data.query.ir.IpAddress;
import dev.clipsplatform.data.query.memory.MemoryRecord;
import dev.clipsplatform.data.query.memory.MemoryValue;
import dev.clipsplatform.data.store.FieldCursor;
import dev.clipsplatform.data.store.FieldType;
import dev.clipsplatform.data.store.RecordBatch;
import dev.clipsplatform.data.store.StoredRecord;
import java.nio.CharBuffer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 레코드 하나. 불변. */
final class TestRecord implements StoredRecord {

    /** 필드 하나. {@code value}는 타입별로 String, Long, Double, Boolean, byte[](ip), List(목록). */
    record Field(int id, FieldType type, Object value) {
    }

    private final long offset;
    private final long eventMicros;
    private final long recvMicros;
    private final int tenant;
    private final int site;
    private final long deviceId;
    private final byte[] raw;
    private final List<Field> fields;

    private TestRecord(long offset, long eventMicros, long recvMicros, int tenant, int site, long deviceId,
            byte[] raw, List<Field> fields) {
        this.offset = offset;
        this.eventMicros = eventMicros;
        this.recvMicros = recvMicros;
        this.tenant = tenant;
        this.site = site;
        this.deviceId = deviceId;
        this.raw = raw;
        List<Field> sorted = new ArrayList<>(fields);
        sorted.sort(Comparator.comparingInt(Field::id));
        this.fields = List.copyOf(sorted);
    }

    static Builder builder(FieldCatalog catalog, long offset, int tenant, int site, String eventTime) {
        return new Builder(catalog, offset, tenant, site, Instant.parse(eventTime));
    }

    /** 이 레코드의 offset만 바꾼 사본. 같은 내용을 다른 위치에 다시 쓰는 테스트에 쓴다. */
    TestRecord withOffset(long newOffset) {
        return new TestRecord(newOffset, eventMicros, recvMicros, tenant, site, deviceId, raw, fields);
    }

    /** 기준 구현에 넣을 레코드. Lucene 문서와 같은 이름·타입을 갖게 만든다(헤더 칸 포함, 테넌트 제외). */
    MemoryRecord toMemory(FieldCatalog catalog) {
        MemoryRecord.Builder builder = MemoryRecord.builder(tenant, site, toInstant(eventMicros))
                .recvTime(toInstant(recvMicros))
                .put("site_id", MemoryValue.ofInt32(site))
                .put("device_id", MemoryValue.ofInt64(deviceId))
                .put("device_type", MemoryValue.ofInt32(0))
                .put("module_id", MemoryValue.ofInt32(0));
        for (Field field : fields) {
            FieldCatalog.FieldSpec spec = catalog.byId(field.id()).orElseThrow();
            builder.put(spec.name(), memoryValue(spec.type(), field.value()));
        }
        if (raw.length > 0) {
            builder.raw(raw);
        }
        return builder.build();
    }

    private static MemoryValue memoryValue(FieldValueType type, Object value) {
        return switch (type) {
            case STRING -> MemoryValue.ofString((String) value);
            case COUNTRY -> MemoryValue.ofCountry((String) value);
            case INT32 -> MemoryValue.ofInt32((int) (long) (Long) value);
            case INT64 -> MemoryValue.ofInt64((Long) value);
            case DOUBLE -> MemoryValue.ofDouble((Double) value);
            case BOOL -> MemoryValue.ofBool((Boolean) value);
            case IP -> new MemoryValue(FieldValueType.IP, IpAddress.parse(LuceneFields.ipText((byte[]) value)));
            case TIMESTAMP -> new MemoryValue(FieldValueType.TIMESTAMP, value);
            case STRING_LIST -> MemoryValue.ofStringList(strings(value));
            case INT64_LIST -> MemoryValue.ofInt64List(longs(value));
        };
    }

    @SuppressWarnings("unchecked")
    private static List<String> strings(Object value) {
        return (List<String>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Long> longs(Object value) {
        return (List<Long>) value;
    }

    private static Instant toInstant(long micros) {
        return Instant.ofEpochSecond(Math.floorDiv(micros, 1_000_000L), Math.floorMod(micros, 1_000_000L) * 1000L);
    }

    @Override
    public long offset() {
        return offset;
    }

    @Override
    public long eventTimeMicros() {
        return eventMicros;
    }

    @Override
    public long recvTimeMicros() {
        return recvMicros;
    }

    @Override
    public int tenantId() {
        return tenant;
    }

    @Override
    public int siteId() {
        return site;
    }

    @Override
    public long deviceId() {
        return deviceId;
    }

    @Override
    public int deviceType() {
        return 0;
    }

    @Override
    public int moduleId() {
        return 0;
    }

    @Override
    public int schemaVersion() {
        return 1;
    }

    @Override
    public int flags() {
        return 0;
    }

    @Override
    public byte[] raw() {
        return raw.clone();
    }

    @Override
    public FieldCursor fields() {
        return new Cursor(fields);
    }

    /** Journal reader의 커서처럼 field_id 오름차순으로 훑는다. 목록은 크기·인덱스로 읽는다(store-writer.md §2). */
    private static final class Cursor implements FieldCursor {

        private final List<Field> fields;
        private int index = -1;

        Cursor(List<Field> fields) {
            this.fields = fields;
        }

        private Field current() {
            return fields.get(index);
        }

        @Override
        public boolean next() {
            index++;
            return index < fields.size();
        }

        @Override
        public int fieldId() {
            return current().id();
        }

        @Override
        public FieldType type() {
            return current().type();
        }

        @Override
        public CharSequence stringValue() {
            return CharBuffer.wrap((String) current().value());
        }

        @Override
        public long longValue() {
            return (Long) current().value();
        }

        @Override
        public double doubleValue() {
            return (Double) current().value();
        }

        @Override
        public boolean boolValue() {
            return (Boolean) current().value();
        }

        @Override
        public byte[] ipValue() {
            return ((byte[]) current().value()).clone();
        }

        @Override
        public long timestampMicrosValue() {
            return (Long) current().value();
        }

        @Override
        public int stringListSize() {
            return strings(current().value()).size();
        }

        @Override
        public CharSequence stringListValue(int index) {
            return CharBuffer.wrap(strings(current().value()).get(index));
        }

        @Override
        public int int64ListSize() {
            return longs(current().value()).size();
        }

        @Override
        public long int64ListValue(int index) {
            return longs(current().value()).get(index);
        }
    }

    /** 이름으로 값을 넣는 빌더. 이름의 field_id·타입은 표에서 찾는다(이름은 표에 하나의 id로만 있어야 한다). */
    static final class Builder {

        private final FieldCatalog catalog;
        private final long offset;
        private final int tenant;
        private final int site;
        private final long eventMicros;
        private long recvMicros;
        private long deviceId;
        private byte[] raw = new byte[0];
        private final List<Field> fields = new ArrayList<>();

        private Builder(FieldCatalog catalog, long offset, int tenant, int site, Instant eventTime) {
            this.catalog = catalog;
            this.offset = offset;
            this.tenant = tenant;
            this.site = site;
            this.eventMicros = LuceneQueries.micros(eventTime);
            this.recvMicros = eventMicros + 1_000_000L;
        }

        Builder recvTime(String time) {
            recvMicros = LuceneQueries.micros(Instant.parse(time));
            return this;
        }

        Builder device(long id) {
            deviceId = id;
            return this;
        }

        Builder raw(String text) {
            raw = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            return this;
        }

        Builder set(String name, Object value) {
            Map.Entry<Integer, FieldCatalog.FieldSpec> spec = find(name);
            FieldValueType type = spec.getValue().type();
            Object stored = switch (type) {
                case INT32, INT64 -> ((Number) value).longValue();
                case IP -> IpAddress.parse((String) value).bytes();
                case TIMESTAMP -> LuceneQueries.micros(Instant.parse((String) value));
                default -> value;
            };
            fields.add(new Field(spec.getKey(), journalType(type), stored));
            return this;
        }

        /** 스키마와 다른 저장 타입을 일부러 넣는다(거절 테스트). */
        Builder raw(int fieldId, FieldType type, Object value) {
            fields.add(new Field(fieldId, type, value));
            return this;
        }

        private Map.Entry<Integer, FieldCatalog.FieldSpec> find(String name) {
            // 공통·카테고리 필드는 생성물의 이름 색인으로 찾는다. 그 밖(테스트가 더한 필드)은 표를 훑는다.
            Optional<Integer> modelId = dev.clipsplatform.data.schema.FieldIds.idByName(name)
                    .filter(id -> catalog.byId(id).isPresent());
            if (modelId.isPresent()) {
                return Map.entry(modelId.get(), catalog.byId(modelId.get()).orElseThrow());
            }
            Map<Integer, FieldCatalog.FieldSpec> matches = new HashMap<>();
            for (int id : catalog.ids()) {
                FieldCatalog.FieldSpec spec = catalog.byId(id).orElseThrow();
                if (spec.name().equals(name)) {
                    matches.put(id, spec);
                }
            }
            if (matches.size() != 1) {
                throw new IllegalArgumentException("이름이 표에 하나가 아니다: " + name);
            }
            return matches.entrySet().iterator().next();
        }

        private static FieldType journalType(FieldValueType type) {
            return switch (type) {
                case STRING, COUNTRY -> FieldType.STRING;
                case INT32, INT64 -> FieldType.INT64;
                case DOUBLE -> FieldType.DOUBLE;
                case BOOL -> FieldType.BOOL;
                case IP -> FieldType.IP;
                case TIMESTAMP -> FieldType.TIMESTAMP;
                case STRING_LIST -> FieldType.STRING_LIST;
                case INT64_LIST -> FieldType.INT64_LIST;
            };
        }

        TestRecord build() {
            return new TestRecord(offset, eventMicros, recvMicros, tenant, site, deviceId, raw, fields);
        }
    }

    /** 배치 하나. */
    record Batch(long firstOffset, long nextOffset, List<StoredRecord> records) implements RecordBatch {

        static Batch of(List<? extends StoredRecord> records) {
            long first = records.get(0).offset();
            long next = records.get(records.size() - 1).offset() + 1;
            return new Batch(first, next, List.copyOf(records));
        }

        @Override
        public String stream() {
            return LuceneStoreWriter.STREAM;
        }

        @Override
        public int schemaVersionHint() {
            return 1;
        }
    }
}
