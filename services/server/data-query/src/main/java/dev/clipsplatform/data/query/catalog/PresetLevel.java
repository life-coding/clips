package dev.clipsplatform.data.query.catalog;

/**
 * 프리셋 항목을 고른 단계. spec/openapi/data-query.yaml {@code PresetLevel}이고, 선언 순서가 고르는 순서(좁은 범위 →
 * 넓은 범위)다.
 */
public enum PresetLevel {
    MODULE_ID("module_id"),
    CATEGORY("category"),
    DEVICE_TYPE("device_type"),
    COMMON("common");

    private final String wireName;

    PresetLevel(String wireName) {
        this.wireName = wireName;
    }

    /** 응답의 {@code sources}에 쓰는 이름. */
    public String wireName() {
        return wireName;
    }
}
