package dev.clipsplatform.data.query.ir;

/** 무늬 일치 연산(S15, spec/ir/README.md §3.7). 둘 다 값 전체에 맞춘다(앞뒤 고정, 3.43). */
public enum PatternOp {

    /** {@code *}(코드 포인트 0개 이상)·{@code ?}(하나), 이스케이프 {@code \*} {@code \?} {@code \\}만. */
    WILDCARD("wildcard"),
    /** RE2·Lucene 공통 부분 문법(3.45). */
    REGEX("regex");

    private final String wireName;

    PatternOp(String wireName) {
        this.wireName = wireName;
    }

    public String wireName() {
        return wireName;
    }
}
