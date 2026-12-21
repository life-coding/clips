package dev.clipsplatform.app.visibility.search;

// 프레임워크에 묶이지 않은 응답 출력 대상. HTTP 서버 바인딩(server/bootstrap)이 구현한다 (H4).
// 검색 결과를 힙에 모으지 않고 출력으로 흘려보내려면 응답 본문이 String이 아니라 출력 대상이어야 한다.

import java.io.IOException;
import java.nio.file.Path;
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

    /**
     * 파일을 본문으로 보낸다. 상태·헤더를 확정하고 {@code Content-Length}로 {@code length}를 알린 뒤, 파일의 바이트를
     * <b>그대로</b> 복사한다. {@link #start}와 마찬가지로 요청 하나에 한 번만 — 둘 중 하나만 — 불린다.
     *
     * <p>왜 {@link #start}의 문자 출력을 쓰지 않나: 그 출력은 UTF-8로 부호화한다. 장비 원본에는 UTF-8이 아닌 바이트가
     * 있을 수 있고(입력은 적대적이다, AGENTS.md §5-7), 1 GiB를 문자열로 힙에 올릴 수도 없다(SS-N8).
     *
     * <p>파일을 끝까지 다 읽기 전에 실패하면 {@code IOException}이다. 그때 호출자는 응답을 정상 종료하지 않고 연결을
     * 끊는다 — {@code Content-Length}보다 짧은 본문을 클라이언트가 완결된 파일로 받지 않게.
     *
     * <p>기본 구현은 파일을 보낼 수 없는 출력(운영 API의 SSE 등)을 위한 것이다. 파일 응답을 내는 경로는 이 메서드를
     * 구현한 출력으로만 간다.
     *
     * @param status HTTP 상태코드
     * @param contentType {@code Content-Type} 값
     * @param headers 추가 헤더
     * @param file 보낼 파일
     * @param length 보낼 바이트 수
     * @throws IOException 파일을 읽거나 출력에 쓸 수 없다
     */
    default void sendFile(int status, String contentType, Map<String, String> headers, Path file, long length)
            throws IOException {
        throw new UnsupportedOperationException("이 출력은 파일 본문을 보낼 수 없다");
    }
}
