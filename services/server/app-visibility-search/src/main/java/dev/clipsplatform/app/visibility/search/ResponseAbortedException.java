package dev.clipsplatform.app.visibility.search;

// 응답을 이미 내보내기 시작한 뒤의 실패. 바인딩은 응답을 정상 종료하지 않고 연결을 끊어야 한다 (H4 결정 2).

/**
 * 본문을 쓰는 도중 실패해 응답을 끝맺을 수 없다.
 *
 * <p>스트리밍 검색은 첫 행을 쓸 때 상태코드 200과 헤더를 확정한다. 그 뒤에 엔진이 실패하면 오류 본문
 * (RFC 9457)으로 바꿀 수 없다. 이때 바인딩이 응답을 <b>정상 종료하면</b>(chunked의 마지막 조각을 보내면)
 * 클라이언트는 잘린 JSON을 완결된 응답으로 받는다. 그래서 바인딩은 이 예외를 받으면 마지막 조각을 보내지
 * 않고 연결을 끊는다. 클라이언트는 전송 오류로 잘린 응답임을 안다.
 *
 * <p>출력 자체가 실패한 경우(클라이언트가 먼저 끊었다)도 이 예외다. 원인은 {@link #getCause()}에 있고,
 * <b>원인의 메시지를 응답이나 외부로 옮기지 않는다</b> (docs/coding-rules.md §3.4). 서버 로그에는
 * {@link #requestId()}와 {@link #problemType()}만 남긴다.
 */
public final class ResponseAbortedException extends Exception {

    private static final long serialVersionUID = 1L;

    private final String requestId;
    private final String problemType;
    private final String engine;
    private final boolean serverFailure;

    /**
     * @param engine 검색을 실행하던 엔진. 엔진을 고르기 전이면 null
     * @param serverFailure 서버 쪽 실패(엔진·예상 밖 실패)인가. 출력 실패(클라이언트가 끊었다)면 false
     */
    ResponseAbortedException(String requestId, String problemType, Throwable cause, String engine,
            boolean serverFailure) {
        super("응답을 보내는 도중 실패했다: " + problemType, cause);
        this.requestId = requestId;
        this.problemType = problemType;
        this.engine = engine;
        this.serverFailure = serverFailure;
    }

    /** 검색을 실행하던 엔진. 지표의 엔진별 몫에 쓴다. */
    public java.util.Optional<String> engine() {
        return java.util.Optional.ofNullable(engine);
    }

    /**
     * 서버 쪽 실패로 끊었는가. {@code query.stream_aborted_total}은 이것만 센다(ops-metrics.yaml) — 클라이언트가 먼저
     * 끊은 경우(읽기 중단, 시간 초과)는 서버의 실패가 아니다.
     */
    public boolean serverFailure() {
        return serverFailure;
    }

    /** 응답 헤더로 이미 나간 요청 추적 ID. 제어문자가 걸러진 값이다. */
    public String requestId() {
        return requestId;
    }

    /** 실패를 오류 본문으로 냈다면 썼을 문제 유형 URN. 출력 실패면 {@code common.internal-error}다. */
    public String problemType() {
        return problemType;
    }
}
