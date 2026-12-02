package dev.clipsplatform.data.lucene;

// Journal 레코드 하나 → Lucene 문서 하나. 필드 매핑은 FieldCatalog(스키마 생성물)만 본다.
// 장비·모듈 이름으로 분기하지 않는다(ADR-0009).

import dev.clipsplatform.data.query.FieldValueType;
import dev.clipsplatform.data.query.fields.StringEquality;
import dev.clipsplatform.data.store.FieldCursor;
import dev.clipsplatform.data.store.FieldType;
import dev.clipsplatform.data.store.StoredRecord;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.DoubleField;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.IntPoint;
import org.apache.lucene.document.KeywordField;
import org.apache.lucene.document.LongField;
import org.apache.lucene.document.LongPoint;
import org.apache.lucene.document.NumericDocValuesField;
import org.apache.lucene.document.StoredField;
import org.apache.lucene.document.StringField;

/**
 * 레코드를 문서로 만든다. 스레드 안전하지 않다(소비자 하나에 하나, store-writer.md §2).
 *
 * <p>목록 값은 Journal Java reader의 목록 접근자(store-writer.md §2, C4)로 원소마다 읽는다.
 *
 * <p>영구히 넣을 수 없는 레코드는 {@link RecordRejectedException}으로 알린다. 호출자가 PARTIAL로 신고한다
 * (store-writer.md §5). 조용히 필드를 빼고 넣지 않는다 — 빠진 값은 질의에서 "값 없음"과 구분되지 않는다.
 */
final class DocumentBuilder {

    /** 영구히 넣을 수 없는 레코드. 이유는 거절 기록과 지표에 그대로 남는다(비밀정보·값을 담지 않는다). */
    static final class RecordRejectedException extends Exception {

        private static final long serialVersionUID = 1L;

        RecordRejectedException(String reason) {
            super(reason);
        }
    }

    private final FieldCatalog catalog;
    private final StoredDocument.Writer source = new StoredDocument.Writer();
    private final Set<String> seen = new HashSet<>();

    DocumentBuilder(FieldCatalog catalog) {
        this.catalog = catalog;
    }

    /**
     * 문서를 만든다.
     *
     * @throws RecordRejectedException 스키마가 모르는 field_id, 스키마와 다른 값 타입, 같은 이름이 두 번,
     *     Lucene 용어 상한을 넘는 값, 읽을 수 없는 목록 값
     */
    Document build(StoredRecord record) throws RecordRejectedException {
        Document doc = new Document();
        source.reset();
        seen.clear();
        try {
            doc.add(new NumericDocValuesField(LuceneFields.SEQ, record.offset()));
            doc.add(new LongPoint(LuceneFields.SEQ, record.offset()));
            doc.add(new IntPoint(LuceneFields.TENANT, record.tenantId()));
            doc.add(new IntPoint(LuceneFields.SITE, record.siteId()));
            header(doc, "event_time", record.eventTimeMicros());
            header(doc, "recv_time", record.recvTimeMicros());
            header(doc, "site_id", record.siteId());
            header(doc, "device_id", record.deviceId());
            header(doc, "device_type", record.deviceType());
            header(doc, "module_id", record.moduleId());
            FieldCursor fields = record.fields();
            while (fields.next()) {
                field(doc, fields);
            }
            doc.add(new StoredField(LuceneFields.SOURCE, source.toBytes()));
            byte[] raw = record.raw();
            if (raw != null && raw.length > 0) {
                doc.add(new StoredField(LuceneFields.RAW, raw));
            }
            return doc;
        } catch (IOException e) {
            // 메모리 버퍼에만 쓴다. 실제 IO가 없으므로 여기 오면 구현 결함이다.
            throw new IllegalStateException("_src 버퍼 쓰기 실패", e);
        }
    }

    /** 헤더 칸(공통 필드 중 JournalRecord 헤더에 있는 것, schema/README.md §4)을 그 스키마 타입으로 넣는다. */
    private void header(Document doc, String name, long value) throws IOException, RecordRejectedException {
        FieldCatalog.FieldSpec spec = catalog.header(name);
        markPresent(doc, spec.name());
        addLong(doc, spec.name(), spec.type(), value);
    }

    private void field(Document doc, FieldCursor cursor) throws IOException, RecordRejectedException {
        FieldCatalog.FieldSpec spec = catalog.byId(cursor.fieldId()).orElseThrow(
                () -> new RecordRejectedException("스키마가 모르는 field_id: " + cursor.fieldId()));
        FieldType stored = cursor.type();
        if (stored != journalType(spec.type())) {
            throw new RecordRejectedException("필드 " + spec.name() + "의 값 타입이 스키마와 다르다: 스키마 "
                    + spec.type() + ", 레코드 " + stored);
        }
        markPresent(doc, spec.name());
        String name = spec.name();
        switch (spec.type()) {
            case STRING, COUNTRY -> addString(doc, name, spec.type(), cursor.stringValue().toString());
            case INT32, INT64 -> addLong(doc, name, spec.type(), cursor.longValue());
            case TIMESTAMP -> addLong(doc, name, spec.type(), cursor.timestampMicrosValue());
            case DOUBLE -> {
                double value = cursor.doubleValue();
                doc.add(new DoubleField(LuceneFields.typed(FieldValueType.DOUBLE, name), value, Field.Store.NO));
                source.putDouble(name, value);
            }
            case BOOL -> {
                boolean value = cursor.boolValue();
                doc.add(new LongField(LuceneFields.typed(FieldValueType.BOOL, name), value ? 1 : 0, Field.Store.NO));
                source.putBool(name, value);
            }
            case IP -> {
                byte[] address = cursor.ipValue().clone();
                if (address.length != 4 && address.length != 16) {
                    throw new RecordRejectedException("필드 " + name + "의 IP 길이가 4·16바이트가 아니다");
                }
                doc.add(new KeywordField(LuceneFields.typed(FieldValueType.IP, name), LuceneFields.ipKey(address),
                        Field.Store.NO));
                source.putIp(name, address);
            }
            case STRING_LIST -> addStringList(doc, name, cursor);
            case INT64_LIST -> addLongList(doc, name, cursor);
        }
    }

