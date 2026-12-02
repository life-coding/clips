package dev.clipsplatform.bootstrap;

// ResponseSink의 HttpExchange 구현. 본문은 chunked로 흘려보낸다 — 길이를 미리 알면 검색 결과를 모았다는 뜻이다.

import com.sun.net.httpserver.HttpExchange;
import dev.clipsplatform.app.visibility.search.ApiResponse;
import dev.clipsplatform.app.visibility.search.ResponseSink;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * 요청 하나의 응답 출력.
 *
 * <p>쓰기 버퍼({@value #WRITE_BUFFER_CHARS}자)가 차면 그만큼이 chunk 하나로 나간다. 그래서 검색 응답이 서버에
 * 머무는 양은 이 버퍼뿐이다.
 *
 * <p>스레드 안전하지 않다. 요청 하나가 끝까지 혼자 쓴다.
 */
final class ExchangeSink implements ResponseSink {

    /**
     * 쓰기 버퍼 크기. 측정값이 아니라 어림값이다. 행 하나가 수백 바이트이므로 수십 행마다 chunk 하나가 나간다.
     * 작게 잡으면 chunk 머리가 늘고, 크게 잡으면 첫 행이 늦게 닿는다.
     */
    static final int WRITE_BUFFER_CHARS = 16 * 1024;

    /** HttpExchange.sendResponseHeaders의 길이 0은 "길이를 모른다 → chunked"다. */
    private static final long CHUNKED = 0;

    private final HttpExchange exchange;
    private Writer body;

    ExchangeSink(HttpExchange exchange) {
        this.exchange = exchange;
    }

    @Override
    @SuppressFBWarnings(value = "EI_EXPOSE_REP",
            justification = "출력 대상을 응답을 쓰는 쪽(QueryApi)에 넘기는 것이 이 메서드의 계약이다")
    public Appendable start(int status, String contentType, Map<String, String> headers) throws IOException {
        if (body != null) {
            throw new IllegalStateException("응답을 두 번 시작할 수 없다");
        }
        exchange.getResponseHeaders().set("Content-Type", contentType);
        // 브라우저가 JSON 응답을 다른 형식으로 짐작해 실행하지 않게 한다(로그 내용이 본문에 그대로 들어 있다).
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        headers.forEach((name, value) -> exchange.getResponseHeaders().set(name, value));
        exchange.sendResponseHeaders(status, CHUNKED);
        body = new BufferedWriter(new OutputStreamWriter(exchange.getResponseBody(), StandardCharsets.UTF_8),
                WRITE_BUFFER_CHARS);
        return body;
    }

    /** 이미 만든 응답(바인딩이 직접 거절한 요청)을 보내고 끝낸다. */
    void send(ApiResponse response) throws IOException {
        start(response.status(), response.contentType(), response.headers()).append(response.body());
        finish();
    }

    /**
     * 응답을 정상 종료한다: 버퍼를 비우고 chunked의 마지막 조각을 보낸다.
     *
     * <p><b>실패한 응답에는 부르지 않는다.</b> 마지막 조각이 나가면 클라이언트는 잘린 본문을 완결된 응답으로 받는다
     * ({@code ResponseAbortedException}).
     */
    void finish() throws IOException {
        if (body == null) {
            // QueryApi는 언제나 응답을 시작한다. 여기 닿으면 바인딩의 결함이다. 빈 500으로 끝맺는다.
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
            return;
        }
        try (Writer closing = body) {
            closing.flush();
        } finally {
            exchange.close();
        }
    }
}
