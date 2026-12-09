package dev.clipsplatform.data.query.memory;

// 결과 행 어댑터. 호출 중에만 유효하고 다음 행에서 재사용된다
// (spec/interfaces/query-engine.md §4.3).

import dev.clipsplatform.data.query.FieldValueType;
import dev.clipsplatform.data.query.ResultFieldCursor;
import dev.clipsplatform.data.query.ResultRow;
import dev.clipsplatform.data.query.ir.IpAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * {@link MemoryRecord} 하나를 {@link ResultRow}로 보여준다.
 *
 * <p><b>인스턴스를 재사용한다.</b> 검색 한 번에 하나만 만들고 행마다 {@link #bind}로 갈아 끼운다.
 * 규약(§4.3)이 "호출이 돌아간 뒤 들고 있지 않는다"이므로 이렇게 해도 되고, 이렇게 해야 기준 구현이
 * 규약을 어기는 호출자를 드러낸다(행을 보관한 호출자는 전부 같은 값을 보게 되어 테스트가 깨진다).
 */
final class MemoryResultRow implements ResultRow {

    private final Cursor cursor = new Cursor();
    private final Set<String> projection;
    private final Set<String> alwaysFields;

    private MemoryRecord record;
    private long timeMicros;

    /**
     * @param projection 돌려줄 필드. 비어 있으면 전부 돌려준다
     * @param alwaysFields 투영에서 빠뜨려도 넣는 칸: 질의의 시간 축, 공격 행이면 시작·마지막 시각
     *     (spec/openapi/data-query.yaml {@code LogRow})
     */
    MemoryResultRow(List<String> projection, Set<String> alwaysFields) {
        this.projection = projection.isEmpty() ? Set.of() : Set.copyOf(projection);
        this.alwaysFields = Set.copyOf(alwaysFields);
    }

    void bind(MemoryRecord record, long timeMicros) {
        this.record = record;
        this.timeMicros = timeMicros;
    }

    @Override
    public long timeMicros() {
        return timeMicros;
    }

    @Override
    public ResultFieldCursor fields() {
        cursor.reset(record);
        return cursor;
    }

    @Override
    public Optional<byte[]> raw() {
        return record.raw();
    }

    /** 투영을 적용해 필드를 훑는다. */
    private final class Cursor implements ResultFieldCursor {

        private final List<Map.Entry<String, MemoryValue>> entries = new ArrayList<>();
        private int index = -1;

        void reset(MemoryRecord record) {
            entries.clear();
            for (Map.Entry<String, MemoryValue> entry : record.fields().entrySet()) {
                if (projection.isEmpty() || projection.contains(entry.getKey())
                        || alwaysFields.contains(entry.getKey())) {
                    entries.add(entry);
                }
            }
            index = -1;
        }

        @Override
        public boolean next() {
            return ++index < entries.size();
        }

        @Override
        public String name() {
            return entries.get(index).getKey();
        }

        @Override
        public FieldValueType type() {
            return value().type();
        }

        @Override
        public CharSequence stringValue() {
            return value().stringValue();
        }

        @Override
        public long longValue() {
            return value().longValue();
        }

        @Override
        public double doubleValue() {
            return value().doubleValue();
        }

        @Override
        public boolean boolValue() {
            return (Boolean) value().value();
        }

        @Override
        public byte[] ipValue() {
            return ((IpAddress) value().value()).bytes();
        }

        @Override
        public long timestampMicrosValue() {
            return value().longValue();
        }

        @Override
        @SuppressWarnings("unchecked")
        public List<? extends CharSequence> stringListValue() {
            return (List<String>) value().value();
        }

        @Override
        @SuppressWarnings("unchecked")
        public long[] longListValue() {
            List<Long> values = (List<Long>) value().value();
            long[] out = new long[values.size()];
            for (int i = 0; i < out.length; i++) {
                out[i] = values.get(i);
            }
            return out;
        }

        private MemoryValue value() {
            return entries.get(index).getValue();
        }
    }
}
