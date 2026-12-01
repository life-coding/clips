package dev.clipsplatform.data.query.fields;

/** 공통 모델 3계층 (docs/architecture.md §4.2). */
public enum FieldTier {

    COMMON("common"),
    CATEGORY("category"),
    DEVICE("device");

    private final String wireName;

    FieldTier(String wireName) {
        this.wireName = wireName;
    }

    public String wireName() {
        return wireName;
    }
}
