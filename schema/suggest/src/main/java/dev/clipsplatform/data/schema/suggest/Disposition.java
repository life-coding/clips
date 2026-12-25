package dev.clipsplatform.data.schema.suggest;

/**
 * 장비 칸 하나의 처리 (ADR-0011 §5).
 *
 * <p>도구는 기존 공통·카테고리 필드에 맞는 칸을 {@link #PROMOTE}로 낸다. 새 필드를 만들어 승격할지(§5 ②: 여러 모듈에
 * 나오는 칸)는 사람이 정한다 — 보고서의 "승격 후보" 표가 그 판단 자료다.
 */
public enum Disposition {
    /** 기존 공통·카테고리 필드로 담는다. 저장은 타입 있는 컬럼, 전송은 그 필드의 OCSF 경로. */
    PROMOTE("promote", "승격"),
    /** 장비 고유 필드로 두고 OCSF 경로만 적는다. 같은 뜻의 OCSF 속성이 있지만 공통 필드는 없다. */
    PATH_ONLY("path_only", "경로만 매핑"),
    /** OCSF에 같은 뜻이 없거나 뜻을 확인하지 못했다. 전송은 {@code unmapped.<이름>}. */
    UNMAPPED("unmapped", "unmapped");

    private final String wireName;
    private final String label;

    Disposition(String wireName, String label) {
        this.wireName = wireName;
        this.label = label;
    }

    public String wireName() {
        return wireName;
    }

    public String label() {
        return label;
    }
}
