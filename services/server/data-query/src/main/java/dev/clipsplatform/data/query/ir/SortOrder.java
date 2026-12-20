package dev.clipsplatform.data.query.ir;

/** 정렬 방향. */
public enum SortOrder {

    ASC("asc"),
    DESC("desc");

    /** 기본값. spec/ir의 {@code SortOrder.default}는 모든 쓰임에서 {@code desc}다. */
    public static final SortOrder DEFAULT = DESC;

    private final String wireName;

    SortOrder(String wireName) {
        this.wireName = wireName;
    }

    public String wireName() {
        return wireName;
    }
}
