package dev.clipsplatform.data.query;

/**
 * 엔진이나 실행 계층이 질의를 거절했거나 실행에 실패했다.
 *
 * <p>{@link #problemType()}은 RFC 9457의 {@code type}으로 바로 쓸 수 있는 값이다
 * (spec/openapi/common.yaml §1, {@link ProblemTypes}).
 */
public class QueryException extends Exception {

    private static final long serialVersionUID = 1L;

    private final String problemType;

    public QueryException(String problemType, String message) {
        super(message);
        this.problemType = problemType;
    }

    public QueryException(String problemType, String message, Throwable cause) {
        super(message, cause);
        this.problemType = problemType;
    }

    /** RFC 9457의 {@code type}으로 바로 쓸 수 있는 값. */
    public final String problemType() {
        return problemType;
    }
}
