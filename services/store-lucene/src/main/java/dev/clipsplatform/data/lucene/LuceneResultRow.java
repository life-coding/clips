package dev.clipsplatform.data.lucene;

// 저장된 문서 하나를 ResultRow로 보여준다. query-engine.md §4.3: 검색 한 번에 하나만 만들고 행마다 다시 채운다.

import dev.clipsplatform.data.query.FieldValueType;
import dev.clipsplatform.data.query.ResultFieldCursor;
import dev.clipsplatform.data.query.ResultRow;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.apache.lucene.index.FieldInfo;
import org.apache.lucene.index.StoredFieldVisitor;
import org.apache.lucene.index.StoredFields;
import org.apache.lucene.util.BytesRef;

/**
 * 재사용하는 결과 행. 스레드 안전하지 않다.
 *
 * <p>투영(IR {@code fields})을 적용하고, 질의의 시간 축 필드는 투영에 없어도 넣는다(기준 구현 MemoryResultRow와
 * 같다, data-query.yaml {@code LogRow}).
 */
final class LuceneResultRow implements ResultRow {

    private final Set<String> projection;
    private final String timeField;
    private final StoredDocument.Values values = new StoredDocument.Values();
    private final List<Integer> visible = new ArrayList<>();
    private final Loader loader = new Loader();
    private final Cursor cursor = new Cursor();
    private long timeMicros;

    /**
     * @param projection 돌려줄 필드. 비어 있으면 전부
     * @param timeField 질의의 시간 축 이름
     */
    LuceneResultRow(List<String> projection, String timeField) {
        this.projection = Set.copyOf(projection);
        this.timeField = timeField;
    }

    /**
     * 문서를 읽어 채운다.
     *
     * @throws IOException 저장 필드를 읽지 못했거나 형식이 깨졌다
     */
    void load(StoredFields storedFields, int doc) throws IOException {
        loader.source = null;
        loader.raw = null;
        storedFields.document(doc, loader);
        if (loader.source == null) {
            throw new IOException("문서에 _src가 없다");
        }
        values.read(new BytesRef(loader.source));
        visible.clear();
        boolean timeFound = false;
        for (int i = 0; i < values.names.size(); i++) {
            String name = values.names.get(i);
            if (name.equals(timeField)) {
                timeMicros = (Long) values.values.get(i);
                timeFound = true;
            }
            if (projection.isEmpty() || projection.contains(name) || name.equals(timeField)) {
                visible.add(i);
            }
        }
        if (!timeFound) {
            // 시간 축은 헤더 칸이라 모든 문서에 있다(DocumentBuilder). 없으면 색인이 깨진 것이다.
            throw new IOException("문서에 시간 축 " + timeField + "가 없다");
        }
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
        return Optional.ofNullable(loader.raw);
    }

    /** {@code _src}와 {@code _raw}만 읽는다. 둘 다 읽으면 멈춘다. */
    @SuppressFBWarnings(value = "EI_EXPOSE_REP2",
            justification = "Lucene이 문서마다 새로 만들어 넘기는 배열이다. 복사하면 행마다 원본 바이트를 두 번 만든다")
    private static final class Loader extends StoredFieldVisitor {

        private byte[] source;
        private byte[] raw;

        @Override
        public Status needsField(FieldInfo fieldInfo) {
            if (source != null && raw != null) {
                return Status.STOP;
            }
            return LuceneFields.SOURCE.equals(fieldInfo.name) || LuceneFields.RAW.equals(fieldInfo.name)
                    ? Status.YES : Status.NO;
        }

        @Override
        public void binaryField(FieldInfo fieldInfo, byte[] value) {
            if (LuceneFields.SOURCE.equals(fieldInfo.name)) {
                source = value;
            } else {
                raw = value;
            }
        }
    }

    private final class Cursor implements ResultFieldCursor {

        private int index = -1;

        private int slot() {
            return visible.get(index);
        }

        @Override
        public boolean next() {
            if (index + 1 >= visible.size()) {
                index = visible.size();
                return false;
            }
            index++;
            return true;
        }

        @Override
        public String name() {
            return values.names.get(slot());
        }

        @Override
        public FieldValueType type() {
            return values.types.get(slot());
        }

        @Override
        public CharSequence stringValue() {
            return (String) values.values.get(slot());
        }

        @Override
        public long longValue() {
            return (Long) values.values.get(slot());
        }

        @Override
        public double doubleValue() {
            return (Double) values.values.get(slot());
        }

        @Override
        public boolean boolValue() {
            return (Boolean) values.values.get(slot());
        }

        @Override
        public byte[] ipValue() {
            return ((byte[]) values.values.get(slot())).clone();
        }

        @Override
        public long timestampMicrosValue() {
            return (Long) values.values.get(slot());
        }

        @Override
        @SuppressWarnings("unchecked")
        public List<? extends CharSequence> stringListValue() {
            return (List<String>) values.values.get(slot());
        }

        @Override
        public long[] longListValue() {
            return ((long[]) values.values.get(slot())).clone();
        }
    }
}