    private void markPresent(Document doc, String name) throws RecordRejectedException {
        if (!seen.add(name)) {
            // 같은 이름이 두 번이면 한 값만 남기거나 둘을 섞게 된다. 어느 쪽도 정직하지 않다.
            throw new RecordRejectedException("필드 " + name + "가 한 레코드에 두 번 나온다");
        }
        doc.add(new StringField(LuceneFields.PRESENT, name, Field.Store.NO));
    }

    private void addString(Document doc, String name, FieldValueType type, String value)
            throws IOException, RecordRejectedException {
        requireTermSize(name, value);
        doc.add(new KeywordField(LuceneFields.typed(type, name), value, Field.Store.NO));
        doc.add(new StringField(LuceneFields.lower(name), LuceneFields.lowerCase(value), Field.Store.NO));
        addEqualityKey(doc, name, type, value);
        source.putString(name, type, value);
    }

    private void addLong(Document doc, String name, FieldValueType type, long value) throws IOException {
        doc.add(new LongField(LuceneFields.typed(type, name), value, Field.Store.NO));
        source.putLong(name, type, value);
    }

    /**
     * 문자열 목록: 원소마다 {@code sl.<이름>} 용어(같음·in)와 {@code lc.<이름>}(부분 일치)를 넣는다. 정렬·집계용 doc
     * values는 두지 않는다 — 목록의 정렬·집계는 미지원이다(LuceneEngine). 원소 순서는 {@code _src}에 그대로 남는다.
     */
    private void addStringList(Document doc, String name, FieldCursor cursor)
            throws IOException, RecordRejectedException {
        int size = cursor.stringListSize();
        List<String> values = new ArrayList<>(size);
        String field = LuceneFields.typed(FieldValueType.STRING_LIST, name);
        for (int i = 0; i < size; i++) {
            // 커서가 준 CharSequence는 다음 next()까지만 유효하다. 문자열로 복사한다.
            String value = cursor.stringListValue(i).toString();
            requireTermSize(name, value);
            values.add(value);
            doc.add(new StringField(field, value, Field.Store.NO));
            doc.add(new StringField(LuceneFields.lower(name), LuceneFields.lowerCase(value), Field.Store.NO));
            addEqualityKey(doc, name, FieldValueType.STRING_LIST, value);
        }
        source.putStringList(name, values);
    }

    /**
     * 같음용 비교 키(collation, H5). 원래 값({@code s.}·{@code c.}·{@code sl.}, {@code _src})은 그대로 두고 키를 따로
     * 넣는다 — 표시·반환·정렬·집계는 원래 값을 본다. 규칙이 키 = 원래 값({@code cs}, 정규화 없음)이면 넣지 않고
     * 질의도 원래 값 필드를 본다(FilterTranslator).
     *
     * <p>키를 색인 쪽에 두는 이유: 정규화({@code upper_ascii})는 질의 쪽에서 표현할 방법이 없다(저장된 {@code cn}을
     * {@code CN}으로 찾으려면 대소문자 조합을 전부 나열하거나 doc values를 훑어야 한다). 용어 하나로 찾게 두면
     * {@code eq}·{@code in}이 원래 값과 같은 비용이다.
     */
    private void addEqualityKey(Document doc, String name, FieldValueType type, String value)
            throws RecordRejectedException {
        StringEquality rule = catalog.equality(name);
        if (rule.identity(type)) {
            return;
        }
        String key = rule.key(type, value);
        // 소문자로 접으면 길이가 늘 수 있다(예: U+0130 → 두 글자). 원래 값과 따로 본다.
        requireTermSize(name, key);
        doc.add(new StringField(LuceneFields.equalityKey(type, name), key, Field.Store.NO));
    }

    /** 정수 목록: 원소마다 {@code il.<이름>} 점(같음·in). doc values는 두지 않는다(위와 같은 이유). */
    private void addLongList(Document doc, String name, FieldCursor cursor) throws IOException {
        int size = cursor.int64ListSize();
        long[] values = new long[size];
        String field = LuceneFields.typed(FieldValueType.INT64_LIST, name);
        for (int i = 0; i < size; i++) {
            values[i] = cursor.int64ListValue(i);
            doc.add(new LongPoint(field, values[i]));
        }
        source.putLongList(name, values);
    }

    private static void requireTermSize(String name, String value) throws RecordRejectedException {
        // UTF-8 길이는 문자 수의 최대 3배다. 짧은 값에서 바이트 배열을 만들지 않으려고 먼저 거른다.
        if (value.length() * 3L > LuceneFields.MAX_TERM_BYTES
                && value.getBytes(StandardCharsets.UTF_8).length > LuceneFields.MAX_TERM_BYTES) {
            throw new RecordRejectedException("필드 " + name + "의 값이 Lucene 용어 상한("
                    + LuceneFields.MAX_TERM_BYTES + "바이트)을 넘는다");
        }
    }

    /** 스키마 타입이 Journal에 담기는 칸 (spec/journal/README.md §2, FieldIds.FieldType 주석). */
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
}
