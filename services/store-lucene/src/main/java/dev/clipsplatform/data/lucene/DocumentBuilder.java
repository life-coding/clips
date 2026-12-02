package dev.clipsplatform.data.lucene;

// Journal 레코드 하나 → Lucene 문서 하나. 필드 매핑은 FieldCatalog(스키마 생성물)만 본다.
// 장비·모듈 이름으로 분기하지 않는다(ADR-0009).

import dev.clipsplatform.data.query.FieldValueType;
import dev.clipsplatform.data.store.FieldCursor;
import dev.clipsplatform.data.store.FieldType;
import dev.clipsplatform.data.store.StoredRecord;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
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

    /**
     * 목록 필드 거절 이유. Journal Java reader의 {@code FieldCursor}에 목록 값 접근자가 아직 없다(store-writer.md §2에
     * 정의, 구현은 C4). 값을 버리고 넣으면 조용한 유실이므로 레코드째 거절하고 PARTIAL로 신고한다.
     */
    static final String LIST_UNSUPPORTED = "목록 필드(str_list·i64_list)를 읽을 수 없다: Journal Java reader 미구현 (C4)";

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
            // TODO(C4): journal/java의 FieldCursor에 목록 접근자(stringListSize·stringListValue·int64ListSize·
            //  int64ListValue, store-writer.md §2)가 생기면 sl./il. 필드와 _src 목록 값으로 넣는다. 질의 쪽
            //  (FilterTranslator, StoredDocument)은 이미 목록 타입을 다룬다.
            case STRING_LIST, INT64_LIST -> throw new RecordRejectedException(LIST_UNSUPPORTED);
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
        source.putString(name, type, value);
    }

    private void addLong(Document doc, String name, FieldValueType type, long value) throws IOException {
        doc.add(new LongField(LuceneFields.typed(type, name), value, Field.Store.NO));
        source.putLong(name, type, value);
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
