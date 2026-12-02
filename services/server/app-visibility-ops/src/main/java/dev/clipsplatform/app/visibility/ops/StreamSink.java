package dev.clipsplatform.app.visibility.ops;

// SSE에 필요한 출력. 검색 응답(ResponseSink)은 버퍼가 차면 내보내면 되지만, SSE는 이벤트 하나마다 바로 내보내야 한다.

import dev.clipsplatform.app.visibility.search.ResponseSink;
import java.io.IOException;

/**
 * 비울 수 있는 응답 출력. HTTP 바인딩(bootstrap)이 구현한다.
 *
 * <p>요청 하나가 끝까지 혼자 쓴다. 스레드 안전하지 않아도 된다.
 */
public interface StreamSink extends ResponseSink {

    /**
     * 지금까지 쓴 본문을 클라이언트로 내보낸다.
     *
     * <p>클라이언트가 읽지 않으면 막힐 수 있다. 막힌 쓰기는 스레드 인터럽트로 풀려야 한다(소켓 채널은 인터럽트를
     * 받으면 닫힌다) — {@link SnapshotStreams}가 그것으로 느린 클라이언트를 끊는다.
     *
     * @throws IOException 클라이언트가 끊었다
     */
    void flush() throws IOException;
}
