package dev.clipsplatform.data.query.ir;

/** 집계 종류. */
public enum AggregationKind {

    COUNT("count"),
    DISTINCT_COUNT("distinct_count"),
    TOP_N("top_n"),
    TIME_SERIES("time_series"),
    GROUP_BY("group_by");

    private final String wireName;

    AggregationKind(String wireName) {
        this.wireName = wireName;
    }

    public String wireName() {
        return wireName;
    }
}
