package dev.clipsplatform.data.query.memory;

// 메모리 레코드의 필드 값 하나. 기준 구현(InMemoryQueryEngine)에서만 쓴다.

import dev.clipsplatform.data.query.FieldValueType;
import dev.clipsplatform.data.query.fields.StringEquality;
import dev.clipsplatform.data.query.ir.IpAddress;
import dev.clipsplatform.data.query.ir.Literal;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * 타입 있는 값. {@link dev.clipsplatform.data.query.ResultFieldCursor}가 내보내는 타입 집합과 같다.
 *
 * <p>리터럴과의 비교 규칙은 spec/ir/README.md §3이 정한다. 특히 <b>타입이 맞지 않는 비교는 거짓</b>이다
 * (예외를 던지지 않는다). 질의 검증에서 타입을 이미 맞췄으므로 실행 중에 타입 불일치가 보이면 그 레코드가
 * 다른 모양이라는 뜻이고, 그 레코드는 조건에 맞지 않는 것이다.
 *
 * @param type 값 타입
 * @param value 타입에 맞는 값. {@code IP}는 {@link IpAddress}, {@code TIMESTAMP}는 epoch 마이크로초
 *     {@link Long}, 배열은 {@link List}
 */
public record MemoryValue(FieldValueType type, Object value) {

    public MemoryValue {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(value, "value");
    }

    public static MemoryValue ofString(String value) {
        return new MemoryValue(FieldValueType.STRING, value);
    }

    public static MemoryValue ofInt64(long value) {
        return new MemoryValue(FieldValueType.INT64, value);
    }

    public static MemoryValue ofInt32(int value) {
        return new MemoryValue(FieldValueType.INT32, (long) value);
    }

    public static MemoryValue ofDouble(double value) {
        return new MemoryValue(FieldValueType.DOUBLE, value);
    }

    public static MemoryValue ofBool(boolean value) {
        return new MemoryValue(FieldValueType.BOOL, value);
    }

    public static MemoryValue ofIp(String text) {
        return new MemoryValue(FieldValueType.IP, IpAddress.parse(text));
    }

    public static MemoryValue ofCountry(String value) {
        return new MemoryValue(FieldValueType.COUNTRY, value);
    }

    public static MemoryValue ofTimestamp(Instant value) {
        return new MemoryValue(FieldValueType.TIMESTAMP, toMicros(value));
    }

    public static MemoryValue ofStringList(List<String> values) {
        return new MemoryValue(FieldValueType.STRING_LIST, List.copyOf(values));
    }

    public static MemoryValue ofInt64List(List<Long> values) {
        return new MemoryValue(FieldValueType.INT64_LIST, List.copyOf(values));
    }

    /** epoch 마이크로초. 데이터 경로 내부의 시각 표현이다 (spec/journal/README.md §2.1). */
    public static long toMicros(Instant instant) {
        return instant.getEpochSecond() * 1_000_000L + instant.getNano() / 1_000L;
    }

    public long longValue() {
        return (Long) value;
    }

    public String stringValue() {
        return (String) value;
    }

    /**
     * 리터럴과 같은가. 타입이 맞지 않으면 거짓이다.
     *
     * <p>문자열·국가는 필드의 collation을 따른다({@link StringEquality}, spec/ir/README.md §3.6). 목록 필드는
     * 원소 중 하나라도 같으면 참이고, 원소 비교에도 같은 규칙을 쓴다.
     *
     * @param text 이 값이 속한 필드의 문자열 같음 규칙
     */
    boolean equalsLiteral(Literal literal, StringEquality text) {
        return switch (literal.type()) {
            case STRING -> switch (type) {
                case STRING -> text.same(type, stringValue(), literal.stringValue());
                case STRING_LIST -> anySame(text, literal.stringValue());
                default -> false;
            };
            case INT64 -> switch (type) {
                case INT32, INT64 -> longValue() == literal.longValue();
                case INT64_LIST -> int64List().contains(literal.longValue());
                case DOUBLE -> doubleValue() == (double) literal.longValue();
                default -> false;
            };
            case DOUBLE -> switch (type) {
                case DOUBLE -> doubleValue() == literal.doubleValue();
                case INT32, INT64 -> (double) longValue() == literal.doubleValue();
                default -> false;
            };
            case BOOL -> type == FieldValueType.BOOL && (Boolean) value == literal.boolValue();
            case IP -> type == FieldValueType.IP && value.equals(literal.ipValue());
            case COUNTRY -> type == FieldValueType.COUNTRY && text.same(type, stringValue(), literal.stringValue());
            case TIMESTAMP -> type == FieldValueType.TIMESTAMP
                    && longValue() == toMicros(literal.timestampValue());
            // IrReader가 cidr를 받지 않는다(아직 미지원). 만약 와도 조건은 거짓이다.
            case CIDR -> false;
        };
    }

