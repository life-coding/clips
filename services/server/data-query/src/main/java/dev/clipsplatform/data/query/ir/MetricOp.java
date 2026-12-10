package dev.clipsplatform.data.query.ir;

/**
 * 지표 연산. v0 범위 + S7의 {@code min}·{@code max}·{@code avg}(spec/ir/README.md §3.2) + S13의 {@code percentile}(§3.5, 같은 메이저에서 끝에 더함).
 *
 * <p>spec은 {@code percentile}을 인자({@code p})가 있는 별도 모양({@code PercentileMetric})으로 두고 {@code MetricOp} 목록(인자 없는 지표)에
 * 넣지 않는다. 구현은 한 열거로 다룬다 — 엔진의 지표 분기가 한곳에 모이고, 인자는 {@link Metric#percentile()}가 든다.
 * {@code IrSchemaDriftTest}는 {@link #PERCENTILE}을 뺀 목록을 {@code MetricOp}와, {@code PERCENTILE}은 {@code PercentileMetric}과 대조한다.
 */
public enum MetricOp {

    COUNT("count", false),
    DISTINCT_COUNT("distinct_count", true),
    SUM("sum", true),
    MIN("min", true),
    MAX("max", true),
    AVG("avg", true),
    PERCENTILE("percentile", true);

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
