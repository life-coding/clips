package dev.clipsplatform.data.store.clickhouse.ddl;

import dev.clipsplatform.data.schema.FieldIds.FieldType;

/**
 * 장비 고유 필드(3계층)를 담는 {@code Map} 컬럼. 값 타입마다 하나다.
 *
 * <p><b>왜 타입마다 나누는가:</b> 같은 이름의 장비 칸이 모듈마다 타입이 다르다(H2 남은 문제 3, 지금 15개 —
 * {@code reason}은 모듈에 따라 숫자이거나 문자열). 문자열 Map 하나에 몰면 숫자 칸의 순서 비교가 문자열
 * 비교가 되어 {@code InMemoryQueryEngine}과 결과가 달라진다. 타입별로 나누면 레코드에 실제로 담긴 타입의
 * Map에만 값이 들어가므로 "레코드 값의 실제 타입으로 비교한다"는 기준 구현의 규칙과 같아진다.
 *
 * <p>키는 장비 칸의 질의 이름({@code Parsers.Column.queryName}, A5)이다 — 공통·카테고리 필드나 헤더와 이름이 겹치는
 * 칸은 {@code dev.<원래 이름>}이다. field_id가 아니라 이름인 이유: 질의는 이름으로 오고,
 * 같은 이름이 모듈마다 다른 field_id를 받는다(모듈마다 번호 블록이 따로다).
 *
 * <p>Journal {@code Field}의 oneof 칸과 1:1이다(spec/journal/record.proto). 표준 타입 → 이 값의 대응은
 * {@link #forType}이 정하고, 스키마에 새 타입이 생기면 그 {@code switch}가 컴파일되지 않는다.
 */
public enum DeviceMap {
    STR("dev_str", "String"),
    I64("dev_i64", "Int64"),
    F64("dev_f64", "Float64"),
    BOOL("dev_bool", "Bool"),
    IP("dev_ip", "IPv6"),
    TS("dev_ts", "DateTime64(6, 'UTC')"),
    STR_LIST("dev_str_list", "Array(String)"),
    I64_LIST("dev_i64_list", "Array(Int64)");

    /** 장비 고유 문자열 값의 비교 키 Map({@link EqualityKeys}). 키가 값과 다른 칸만 담는다. */
    public static final String STR_KEY_COLUMN = "dev_str_key";
    /** 장비 고유 문자열 목록의 비교 키 Map. 원소 하나라도 키가 다르면 그 칸의 키 목록 전체를 담는다. */
    public static final String STR_LIST_KEY_COLUMN = "dev_str_list_key";

    /** 변환에 실패한 원래 문자열(device_raw 계층, {@code Parsers.Column.rawFieldId})을 담는 Map. */
    public static final String RAW_COLUMN = "dev_raw";

    private final String column;
    private final String valueType;

    DeviceMap(String column, String valueType) {
        this.column = column;
        this.valueType = valueType;
    }

    /** 컬럼 이름. */
    public String column() {
        return column;
    }

    /** Map 값의 ClickHouse 타입. */
    public String valueType() {
        return valueType;
    }

    /** ClickHouse 컬럼 타입. 키는 칸 이름이라 종류가 적으므로 LowCardinality다. */
    public String columnType() {
        return "Map(LowCardinality(String), " + valueType + ")";
    }

    /**
     * 표준 타입의 값이 들어갈 Map.
     *
     * <p>IP는 IPv4도 IPv6 컬럼에 IPv4-mapped 주소({@code ::ffff:a.b.c.d})로 넣는다. 공통 필드의 IP 컬럼과 같다.
     */
    public static DeviceMap forType(FieldType type) {
        return switch (type) {
            case STRING, COUNTRY -> STR;
            case INT32, INT64 -> I64;
            case DOUBLE -> F64;
            case BOOL -> BOOL;
            case IP -> IP;
            case TIMESTAMP -> TS;
            case STRING_LIST -> STR_LIST;
            case INT64_LIST -> I64_LIST;
        };
    }
}