    /**
     * 리터럴과 순서를 비교한다.
     *
     * <p>문자열·국가는 비교 키(필드 collation·정규화)를 코드 포인트 순서로 비교한다(spec/ir/README.md §3.15).
     * 그래서 {@code v >= x AND v <= x}가 {@code v eq x}와 같은 결과를 낸다.
     *
     * @param text 이 값이 속한 필드의 문자열 규칙
     * @return 음수·0·양수. 비교할 수 없는 타입 조합이면 빈 값이고, 그때 조건은 거짓이다
     */
    public java.util.OptionalInt compareToLiteral(Literal literal, StringEquality text) {
        Integer result = switch (literal.type()) {
            case STRING -> type == FieldValueType.STRING
                    ? text.compare(type, stringValue(), literal.stringValue()) : null;
            case INT64 -> switch (type) {
                case INT32, INT64 -> Long.compare(longValue(), literal.longValue());
                case DOUBLE -> Double.compare(doubleValue(), literal.longValue());
                default -> null;
            };
            case DOUBLE -> switch (type) {
                case DOUBLE -> Double.compare(doubleValue(), literal.doubleValue());
                case INT32, INT64 -> Double.compare(longValue(), literal.doubleValue());
                default -> null;
            };
            case IP -> type == FieldValueType.IP
                    ? ((IpAddress) value).compareTo(literal.ipValue()) : null;
            case TIMESTAMP -> type == FieldValueType.TIMESTAMP
                    ? Long.compare(longValue(), toMicros(literal.timestampValue())) : null;
            case COUNTRY -> type == FieldValueType.COUNTRY
                    ? text.compare(type, stringValue(), literal.stringValue()) : null;
            case BOOL -> null;
            case CIDR -> null; // 순서가 없다(LiteralType.CIDR.ordered() = false)
        };
        return result == null ? java.util.OptionalInt.empty() : java.util.OptionalInt.of(result);
    }

    /** 부분 일치의 대상이 되는 문자열들. 문자열이 아니면 빈 목록이다. */
    public List<String> textValues() {
        return switch (type) {
            case STRING, COUNTRY -> List.of(stringValue());
            case STRING_LIST -> stringList();
            default -> List.of();
        };
    }

    /** 집계 결과 표에 담을 스칼라. 배열 타입은 담지 않는다(엔진이 미지원으로 거절한다). */
    public Object scalar() {
        return switch (type) {
            case STRING, COUNTRY -> stringValue();
            case INT32, INT64 -> longValue();
            case DOUBLE -> doubleValue();
            case BOOL -> value;
            case IP -> ((IpAddress) value).text();
            case TIMESTAMP -> Instant.ofEpochSecond(
                    Math.floorDiv(longValue(), 1_000_000L),
                    Math.floorMod(longValue(), 1_000_000L) * 1_000L).toString();
            case STRING_LIST, INT64_LIST -> throw new IllegalStateException(
                    "배열 값은 집계 표에 담지 않는다: " + type);
        };
    }

    /**
     * 두 값의 순서를 비교한다. 정렬에 쓴다.
     *
     * <p>문자열은 collation을 따르지 않고 <b>원래 값의 코드 포인트 순서</b>다(spec/ir/README.md §3.19).
     *
     * <p>비교할 수 없는 타입 조합(배열, 서로 다른 타입)은 타입 이름 순으로 둔다. 뜻이 있는 순서는
     * 아니지만 <b>결정적</b>이어야 커서 페이징이 같은 결과를 낸다 (§4.6).
     */
    public static int compare(MemoryValue left, MemoryValue right) {
        if (left.numeric() && right.numeric()) {
            boolean bothIntegral = left.type != FieldValueType.DOUBLE && right.type != FieldValueType.DOUBLE;
            return bothIntegral
                    ? Long.compare(left.longValue(), right.longValue())
                    : Double.compare(left.doubleValue(), right.doubleValue());
        }
        if (left.type != right.type) {
            return left.type.name().compareTo(right.type.name());
        }
        return switch (left.type) {
            case STRING, COUNTRY -> StringEquality.codePointCompare(left.stringValue(), right.stringValue());
            case TIMESTAMP -> Long.compare(left.longValue(), right.longValue());
            case BOOL -> Boolean.compare((Boolean) left.value, (Boolean) right.value);
            case IP -> ((IpAddress) left.value).compareTo((IpAddress) right.value);
            case STRING_LIST, INT64_LIST -> Integer.compare(
                    ((List<?>) left.value).size(), ((List<?>) right.value).size());
            case INT32, INT64, DOUBLE -> throw new IllegalStateException("위에서 처리했다: " + left.type);
        };
    }

    /** {@code sum} 지표에 쓸 수 있는 수인가. */
    public boolean numeric() {
        return type == FieldValueType.INT32 || type == FieldValueType.INT64
                || type == FieldValueType.DOUBLE;
    }

    public double doubleValue() {
        return switch (type) {
            case DOUBLE -> (Double) value;
            case INT32, INT64, TIMESTAMP -> longValue();
            default -> throw new IllegalStateException("수가 아니다: " + type);
        };
    }

    private boolean anySame(StringEquality text, String literal) {
        for (String element : stringList()) {
            if (text.same(type, element, literal)) {
                return true;
            }
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private List<String> stringList() {
        return (List<String>) value;
    }

    @SuppressWarnings("unchecked")
    private List<Long> int64List() {
        return (List<Long>) value;
    }
}
