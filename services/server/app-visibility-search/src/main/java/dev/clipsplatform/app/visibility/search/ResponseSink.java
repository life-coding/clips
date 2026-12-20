package dev.clipsplatform.app.visibility.search;

// 프레임워크에 묶이지 않은 응답 출력 대상. HTTP 서버 바인딩(server/bootstrap)이 구현한다 (H4).
// 검색 결과를 힙에 모으지 않고 출력으로 흘려보내려면 응답 본문이 String이 아니라 출력 대상이어야 한다.

import java.io.IOException;
import java.util.Map;

/**
 * 응답을 받는 쪽.
 *
 * <p>{@link QueryApi#handle(ApiRequest, ResponseSink)}는 {@link #start}를 <b>최대 한 번</b> 부르고, 돌려받은
 * 출력에 본문을 쓴다. 상태코드와 헤더는 {@code start}에서 확정되므로 그 뒤에는 바꿀 수 없다.
 *
 * <p>요청 하나가 끝까지 혼자 쓴다. 구현은 스레드 안전하지 않아도 된다.
 */
public interface ResponseSink {

    /**
     * 상태코드와 헤더를 확정하고 본문 출력을 연다.
     *
     * @param status HTTP 상태코드
     * @param contentType {@code Content-Type} 값
     * @param headers 추가 헤더 (예: {@code X-Request-Id})
     * @return 본문을 쓸 곳. 닫거나 비우는(flush) 일은 호출자가 아니라 구현이 {@code handle}이 돌아온 뒤에 한다
     * @throws IOException 출력을 열 수 없다(클라이언트가 끊었다 등)
     */
    Appendable start(int status, String contentType, Map<String, String> headers) throws IOException;
}
