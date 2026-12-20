package dev.clipsplatform.data.query.ir;

/** 스칼라 비교 연산. */
public enum CompareOp {

    EQ("eq", false),
    NE("ne", false),
    LT("lt", true),
    LTE("lte", true),
    GT("gt", true),
    GTE("gte", true);

    private final String wireName;
    private final boolean requiresOrdering;

    CompareOp(String wireName, boolean requiresOrdering) {
        this.wireName = wireName;
        this.requiresOrdering = requiresOrdering;
    }

    public String wireName() {
        return wireName;
    }

    /** 순서가 있는 타입에만 쓸 수 있는 연산인가 (spec/ir/README.md §4.4). */
    public boolean requiresOrdering() {
        return requiresOrdering;
    }
}
