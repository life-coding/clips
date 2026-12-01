package dev.clipsplatform.data.query;

/** 결과 값의 타입. spec/interfaces/query-engine.md §2. */
public enum FieldValueType {
    STRING, INT32, INT64, DOUBLE, BOOL, IP, COUNTRY, TIMESTAMP, STRING_LIST, INT64_LIST
}
