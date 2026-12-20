package dev.clipsplatform.platform.audit;

/**
 * 결과 (audit.yaml {@code AuditOutcome}).
 *
 * <p><b>{@link #DENIED}를 {@link #FAILURE}와 가른다.</b> 권한이 없어 막힌 것과 하다가 실패한 것은 보안상 뜻이
 * 전혀 다르다 — 거부가 몰리면 권한 설정이 잘못됐거나 누가 찔러 보는 것이고, 실패가 몰리면 시스템이 아픈 것이다.
 * 하나로 묶으면 둘을 구분할 수 없다.
 */
public enum AuditOutcome {

    SUCCESS("success"),

    /** 하려다 실패했다. 이유가 있어야 한다. */
    FAILURE("failure"),

    /** 권한이 없어 막혔다. 이유가 있어야 한다. */
    DENIED("denied");

    private final String wire;

    AuditOutcome(String wire) {
        this.wire = wire;
    }

    public String wire() {
        return wire;
    }

    public static AuditOutcome of(String wire) {
        for (AuditOutcome outcome : values()) {
            if (outcome.wire.equals(wire)) {
                return outcome;
            }
        }
        throw new IllegalArgumentException("모르는 결과: " + wire);
    }
}
