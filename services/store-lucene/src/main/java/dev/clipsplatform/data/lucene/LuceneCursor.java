package dev.clipsplatform.data.lucene;

// 커서: 마지막으로 내보낸 행의 정렬 값 + 질의 지문 (query-engine.md §4.6·§4.7).
// offset 건너뛰기가 아니라 정렬 키 기준 이어 읽기(searchAfter)다. 마지막 정렬 키는 언제나 Journal offset이라
// 유일하다 — 그래서 병합으로 문서 번호가 바뀌어도, 재시작해도 같은 지점에서 이어진다.

import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.ir.IrSchema;
import dev.clipsplatform.data.query.ir.IrWriter;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.ir.SortKey;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import org.apache.lucene.search.FieldDoc;
import org.apache.lucene.search.SortField;
import org.apache.lucene.search.SortedNumericSortField;
import org.apache.lucene.store.ByteArrayDataInput;
import org.apache.lucene.store.ByteBuffersDataOutput;
import org.apache.lucene.util.BytesRef;

/** 커서 만들기·읽기. 상태가 없고 스레드 안전하다. 커서는 불투명 문자열이다(ADR-0008). */
final class LuceneCursor {

    /** 형식 버전. 형식을 바꾸면 올려서 옛 커서를 거절한다. */
    private static final byte FORMAT = 1;
    private static final int FINGERPRINT_LENGTH = 16;

    private static final byte TAG_NULL = 0;
    private static final byte TAG_LONG = 1;
    private static final byte TAG_DOUBLE = 2;
    private static final byte TAG_BYTES = 3;

    private LuceneCursor() {
    }

    /**
     * 질의 지문. {@code time_range}·{@code filter}·{@code sort}만 넣는다({@code limit}·{@code fields}는 페이지마다
     * 달라도 된다). 테넌트는 넣지 않는다 — 테넌트는 언제나 그 요청의 context에서 읽는다(remote-query.yaml "커서").
     */
    static String fingerprint(SearchQuery query) {
        StringBuilder material = new StringBuilder();
        material.append(IrWriter.write(query.timeRange()).toJson());
        query.filter().ifPresent(filter -> material.append(IrWriter.write(filter).toJson()));
        for (SortKey key : query.effectiveSort()) {
            material.append('|').append(key.field()).append(' ').append(key.order().wireName());
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(material.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, FINGERPRINT_LENGTH);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256을 쓸 수 없다", e);
        }
    }

    /**
     * 마지막 행의 정렬 값으로 커서를 만든다.
     *
     * @return IR의 커서 길이 상한을 넘으면 빈 값(정렬 값이 아주 긴 문자열일 때). 호출자는 경고를 남긴다
     */
    static Optional<String> encode(String fingerprint, Object[] sortValues) {
        try {
            ByteBuffersDataOutput out = new ByteBuffersDataOutput();
            out.writeByte(FORMAT);
            out.writeString(fingerprint);
            out.writeVInt(sortValues.length);
            for (Object value : sortValues) {
                switch (value) {
                    case null -> out.writeByte(TAG_NULL);
                    case Long number -> {
                        out.writeByte(TAG_LONG);
                        out.writeZLong(number);
                    }
                    case Double number -> {
                        out.writeByte(TAG_DOUBLE);
                        out.writeLong(Double.doubleToRawLongBits(number));
                    }
                    case BytesRef bytes -> {
                        out.writeByte(TAG_BYTES);
                        out.writeVInt(bytes.length);
                        out.writeBytes(bytes.bytes, bytes.offset, bytes.length);
                    }
                    default -> throw new IllegalStateException("정렬 값 타입을 모른다: " + value.getClass());
                }
            }
            String cursor = Base64.getUrlEncoder().withoutPadding().encodeToString(out.toArrayCopy());
            return cursor.length() <= IrSchema.CURSOR_MAX_LENGTH ? Optional.of(cursor) : Optional.empty();
        } catch (IOException e) {
            throw new IllegalStateException("메모리 버퍼 쓰기 실패", e);
        }
    }

    /**
     * 커서를 읽어 searchAfter 기준점으로 만든다.
     *
     * @throws QueryException {@code invalid-cursor}: 손상되었거나, 다른 질의의 커서거나, 정렬 모양이 다르다
     */
    static FieldDoc decode(String cursor, String expectedFingerprint, SortField[] sort) throws QueryException {
        byte[] bytes;
        try {
            bytes = Base64.getUrlDecoder().decode(cursor);
        } catch (IllegalArgumentException e) {
            throw invalid("커서를 읽을 수 없다");
        }
        Object[] values;
        try {
            ByteArrayDataInput in = new ByteArrayDataInput(bytes);
            if (in.readByte() != FORMAT) {
                throw invalid("커서를 읽을 수 없다");
            }
            if (!expectedFingerprint.equals(in.readString())) {
                throw invalid("커서를 만든 질의와 time_range·filter·sort가 다르다");
            }
            int count = in.readVInt();
            if (count != sort.length) {
                throw invalid("커서를 읽을 수 없다");
            }
            values = new Object[count];
            for (int i = 0; i < count; i++) {
                values[i] = readValue(in, bytes.length);
                if (!matches(sort[i], values[i])) {
                    throw invalid("커서를 읽을 수 없다");
                }
            }
            if (in.getPosition() != bytes.length) {
                throw invalid("커서를 읽을 수 없다");
            }
        } catch (RuntimeException | IOException e) {
            // 짧거나 깨진 바이트를 읽다 난 예외다. 원인을 응답에 담지 않는다(커서는 사용자가 만든 값이 아니다).
            throw invalid("커서를 읽을 수 없다");
        }
        // 마지막 정렬 키(offset)가 유일하므로 문서 번호 비교는 쓰이지 않는다. 같은 문서 자신만 뒤로 밀린다.
        return new FieldDoc(Integer.MAX_VALUE, Float.NaN, values);
    }

    private static Object readValue(ByteArrayDataInput in, int maxLength) throws QueryException, IOException {
        byte tag = in.readByte();
        return switch (tag) {
            case TAG_NULL -> null;
            case TAG_LONG -> in.readZLong();
            case TAG_DOUBLE -> Double.longBitsToDouble(in.readLong());
            case TAG_BYTES -> {
                int length = in.readVInt();
                if (length < 0 || length > maxLength) {
                    throw invalid("커서를 읽을 수 없다");
                }
                byte[] value = new byte[length];
                in.readBytes(value, 0, length);
                yield new BytesRef(value);
            }
            default -> throw invalid("커서를 읽을 수 없다");
        };
    }

    /** 정렬 필드 종류와 값 타입이 맞는가. 문자열 정렬은 값이 없을 수 있다(null). */
    private static boolean matches(SortField field, Object value) {
        if (field instanceof SortedNumericSortField numeric) {
            return numeric.getNumericType() == SortField.Type.DOUBLE ? value instanceof Double : value instanceof Long;
        }
        return switch (field.getType()) {
            case LONG -> value instanceof Long;
            case DOUBLE -> value instanceof Double;
            default -> value == null || value instanceof BytesRef;
        };
    }

    private static QueryException invalid(String message) {
        return new QueryException(ProblemTypes.INVALID_CURSOR, message);
    }
}
