package dev.clipsplatform.data.schema.suggest.content;

/**
 * 표준 타입 집합. 원천 log-schema.json의 13가지 타입 표기를 여기로 모은다.
 *
 * <p>Journal의 {@code Field} oneof 칸, IR 리터럴 타입, Go·Java 생성 코드의 타입이
 * 모두 이 열거에 1:1로 대응한다. 대응 표의 기준 문서는 spec/journal/README.md §2다.
 * 표기 → 표준 타입 매핑은 schema/types.json이 소유하고 {@link TypeTable}이 읽는다.
 */
public enum StandardType {
    STRING("string", "str", "string", "String"),
    INT32("int32", "i64", "int32", "int"),
    INT64("int64", "i64", "int64", "long"),
    DOUBLE("double", "f64", "float64", "double"),
    BOOL("bool", "b", "bool", "boolean"),
    IP("ip", "ip", "[]byte", "byte[]"),
    COUNTRY("country", "str", "string", "String"),
    TIMESTAMP("timestamp", "ts_us", "int64", "long"),
    STRING_LIST("string[]", "str_list", "[]string", "String[]"),
    INT64_LIST("int64[]", "i64_list", "[]int64", "long[]");

    private final String wireName;
    private final String journalOneof;
    private final String goType;
    private final String javaType;

    StandardType(String wireName, String journalOneof, String goType, String javaType) {
        this.wireName = wireName;
        this.journalOneof = journalOneof;
        this.goType = goType;
        this.javaType = javaType;
    }

    /** 콘텐츠 JSON과 생성 코드에 쓰는 이름 (예: {@code "int64[]"}). */
    public String wireName() {
        return wireName;
    }

    /** spec/journal/record.proto의 {@code Field.value} oneof 칸 이름. */
    public String journalOneof() {
        return journalOneof;
    }

    public String goType() {
        return goType;
    }

    public String javaType() {
        return javaType;
    }

    /** 열거 상수 이름 (예: {@code INT64_LIST}). 생성 코드의 상수 이름에 쓴다. */
    public String constantName() {
        return name();
    }

    /**
     * 콘텐츠에 적힌 표준 타입 이름을 해석한다.
     *
     * @throws IllegalArgumentException 표준 타입이 아닌 이름일 때. 조용히 string으로 떨어뜨리지 않는다.
     */
    public static StandardType ofWireName(String wireName) {
        for (StandardType type : values()) {
            if (type.wireName.equals(wireName)) {
                return type;
            }
        }
        throw new IllegalArgumentException("표준 타입이 아니다: '" + wireName + "'. schema/types.json의 standard_types를 본다");
    }
}
