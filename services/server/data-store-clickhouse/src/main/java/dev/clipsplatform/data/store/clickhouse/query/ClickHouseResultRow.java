package dev.clipsplatform.data.store.clickhouse.query;

import dev.clipsplatform.data.query.FieldValueType;
import dev.clipsplatform.data.query.ResultFieldCursor;
import dev.clipsplatform.data.query.ResultRow;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 검색 결과 행 하나. <b>엔진이 재사용한다</b> — {@code RowSink.accept}가 돌아간 뒤 들고 있으면 안 된다(§4.3).
 *
 * <p>스레드 안전하지 않다.
 */
final class ClickHouseResultRow implements ResultRow {

    private final List<String> names = new ArrayList<>();
    private final List<FieldValueType> types = new ArrayList<>();
    private final List<Object> values = new ArrayList<>();
    private final Cursor cursor = new Cursor();
    private long timeMicros;
    private byte[] raw;

    void reset(long timeMicros) {
        this.timeMicros = timeMicros;
        names.clear();
        types.clear();
        values.clear();
        raw = null;
    }

    void add(String name, FieldValueType type, Object value) {
        names.add(name);
        types.add(type);
        values.add(value);
    }

    void raw(byte[] bytes) {
        this.raw = bytes;
    }

    @Override
    public long timeMicros() {
        return timeMicros;
    }

    @Override
    public ResultFieldCursor fields() {
        cursor.index = -1;
        return cursor;
    }

    @Override
    public Optional<byte[]> raw() {
        return raw == null ? Optional.empty() : Optional.of(raw.clone());
    }

    private final class Cursor implements ResultFieldCursor {
        private int index = -1;

        @Override
        public boolean next() {
            return ++index < names.size();
        }

        @Override
        public String name() {
            return names.get(index);
        }

        @Override
        public FieldValueType type() {
            return types.get(index);
        }

        @Override
        public CharSequence stringValue() {
            return (String) values.get(index);
        }

        @Override
        public long longValue() {
            return (Long) values.get(index);
        }

        @Override
        public double doubleValue() {
            return (Double) values.get(index);
        }

        @Override
        public boolean boolValue() {
            return (Boolean) values.get(index);
        }

        @Override
        public byte[] ipValue() {
            return ((byte[]) values.get(index)).clone();
        }

        @Override
        public long timestampMicrosValue() {
            return (Long) values.get(index);
        }

        @Override
        @SuppressWarnings("unchecked")
        public List<? extends CharSequence> stringListValue() {
            return (List<String>) values.get(index);
        }

        @Override
        public long[] longListValue() {
            return ((long[]) values.get(index)).clone();
        }
    }
}
