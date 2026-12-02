package dev.clipsplatform.app.visibility.search;

// 요청 하나의 응답 상태: 아직 확정 전인가, 이미 내보내기 시작했는가.
// 확정 시점이 "첫 행을 쓰기 직전"인 이유와 그 뒤 실패의 처리는 H4 결정 2를 따른다 (ResponseAbortedException).

import dev.clipsplatform.data.query.ProblemTypes;
import java.io.IOException;
import java.io.UncheckedIOException;

/**
 * 응답을 언제 확정할지 정한다.
 *
 * <ul>
 *   <li>통계·비교·필드 목록은 결과가 상한 안에 들어오는 표 하나다. 본문을 다 만든 뒤 한 번에 보낸다
 *       ({@link #complete}). 실패하면 언제든 오류 본문으로 바꿀 수 있다.</li>
 *   <li>검색은 {@link #streamJson()}이 준 출력에 쓴다. <b>첫 행을 쓰기 직전({@link #commit})까지</b>는
 *       본문 앞부분({@code {"rows":[})만 작은 버퍼에 두고, 그 전의 실패(검증·엔진 선택·첫 행 전 엔진 실패)는
 *       오류 본문이 된다. 첫 행부터는 출력으로 바로 흘려보내고 행을 모으지 않는다.</li>
 * </ul>
 *
 * <p>스레드 안전하지 않다. 요청 하나가 끝까지 혼자 쓴다.
 */
final class StreamingResponse {

    /** 확정 전에 모아 두는 앞부분. {@code {"rows":[} 정도라 작다. */
    private static final int PENDING_HINT = 64;

    private final ResponseSink sink;
    private final String requestId;
    private final StringBuilder pending = new StringBuilder(PENDING_HINT);
    private Appendable out;
    /** {@code sink.start}를 이미 불렀는가. 실패했더라도 다시 부르지 않는다(헤더를 두 번 보낼 수 없다). */
    private boolean startAttempted;

    StreamingResponse(ResponseSink sink, String requestId) {
        this.sink = sink;
        this.requestId = requestId;
    }

    /**
     * 다 만든 응답을 보낸다.
     *
     * @throws IOException 출력이 실패했다
     */
    void complete(ApiResponse response) throws IOException {
        startAttempted = true;
        Appendable body = sink.start(response.status(), response.contentType(), response.headers());
        out = body;
        body.append(response.body());
    }

    /**
     * 검색 본문을 쓸 출력. 확정 전에는 앞부분을 버퍼에 두고, {@link #commit} 뒤에는 바로 흘려보낸다.
     *
     * <p>{@code Appendable}의 {@code IOException}은 그대로 던진다. {@code JsonWriter}가 unchecked로 바꾼다.
     */
    Appendable streamJson() {
        return new Appendable() {
            @Override
            public Appendable append(CharSequence text) throws IOException {
                if (out == null) {
                    pending.append(text);
                } else {
                    out.append(text);
                }
                return this;
            }

            @Override
            public Appendable append(CharSequence text, int start, int end) throws IOException {
                return append(text.subSequence(start, end));
            }

            @Override
            public Appendable append(char c) throws IOException {
                if (out == null) {
                    pending.append(c);
                } else {
                    out.append(c);
                }
                return this;
            }
        };
    }

    /**
     * 성공 응답(200, JSON)을 확정하고 모아 둔 앞부분을 내보낸다. 이미 확정했으면 아무것도 하지 않는다.
     *
     * <p>{@code RowSink.accept} 안에서 불리므로 checked 예외를 던질 수 없다. 출력 실패는
     * {@link UncheckedIOException}이고, 엔진을 거쳐 {@link QueryApi}로 돌아와 {@link #fail}에 닿는다.
     */
    void commit() {
        if (out != null) {
            return;
        }
        try {
            ApiResponse headersOnly = ApiResponse.json("", requestId);
            startAttempted = true;
            Appendable body = sink.start(headersOnly.status(), headersOnly.contentType(), headersOnly.headers());
            out = body;
            body.append(pending);
            pending.setLength(0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * 실패를 처리한다. 확정 전이면 오류 본문을 보내고, 확정 뒤면 연결을 끊으라고 알린다.
     *
     * @param problem 확정 전이었다면 보낼 오류 본문
     * @param cause 원래 실패. 확정 뒤에는 {@link ResponseAbortedException}의 원인이 된다
     * @throws ResponseAbortedException 이미 확정했거나(확정을 시도했다 실패한 경우 포함), 오류 본문조차 보낼 수 없다
     */
    void fail(Problem problem, Throwable cause) throws ResponseAbortedException {
        if (startAttempted) {
            throw new ResponseAbortedException(requestId, problem.type(), cause);
        }
        pending.setLength(0);
        try {
            complete(ApiResponse.problem(problem));
        } catch (IOException e) {
            e.addSuppressed(cause);
            throw new ResponseAbortedException(requestId, problem.type(), e);
        }
    }

    /**
     * 출력 자체가 실패했다(클라이언트가 끊었다 등). 오류 본문도 보낼 수 없으므로 언제나 끊는다.
     *
     * @return 호출자가 던질 예외
     */
    ResponseAbortedException outputFailed(Exception cause) {
        return new ResponseAbortedException(requestId, ProblemTypes.INTERNAL_ERROR, cause);
    }
}
