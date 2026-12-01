package dev.clipsplatform.data.query.ir;

/** 지표 연산. v0 범위. */
public enum MetricOp {

    COUNT("count", false),
    DISTINCT_COUNT("distinct_count", true),
    SUM("sum", true);

    private final String wireName;
    private final boolean needsField;

    MetricOp(String wireName, boolean needsField) {
        this.wireName = wireName;
        this.needsField = needsField;
    }

    public String wireName() {
        return wireName;
    }

    /** 대상 필드가 필요한 연산인가. */
    public boolean needsField() {
        return needsField;
    }
}
