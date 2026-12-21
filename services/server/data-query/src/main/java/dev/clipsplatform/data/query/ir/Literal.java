package dev.clipsplatform.data.query.ir;

import java.time.Instant;
import java.util.Objects;

/**
 * 타입 있는 리터럴. 비교의 우변이다.
 *
 * <p>타입을 생략할 수 없다. JSON 스칼라만으로는 {@code ip}·{@code timestamp}·{@code country}를 구분할
 * 수 없기 때문이다.
 *
 * @param type 리터럴 타입
 * @param value 타입에 대응하는 값. {@code string}·{@code country}는 {@link String},
 *     {@code int64}는 {@link Long}, {@code double}은 {@link Double}, {@code bool}은 {@link Boolean},
 *     {@code ip}는 {@link IpAddress}, {@code timestamp}는 {@link Instant}
 */
public record Literal(LiteralType type, Object value) implements Comparable<Literal> {

    public Literal {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(value, "value");
        Class<?> expected = expectedClass(type);
        if (!expected.isInstance(value)) {
            throw new IllegalArgumentException(
                    type.wireName() + " 리터럴의 값은 " + expected.getSimpleName() + "여야 한다: " + value);
        }
    }

    public static Literal ofString(String value) {
        return new Literal(LiteralType.STRING, value);
    }

    public static Literal ofInt64(long value) {
        return new Literal(LiteralType.INT64, value);
    }

    public static Literal ofDouble(double value) {
        return new Literal(LiteralType.DOUBLE, value);
    }

    public static Literal ofBool(boolean value) {
        return new Literal(LiteralType.BOOL, value);
    }

    public static Literal ofIp(IpAddress value) {
        return new Literal(LiteralType.IP, value);
    }

    public static Literal ofCountry(String value) {
        return new Literal(LiteralType.COUNTRY, value);
    }

    public static Literal ofTimestamp(Instant value) {
        return new Literal(LiteralType.TIMESTAMP, value);
    }

    public String stringValue() {
        return (String) value;
    }

    public long longValue() {
        return (Long) value;
    }

    public double doubleValue() {
        return (Double) value;
    }

    public boolean boolValue() {
        return (Boolean) value;
    }

    public IpAddress ipValue() {
        return (IpAddress) value;
    }

    public Instant timestampValue() {
        return (Instant) value;
    }

    /**
     * 같은 타입끼리만 비교한다. 다른 타입이면 던진다. 타입을 맞추는 일은 검증기가 먼저 한다
     * (spec/ir/README.md §4.1, §4.2).
     */
    @Override
    public int compareTo(Literal other) {
        if (type != other.type) {
            throw new IllegalArgumentException("타입이 다른 리터럴은 비교하지 않는다: "
                    + type.wireName() + ", " + other.type.wireName());
        }
        return switch (type) {
            case STRING, COUNTRY -> stringValue().compareTo(other.stringValue());
            case INT64 -> Long.compare(longValue(), other.longValue());
            case DOUBLE -> Double.compare(doubleValue(), other.doubleValue());
            case BOOL -> Boolean.compare(boolValue(), other.boolValue());
            case IP -> ipValue().compareTo(other.ipValue());
            case TIMESTAMP -> timestampValue().compareTo(other.timestampValue());
            // IrReader가 cidr를 받지 않으므로 여기 올 수 없다.
            case CIDR -> throw new IllegalStateException("cidr 리터럴은 만들어지지 않는다");
        };
    }

    private static Class<?> expectedClass(LiteralType type) {
        return switch (type) {
            case STRING, COUNTRY -> String.class;
            case INT64 -> Long.class;
            case DOUBLE -> Double.class;
            case BOOL -> Boolean.class;
            case IP -> IpAddress.class;
            case TIMESTAMP -> Instant.class;
            case CIDR -> throw new IllegalStateException("cidr 리터럴은 만들어지지 않는다");
        };
    }
}
