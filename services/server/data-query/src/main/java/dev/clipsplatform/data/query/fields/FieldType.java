package dev.clipsplatform.data.query.fields;

// 표준 필드 타입. spec/openapi/common.yaml의 FieldType 열거를 그대로 옮긴 것이다.
// 어떤 필드가 어떤 타입인지는 스키마 레지스트리(A 흐름)가 소유한다. 여기는 타입 집합만 안다.

import dev.clipsplatform.data.query.FieldValueType;
import dev.clipsplatform.data.query.ir.LiteralType;
import java.util.Optional;

/**
 * 표준 필드 타입.
 *
 * <p>IR 리터럴 타입({@link LiteralType})보다 넓다. 배열 타입이 있고 {@code int32}를 따로 둔다.
 * 리터럴과의 호환은 {@link #accepts(LiteralType)}이 정한다 (spec/ir/README.md §4.3).
 */
public enum FieldType {

    STRING("string", LiteralType.STRING, FieldValueType.STRING),
    INT32("int32", LiteralType.INT64, FieldValueType.INT32),
    INT64("int64", LiteralType.INT64, FieldValueType.INT64),
    DOUBLE("double", LiteralType.DOUBLE, FieldValueType.DOUBLE),
    BOOL("bool", LiteralType.BOOL, FieldValueType.BOOL),
    IP("ip", LiteralType.IP, FieldValueType.IP),
    COUNTRY("country", LiteralType.COUNTRY, FieldValueType.COUNTRY),
    TIMESTAMP("timestamp", LiteralType.TIMESTAMP, FieldValueType.TIMESTAMP),
    STRING_LIST("string[]", LiteralType.STRING, FieldValueType.STRING_LIST),
    INT64_LIST("int64[]", LiteralType.INT64, FieldValueType.INT64_LIST);

    private final String wireName;
    private final LiteralType literalType;
    private final FieldValueType valueType;

    FieldType(String wireName, LiteralType literalType, FieldValueType valueType) {
        this.wireName = wireName;
        this.literalType = literalType;
        this.valueType = valueType;
    }

    public static Optional<FieldType> fromWireName(String wireName) {
        for (FieldType type : values()) {
            if (type.wireName.equals(wireName)) {
                return Optional.of(type);
            }
        }
        return Optional.empty();
    }

    public String wireName() {
        return wireName;
    }

    /** 결과 값으로 내보낼 때의 타입. */
    public FieldValueType valueType() {
        return valueType;
    }

    /**
     * 이 필드에 쓸 수 있는 리터럴 타입인가.
     *
     * <p>{@code int32}·{@code int64}는 둘 다 {@code int64} 리터럴을 받는다(IR은 int32를 int64로
     * 표현한다, spec/ir/common.schema.json). 배열 타입은 원소 타입의 리터럴을 받는다.
     * {@code double} 필드는 {@code int64} 리터럴도 받는다(정수는 소수의 부분집합이다).
     */
    public boolean accepts(LiteralType candidate) {
        if (candidate == literalType) {
            return true;
        }
        return this == DOUBLE && candidate == LiteralType.INT64;
    }

    /** 부분 일치({@code contains}·{@code starts_with})를 쓸 수 있는가 (spec/ir/README.md §4.5). */
    public boolean textual() {
        return this == STRING || this == STRING_LIST;
    }

    /** 순서 비교를 쓸 수 있는가 (§4.4). */
    public boolean ordered() {
        return literalType.ordered() && !list();
    }

    /** 목록 타입({@code string[]}·{@code int64[]})인가. 목록은 필터·검색 투영에만 쓴다 (spec/ir/README.md §4 4.15). */
    public boolean list() {
        return this == STRING_LIST || this == INT64_LIST;
    }

    /** 이 타입의 값을 IR 리터럴로 적을 때의 타입. 목록은 원소 타입, {@code int32}는 {@code int64}. */
    public LiteralType literalType() {
        return literalType;
    }

    /** {@code sum} 지표를 쓸 수 있는가. */
    public boolean numeric() {
        return this == INT32 || this == INT64 || this == DOUBLE;
    }

    /**
     * {@code min}·{@code max} 지표를 쓸 수 있는가 (spec/ir/README.md §3.2 3.20). 수와 시각만이다 — 문자열의 최소·최대는
     * collation이 끼어 엔진마다 갈리므로 받지 않는다.
     */
    public boolean extremum() {
        return numeric() || this == TIMESTAMP;
    }
}
