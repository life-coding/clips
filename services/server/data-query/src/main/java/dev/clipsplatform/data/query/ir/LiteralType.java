package dev.clipsplatform.data.query.ir;

/**
 * 리터럴 타입. A1 표준 타입 중 스칼라만.
 *
 * <p>{@code int32}는 {@code int64}로 표현한다. 배열 타입은 리터럴로 쓰지 않는다.
 */
public enum LiteralType {

    STRING("string", true),
    INT64("int64", true),
    DOUBLE("double", true),
    BOOL("bool", false),
    IP("ip", true),
    COUNTRY("country", false),
    TIMESTAMP("timestamp", true),
    /**
     * IP 대역(S28, spec/ir common.schema.json). 계약에는 있으나 엔진은 아직 평가하지 않는다 —
     * {@code QueryValidator}가 "지원하지 않는 리터럴"로 거절한다. 순서 비교에 쓸 수 없다.
     */
    CIDR("cidr", false);

    private final String wireName;
    private final boolean ordered;

    LiteralType(String wireName, boolean ordered) {
        this.wireName = wireName;
        this.ordered = ordered;
    }

    public String wireName() {
        return wireName;
    }

    /**
     * 순서 비교({@code lt}·{@code lte}·{@code gt}·{@code gte}·{@code range})를 쓸 수 있는가.
     *
     * <p>순서가 있는 타입은 {@code int64}, {@code double}, {@code timestamp}, {@code ip}, {@code string}이다
     * (spec/ir/filter.schema.json {@code Compare}). {@code bool}에는 쓸 수 없고(§4.4), {@code country}는
     * 2자리 코드라 순서에 뜻이 없어 제외한다.
     */
    public boolean ordered() {
        return ordered;
    }
}
