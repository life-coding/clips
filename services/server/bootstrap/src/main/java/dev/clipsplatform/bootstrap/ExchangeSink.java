package dev.clipsplatform.bootstrap;

// ResponseSink의 HttpExchange 구현. 본문은 chunked로 흘려보낸다 — 길이를 미리 알면 검색 결과를 모았다는 뜻이다.
// 예외는 파일 본문(내보내기 결과)이다: 길이를 이미 알므로 Content-Length로 바이트 그대로 보낸다(H28).

import com.sun.net.httpserver.HttpExchange;
import dev.clipsplatform.app.visibility.ops.StreamSink;
import dev.clipsplatform.app.visibility.search.ApiResponse;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * 요청 하나의 응답 출력.
 *
 * <p>쓰기 버퍼({@value #WRITE_BUFFER_CHARS}자)가 차면 그만큼이 chunk 하나로 나간다. 그래서 검색 응답이 서버에
 * 머무는 양은 이 버퍼뿐이다.
 *
 * <p>스레드 안전하지 않다. 요청 하나가 끝까지 혼자 쓴다.
 */
final class ExchangeSink implements StreamSink {

    /**
     * 쓰기 버퍼 크기. 측정값이 아니라 어림값이다. 행 하나가 수백 바이트이므로 수십 행마다 chunk 하나가 나간다.
     * 작게 잡으면 chunk 머리가 늘고, 크게 잡으면 첫 행이 늦게 닿는다.
     */
    static final int WRITE_BUFFER_CHARS = 16 * 1024;

    /** HttpExchange.sendResponseHeaders의 길이 0은 "길이를 모른다 → chunked"다. */
    private static final long CHUNKED = 0;

    /** HttpExchange.sendResponseHeaders의 길이 -1은 "본문 없음"이다. */
    private static final long NO_BODY = -1;

    /** 파일 본문을 복사할 때의 버퍼. 1 GiB 파일도 이만큼만 힙에 머문다(SS-N8). */
    static final int FILE_COPY_BUFFER_BYTES = 64 * 1024;

    private final HttpExchange exchange;
    private Writer body;
    /** {@link #sendFile}로 본문을 이미 다 보냈다. 그러면 {@link #finish}는 닫기만 한다. */
    private boolean fileSent;

    ExchangeSink(HttpExchange exchange) {
        this.exchange = exchange;
    }

    @Override
    @SuppressFBWarnings(value = "EI_EXPOSE_REP",
            justification = "출력 대상을 응답을 쓰는 쪽(QueryApi)에 넘기는 것이 이 메서드의 계약이다")
    public Appendable start(int status, String contentType, Map<String, String> headers) throws IOException {
        setHeaders(contentType, headers);
        // 204·304는 본문을 가질 수 없다(RFC 9110 §15.3.5, §15.4.5). chunked(0)로 보내면 JDK HttpServer가 길이를 -1로
        // 바꾸며 요청마다 경고 로그를 남긴다(H3 남은 문제). 처음부터 "본문 없음"으로 보낸다. 쓰는 쪽(QueryApi)은 이
        // 상태에 본문을 쓰지 않는다.
        exchange.sendResponseHeaders(status, hasNoBody(status) ? NO_BODY : CHUNKED);
        body = new BufferedWriter(new OutputStreamWriter(exchange.getResponseBody(), StandardCharsets.UTF_8),
                WRITE_BUFFER_CHARS);
        return body;
    }

    /**
     * 파일을 {@code Content-Length}와 함께 바이트 그대로 보낸다. 문자 부호화를 거치지 않는다 — 장비 원본에 UTF-8이 아닌
     * 바이트가 있어도 그대로 나간다(H28). 버퍼 하나({@value #FILE_COPY_BUFFER_BYTES}바이트)로 흘려보내고 파일을 힙에
     * 올리지 않는다.
     *
     * <p>정확히 {@code length}바이트를 보낸다. 그보다 먼저 파일이 끝나면(그 사이 잘렸다) {@code IOException}이다 —
     * 알린 길이보다 짧은 본문을 정상 종료하면 클라이언트가 잘린 파일을 받는다. 그때 바인딩은 연결을 끊는다.
     */
    @Override
    public void sendFile(int status, String contentType, Map<String, String> headers, Path file, long length)
            throws IOException {
        // 파일을 먼저 연다. 열 수 없으면 아직 머리를 보내기 전이다.
        try (InputStream in = Files.newInputStream(file)) {
            setHeaders(contentType, headers);
            // JDK HttpServer에서 길이 0은 chunked라는 뜻이다. 빈 파일은 "본문 없음"(-1, Content-Length: 0)으로 보낸다.
            exchange.sendResponseHeaders(status, length == 0 ? NO_BODY : length);
            fileSent = true;
            OutputStream out = exchange.getResponseBody();
            byte[] buffer = new byte[FILE_COPY_BUFFER_BYTES];
            long remaining = length;
            while (remaining > 0) {
                int read = in.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                if (read < 0) {
                    throw new IOException("파일이 알린 길이보다 짧다: 남은 " + remaining + "바이트");
                }
                out.write(buffer, 0, read);
                remaining -= read;
            }
            out.flush();
        }
    }

    /** 응답 머리를 적는다. 두 번 시작하지 못하게 막는다. */
    private void setHeaders(String contentType, Map<String, String> headers) {
        if (body != null || fileSent) {
            throw new IllegalStateException("응답을 두 번 시작할 수 없다");
        }
        exchange.getResponseHeaders().set("Content-Type", contentType);
        // 브라우저가 응답을 다른 형식으로 짐작해 실행하지 않게 한다(로그 내용이 본문에 그대로 들어 있다).
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        headers.forEach((name, value) -> exchange.getResponseHeaders().set(name, value));
    }

    /** SSE 이벤트 하나를 바로 내보낸다. 버퍼를 비우면 그만큼이 chunk 하나로 나간다. */
    @Override
    public void flush() throws IOException {
        if (body == null) {
            throw new IllegalStateException("응답을 시작하기 전이다");
        }
        body.flush();
    }

    static boolean hasNoBody(int status) {
        return status == 204 || status == 304 || (status >= 100 && status < 200);
    }

    /** 이미 만든 응답(바인딩이 직접 거절한 요청)을 보내고 끝낸다. */
    void send(ApiResponse response) throws IOException {
        if (response.file().isPresent()) {
            sendFile(response.status(), response.contentType(), response.headers(), response.file().get().path(),
                    response.file().get().length());
        } else {
            start(response.status(), response.contentType(), response.headers()).append(response.body());
        }
        finish();
    }

    /**
     * 응답을 정상 종료한다: 버퍼를 비우고 chunked의 마지막 조각을 보낸다.
     *
     * <p><b>실패한 응답에는 부르지 않는다.</b> 마지막 조각이 나가면 클라이언트는 잘린 본문을 완결된 응답으로 받는다
     * ({@code ResponseAbortedException}).
     */
    void finish() throws IOException {
        if (fileSent) {
            // 본문은 sendFile이 길이만큼 다 썼다. 닫으면 응답이 끝난다.
            exchange.close();
            return;
        }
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
