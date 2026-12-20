package dev.clipsplatform.data.query.engine.remote;

// 스트림의 row 줄 하나를 ResultRow로 보여준다. query-engine.md §4.3·remote-query.yaml S.8:
// 검색 한 번에 하나만 만들고 줄마다 다시 채운다.

import dev.clipsplatform.data.query.FieldValueType;
import dev.clipsplatform.data.query.ResultFieldCursor;
import dev.clipsplatform.data.query.ResultRow;
import dev.clipsplatform.data.query.ir.IpAddress;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonBool;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 재사용하는 결과 행. 스레드 안전하지 않다.
 *
 * <p>값은 {@link #bind}에서 타입대로 미리 풀어 둔다. 그래야 잘못된 값을 sink에 넘기기 전에 알아채고
 * 스트림을 끊을 수 있다.
 */
final class RemoteResultRow implements ResultRow {

    private final List<String> names = new ArrayList<>();
    private final List<FieldValueType> types = new ArrayList<>();
    private final List<Object> values = new ArrayList<>();
    private final Cursor cursor = new Cursor();
    private long timeMicros;
    private Optional<byte[]> raw = Optional.empty();

    /** 선언되지 않은 필드를 만났다. 어댑터가 {@code common.internal-error}로 바꾼다. */
    static final class UndeclaredFieldException extends Exception {

        private static final long serialVersionUID = 1L;

        UndeclaredFieldException() {
            super("types 줄에서 선언되지 않은 필드가 행에 나왔다");
        }
    }

    /**
     * row 줄의 값을 채운다.
     *
     * @param row {@code SearchRow}
     * @param declared 지금까지 선언된 필드 타입
     * @throws UndeclaredFieldException 선언되지 않은 필드가 있다
     * @throws IllegalArgumentException 값이 선언된 타입과 맞지 않거나 모양이 명세와 다르다
     */
    void bind(JsonObject row, Map<String, FieldValueType> declared) throws UndeclaredFieldException {
        names.clear();
        types.clear();
        values.clear();
        timeMicros = RemoteWire.readLong(row.find("time_micros")
                .orElseThrow(() -> new IllegalArgumentException("time_micros가 없다")));
        Json fields = row.find("fields").orElseThrow(() -> new IllegalArgumentException("fields가 없다"));
        if (!(fields instanceof JsonObject fieldObject)) {
            throw new IllegalArgumentException("fields가 객체가 아니다");
        }
        for (Map.Entry<String, Json> field : fieldObject.members().entrySet()) {
            FieldValueType type = declared.get(field.getKey());
            if (type == null) {
                throw new UndeclaredFieldException();
            }
            names.add(field.getKey());
            types.add(type);
            values.add(decode(type, field.getValue()));
        }
        Optional<Json> rawJson = row.find("raw");
        if (rawJson.isPresent()) {
            if (!(rawJson.get() instanceof JsonString text)) {
                throw new IllegalArgumentException("raw가 문자열이 아니다");
            }
            raw = Optional.of(Base64.getDecoder().decode(text.value()));
        } else {
            raw = Optional.empty();
        }
        for (String name : row.names()) {
            if (!name.equals("time_micros") && !name.equals("fields") && !name.equals("raw")) {
                throw new IllegalArgumentException("row에 모르는 항목이 있다");
            }
        }
    }

    private static Object decode(FieldValueType type, Json value) {
        return switch (type) {
            case STRING, COUNTRY -> text(value);
            case INT32, INT64, TIMESTAMP -> RemoteWire.readLong(value);
            case DOUBLE -> RemoteWire.readDouble(value);
            case BOOL -> {
                if (value instanceof JsonBool flag) {
                    yield flag.value();
                }
                throw new IllegalArgumentException("bool 값이 아니다");
            }
            case IP -> IpAddress.parse(text(value)).bytes();
            case STRING_LIST -> {
                List<String> out = new ArrayList<>();
                for (Json item : array(value).items()) {
                    out.add(text(item));
                }
                yield List.copyOf(out);
            }
            case INT64_LIST -> {
                JsonArray array = array(value);
                long[] out = new long[array.size()];
                for (int i = 0; i < out.length; i++) {
                    out[i] = RemoteWire.readLong(array.get(i));
                }
                yield out;
            }
        };
    }

    private static String text(Json value) {
        if (value instanceof JsonString text) {
            return text.value();
        }
        throw new IllegalArgumentException("문자열이 아니다");
    }

    private static JsonArray array(Json value) {
        if (value instanceof JsonArray array) {
            return array;
        }
        throw new IllegalArgumentException("배열이 아니다");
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
        return raw;
    }

    /** 필드를 훑는다. 값의 접근자는 지금 필드의 타입에 맞는 것만 부른다(맞지 않으면 ClassCastException). */
    private final class Cursor implements ResultFieldCursor {

        private int index = -1;

        @Override
        public boolean next() {
            if (index + 1 >= names.size()) {
                index = names.size();
                return false;
            }
            index++;
            return true;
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
