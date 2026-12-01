package dev.clipsplatform.app.visibility.search;

// 엔진이 돌려준 값 → 응답 JSON. 값 표기 규약은 spec/openapi/common.yaml §3(시간)과
// FieldType 열거가 정한다. 엔진은 저장된 값을 그대로 주고, 표기를 고르는 것은 이 계층의 일이다
// (spec/interfaces/query-engine.md §1: "응답 JSON 만들기 → app-visibility-search").

import dev.clipsplatform.data.query.FieldValueType;
import dev.clipsplatform.data.query.ResultColumn;
import dev.clipsplatform.data.query.ResultFieldCursor;
import dev.clipsplatform.data.query.json.JsonWriter;
import java.time.Instant;
import java.util.List;

/** 결과 값을 JSON으로 쓴다. */
final class ResultValues {

    private static final int MICROS_PER_SECOND = 1_000_000;
    private static final int NANOS_PER_MICRO = 1_000;

    /** IPv6 그룹 수. 16바이트를 2바이트씩 묶는다. */
    private static final int IPV6_GROUPS = 8;

    private ResultValues() {
    }

    /**
     * 커서가 가리키는 지금 필드의 값을 쓴다.
     *
     * <p>타입별 표기를 여기서 고정한다. 시각은 RFC 3339 UTC 문자열이고(ADR-0008) IP는 사람이 읽는
     * 표기다. 둘 다 저장소 내부 표현(마이크로초 정수, 네트워크 바이트)을 그대로 내보내지 않는다.
     */
    static void write(JsonWriter writer, ResultFieldCursor cursor) {
        switch (cursor.type()) {
            case STRING, COUNTRY -> writer.writeString(cursor.stringValue().toString());
            case INT32, INT64 -> writer.writeNumber(cursor.longValue());
            case DOUBLE -> writer.writeNumber(cursor.doubleValue());
            case BOOL -> writer.writeBool(cursor.boolValue());
            case IP -> writer.writeString(ipText(cursor.ipValue()));
            case TIMESTAMP -> writer.writeString(timestampText(cursor.timestampMicrosValue()));
            case STRING_LIST -> {
                writer.beginArray();
                for (CharSequence value : cursor.stringListValue()) {
                    writer.writeString(value.toString());
                }
                writer.endArray();
            }
            case INT64_LIST -> {
                writer.beginArray();
                for (long value : cursor.longListValue()) {
                    writer.writeNumber(value);
                }
                writer.endArray();
            }
        }
    }

    /**
     * 집계 표의 칸 하나를 쓴다.
     *
     * <p>{@code null}은 그대로 {@code null}이다. 0으로 채우지 않는다
     * (spec/openapi/common.yaml §6: null은 "값이 없다"이고 0이 아니다).
     *
     * @param value 엔진이 담은 스칼라. {@code String}, {@code Number}, {@code Boolean} 또는 null
     */
    static void writeScalar(JsonWriter writer, Object value) {
        if (value == null) {
            writer.writeNull();
        } else if (value instanceof CharSequence text) {
            writer.writeString(text.toString());
        } else if (value instanceof Double || value instanceof Float) {
            writer.writeNumber(((Number) value).doubleValue());
        } else if (value instanceof Number number) {
            writer.writeNumber(number.longValue());
        } else if (value instanceof Boolean flag) {
            writer.writeBool(flag);
        } else {
            // 엔진이 스칼라만 담기로 되어 있다. 새 타입이 생기면 조용히 왜곡하지 않고 문자열로 남긴다.
            writer.writeString(value.toString());
        }
    }

    /** epoch 마이크로초 → RFC 3339 UTC. */
    static String timestampText(long micros) {
        return Instant.ofEpochSecond(Math.floorDiv(micros, MICROS_PER_SECOND),
                Math.floorMod(micros, MICROS_PER_SECOND) * (long) NANOS_PER_MICRO).toString();
    }

    /**
     * 네트워크 바이트 순서의 주소 → 사람이 읽는 표기.
     *
     * <p>IPv4는 4바이트, IPv6는 16바이트다(spec/interfaces/query-engine.md
     * {@code ResultFieldCursor.ipValue}). 길이가 둘 중 하나가 아니면 저장소가 깨진 값을 준 것이므로
     * 예외로 올리지 않고 길이를 적어 돌려준다. 한 행이 이상해도 응답 전체를 버리지 않는다.
     */
    static String ipText(byte[] bytes) {
        if (bytes.length == 4) {
            StringBuilder out = new StringBuilder(15);
            for (int i = 0; i < 4; i++) {
                if (i > 0) {
                    out.append('.');
                }
                out.append(bytes[i] & 0xff);
            }
            return out.toString();
        }
        if (bytes.length == 16) {
            // 축약(::) 없이 그룹을 그대로 쓴다. 읽는 쪽이 정규화하고, 우리는 값을 잃지 않는 쪽을 고른다.
            StringBuilder out = new StringBuilder(39);
            for (int i = 0; i < IPV6_GROUPS; i++) {
                if (i > 0) {
                    out.append(':');
                }
                int group = ((bytes[i * 2] & 0xff) << 8) | (bytes[i * 2 + 1] & 0xff);
                out.append(Integer.toHexString(group));
            }
            return out.toString();
        }
        return "invalid-address-length-" + bytes.length;
    }

    /** 집계 표의 컬럼 목록을 쓴다 (spec/openapi/data-query.yaml {@code StatsColumn}). */
    static void writeColumns(JsonWriter writer, List<ResultColumn> columns) {
        writer.beginArray();
        for (ResultColumn column : columns) {
            writer.beginObject();
            writer.name("name").writeString(column.name());
            writer.name("role").writeString(switch (column.role()) {
                case BUCKET -> "bucket";
                case DIMENSION -> "dimension";
                case METRIC -> "metric";
            });
            writer.name("type").writeString(fieldTypeName(column.type()));
            writer.name("approximate").writeBool(column.approximate());
            writer.endObject();
        }
        writer.endArray();
    }

    /** 출처: spec/openapi/common.yaml {@code FieldType}의 열거. */
    private static String fieldTypeName(FieldValueType type) {
        return switch (type) {
            case STRING -> "string";
            case INT32 -> "int32";
            case INT64 -> "int64";
            case DOUBLE -> "double";
            case BOOL -> "bool";
            case IP -> "ip";
            case COUNTRY -> "country";
            case TIMESTAMP -> "timestamp";
            case STRING_LIST -> "string[]";
            case INT64_LIST -> "int64[]";
        };
    }
}
