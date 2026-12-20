// StoreWriter 경계 타입. spec/interfaces/store-writer.md §2를 문서 그대로 옮겼다.
package dev.clipsplatform.data.store;

/** 필드 값의 종류. record.proto {@code Field}의 {@code oneof value}에 대응한다. */
public enum FieldType {
    /** {@code str}. */
    STRING,
    /** {@code i64}. */
    INT64,
    /** {@code f64}. */
    DOUBLE,
    /** {@code b}. */
    BOOL,
    /** {@code ip}. */
    IP,
    /** {@code ts_us}. */
    TIMESTAMP,
    /** {@code str_list}. v0 {@link FieldCursor}에는 값 접근자가 없다(C3 결과 절). */
    STRING_LIST,
    /** {@code i64_list}. v0 {@link FieldCursor}에는 값 접근자가 없다(C3 결과 절). */
    INT64_LIST
}
