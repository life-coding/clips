package dev.clipsplatform.platform.job;

/**
 * 작업 상태 (ADR-0007 §결정 1).
 *
 * <pre>
 * pending ──▶ running ──┬──▶ succeeded
 *                       ├──▶ partially_succeeded
 *                       ├──▶ failed
 *                       └──▶ cancelled
 * </pre>
 */
public enum JobState {

    /** 큐에 있다. 아직 실행기가 집어 가지 않았다. */
    PENDING("pending"),

    /** 실행 중이다. 임대가 걸려 있다. */
    RUNNING("running"),

    /** 끝났고 다 됐다. */
    SUCCEEDED("succeeded"),

    /**
     * 끝났지만 일부만 됐다.
     *
     * <p>내보내기가 상한(1 GiB)에 닿아 끊긴 경우가 여기다(SS-D16). 장비 작업이라면 10대 중 3대 실패다.
     * <b>성공으로도 실패로도 보지 않는다</b> — 받을 것은 있는데 전부는 아니라는 뜻이다.
     */
    PARTIALLY_SUCCEEDED("partially_succeeded"),

    /** 실패했다. 이유가 반드시 있다(표 제약 {@code job_failure_has_reason}). */
    FAILED("failed"),

    /** 사람이 취소했다. */
    CANCELLED("cancelled");

    private final String wire;

    JobState(String wire) {
        this.wire = wire;
    }

    /** 계약·DB에 쓰는 문자열 (jobs.yaml {@code JobState}). */
    public String wire() {
        return wire;
    }

    /** 더 바뀌지 않는 상태인가. */
    public boolean finished() {
        return this == SUCCEEDED || this == PARTIALLY_SUCCEEDED || this == FAILED || this == CANCELLED;
    }

    /**
     * 계약 문자열을 상태로 바꾼다.
     *
     * @throws IllegalArgumentException 모르는 값. <b>모르는 상태를 기본값으로 삼키지 않는다</b> — 상태를 잘못 읽으면
     *         끝난 작업을 도는 것으로 그리거나 그 반대가 된다
     */
    public static JobState of(String wire) {
        for (JobState state : values()) {
            if (state.wire.equals(wire)) {
                return state;
            }
        }
        throw new IllegalArgumentException("모르는 작업 상태: " + wire);
    }
}
