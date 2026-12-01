package dev.clipsplatform.data.query.json;

/**
 * JSON 수.
 *
 * <p>정수와 소수를 구분해서 들고 있는다. IR의 {@code int64} 리터럴은 "정수여야 한다"가 규칙이므로
 * ({@code spec/ir/common.schema.json}) {@code 445}와 {@code 445.0}을 같게 보면 안 된다.
 *
 * @param integral 소수점·지수 없이 적혔고 {@code long}에 들어가면 true
 * @param longValue {@code integral}일 때의 값
 * @param doubleValue 언제나 유효한 근사값
 */
public record JsonNumber(boolean integral, long longValue, double doubleValue) implements Json {

    public static JsonNumber of(long value) {
        return new JsonNumber(true, value, value);
    }

    public static JsonNumber of(double value) {
        return new JsonNumber(false, 0L, value);
    }

    /** 읽은 표기에서 만든다. 정수 표기이고 {@code long} 범위면 정수로 본다. */
    static JsonNumber ofText(String text) {
        boolean plainInteger = text.indexOf('.') < 0 && text.indexOf('e') < 0 && text.indexOf('E') < 0;
        if (plainInteger) {
            try {
                long value = Long.parseLong(text);
                return new JsonNumber(true, value, value);
            } catch (NumberFormatException ignored) {
                // long 범위를 넘는 정수. 소수로 다룬다. IR의 int64 검증이 거절한다.
            }
        }
        return new JsonNumber(false, 0L, Double.parseDouble(text));
    }

    @Override
    public void writeTo(JsonWriter writer) {
        if (integral) {
            writer.writeNumber(longValue);
        } else {
            writer.writeNumber(doubleValue);
        }
    }

    @Override
    public String typeName() {
        return integral ? "integer" : "number";
    }
}
