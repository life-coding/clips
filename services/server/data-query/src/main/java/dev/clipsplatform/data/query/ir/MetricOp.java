package dev.clipsplatform.data.query.ir;

/** 지표 연산. v0 범위 + S7의 {@code min}·{@code max}·{@code avg}(spec/ir/README.md §3.2, 같은 메이저에서 끝에 더함). */
public enum MetricOp {

    COUNT("count", false),
    DISTINCT_COUNT("distinct_count", true),
    SUM("sum", true),
    MIN("min", true),
    MAX("max", true),
    AVG("avg", true);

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

    /**
     * 선 IR 이름으로 찾는다.
     *
     * @return 모르는 이름이면 빈 값
     */
    public static java.util.Optional<MetricOp> fromWireName(String wireName) {
        for (MetricOp op : values()) {
            if (op.wireName.equals(wireName)) {
                return java.util.Optional.of(op);
            }
        }
        return java.util.Optional.empty();
    }
}
