package dev.clipsplatform.data.lucene;

import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryException;

/**
 * {@code data.query.limit-exceeded}와 걸린 상한의 종류. 원격 프로토콜은 이 유형에 확장 멤버 {@code limit}을
 * 반드시 붙인다(remote-query.yaml {@code RemoteProblem}). 시간 초과는 이 클래스가 아니라 data-query의
 * {@code QueryTimeoutException}이다.
 */
final class LimitExceededException extends QueryException {

    private static final long serialVersionUID = 1L;

    private final String limit;

    /**
     * @param limit {@code RemoteWire.LIMIT_*} 중 하나
     * @param message 사용자에게 보여도 되는 설명
     */
    LimitExceededException(String limit, String message) {
        super(ProblemTypes.LIMIT_EXCEEDED, message);
        this.limit = limit;
    }

    /** 걸린 상한({@code max_scanned_rows}, {@code max_bytes}, {@code max_rows}). */
    String limit() {
        return limit;
    }
}
