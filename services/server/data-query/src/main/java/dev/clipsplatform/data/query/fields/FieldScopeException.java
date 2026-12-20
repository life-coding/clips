package dev.clipsplatform.data.query.fields;

/**
 * 범위 필터의 값을 풀 수 없다.
 *
 * <p>두 경우를 가른다. HTTP 상태코드는 API 계층이 정한다.
 * <ul>
 *   <li>{@link Reason#UNKNOWN_CODE} — 코드값 사전에 없는 값. 요청이 틀렸다</li>
 *   <li>{@link Reason#UNMAPPED} — 사전에는 있지만 이 스키마 버전에 필드 매핑이 아직 없다.
 *       알아는 듣지만 아직 답할 수 없다. 공통 필드만 돌려주면 걸러졌다고 오해하므로 거절한다</li>
 * </ul>
 */
public final class FieldScopeException extends Exception {

    private static final long serialVersionUID = 1L;

    /** 거절 이유. */
    public enum Reason {
        UNKNOWN_CODE,
        UNMAPPED
    }

    private final String parameter;
    private final Reason reason;

    /**
     * @param parameter 문제의 쿼리 파라미터 이름
     * @param reason 거절 이유
     * @param message 사람이 읽는 설명. 입력 값은 호출자가 다듬어서 넣는다
     */
    public FieldScopeException(String parameter, Reason reason, String message) {
        super(message);
        this.parameter = parameter;
        this.reason = reason;
    }

    public String parameter() {
        return parameter;
    }

    public Reason reason() {
        return reason;
    }
}
