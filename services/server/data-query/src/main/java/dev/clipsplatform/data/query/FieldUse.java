package dev.clipsplatform.data.query;

// IR에서 필드가 쓰이는 자리 가운데 엔진이 필드별로 못 할 수 있는 것. spec/interfaces/query-engine.md §5 (S3).

/** 필드 하나를 쓰는 자리. 값 추가는 query-engine.md §7이 허용한다. */
public enum FieldUse {

    /** 검색 {@code sort[].field}. */
    SORT("sort"),
    /** {@code top_n.field}, {@code time_series.group_by[]}, {@code group_by.fields[]}. */
    DIMENSION("dimension"),
    /** 지표의 {@code field}({@code sum}, {@code distinct_count}), {@code distinct_count.field}. */
    METRIC("metric");

    private final String irName;

    FieldUse(String irName) {
        this.irName = irName;
    }

    /** {@link Capabilities#unsupportedFieldUses()}의 값 집합에 쓰는 이름. */
    public String irName() {
        return irName;
    }
}
