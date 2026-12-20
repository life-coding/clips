package dev.clipsplatform.data.query.ir;

/** 부분 일치 연산. 와일드카드를 해석하지 않는다(값 그대로 찾는다, spec/ir/README.md §3.5). {@code ends_with}는 S15(§3.7). */
public enum MatchOp {

    CONTAINS("contains"),
    STARTS_WITH("starts_with"),
    ENDS_WITH("ends_with");

    private final String wireName;

    MatchOp(String wireName) {
        this.wireName = wireName;
    }

    public String wireName() {
        return wireName;
    }
}
