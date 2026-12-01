package dev.clipsplatform.data.query;

/**
 * 실행 시간 상한을 넘겨 거절했다.
 *
 * <p>v0의 문제 유형 등록부(spec/openapi/common.yaml §1)에 시간 초과 전용 URN이 없어
 * {@code data.query.limit-exceeded}(422, "실행 계층의 상한 초과")를 쓴다. 따로 클래스를 두는 이유는
 * {@code POST /api/v1/query/compare}가 엔진별 상태를 {@code timeout}으로 구분해 돌려주어야 하기
 * 때문이다 (spec/openapi/data-query.yaml {@code CompareEngineResult.status}).
 *
 * <p>TODO(H1): 전용 URN({@code urn:problem:data.query.timeout})이 필요하면 spec 단독 PR로 제안한다.
 */
public final class QueryTimeoutException extends QueryException {

    private static final long serialVersionUID = 1L;

    public QueryTimeoutException(String message) {
        super(ProblemTypes.LIMIT_EXCEEDED, message);
    }
}
