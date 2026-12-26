package dev.clipsplatform.app.visibility.ops;

// 테스트용 가짜 프로세스: 루프백에 HTTP 서버를 열고 정해 둔 응답을 낸다(/internal/metrics, loggen 제어 API).
// 네트워크는 루프백만 쓴다(AGENTS.md §6).

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.clipsplatform.platform.internalauth.InternalToken;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

/** 가짜 HTTP 프로세스. 응답은 바꿀 수 있다(volatile). */
final class FakeProcess implements AutoCloseable {

    /** 응답 하나. */
    record Reply(int status, String contentType, String body, Duration delay) {
        static Reply json(String body) {
            return new Reply(200, "application/json", body, Duration.ZERO);
        }
    }

    /** 받은 요청 하나. */
    record Received(String method, String path, String requestId, String body) {
    }

    private final HttpServer server;
    private volatile Reply reply;
    final List<Received> received = new CopyOnWriteArrayList<>();

    FakeProcess(String path, Reply initial) throws IOException {
        this.reply = initial;
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(path, exchange -> handle(exchange, this.reply));
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
    }

    /**
     * 다른 경로(와 그 밑)에 응답을 하나 더 단다. 받은 요청은 같은 {@link #received}에 쌓인다.
     *
     * @param replies 그 경로의 응답을 고르는 함수(메서드·경로를 받는다). 매 요청마다 불린다
     */
    FakeProcess route(String path, java.util.function.BiFunction<String, String, Reply> replies) {
        server.createContext(path, exchange -> handle(exchange, path.equals(PipelineCollector.METRICS_PATH)
                || DEV_TOKEN.equals(exchange.getRequestHeaders().getFirst(InternalToken.HEADER))
                        ? replies.apply(exchange.getRequestMethod(), exchange.getRequestURI().getPath())
                        : UNAUTHORIZED));
        return this;
    }

    /** 진짜 ingest처럼 지표 밖의 내부 경로는 내부 토큰(시험은 개발 기본값)을 요구한다(FX10). 틀리면 401. */
    private static final String DEV_TOKEN = InternalToken.DEVELOPMENT_DEFAULT; // gitleaks:allow — 개발 기본값 상수(가짜 값)
    private static final Reply UNAUTHORIZED = new Reply(401, "application/problem+json",
            "{\"type\":\"urn:problem:common.unauthorized\",\"title\":\"인증이 없거나 유효하지 않다\",\"status\":401}", Duration.ZERO);

    /** {@code /internal/metrics}를 내는 가짜 프로세스. */
    static FakeProcess metrics(String body) throws IOException {
        return new FakeProcess(PipelineCollector.METRICS_PATH, Reply.json(body));
    }

    void reply(Reply next) {
        this.reply = next;
    }

    URI baseUrl() {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    private void handle(HttpExchange exchange, Reply current) throws IOException {
        byte[] requestBody = exchange.getRequestBody().readAllBytes();
        received.add(new Received(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                exchange.getRequestHeaders().getFirst("X-Request-Id"),
                new String(requestBody, StandardCharsets.UTF_8)));
        if (!current.delay().isZero()) {
            try {
                Thread.sleep(current.delay().toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        byte[] bytes = current.body().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", current.contentType());
        exchange.getResponseHeaders().set("X-Request-Id", "from-fake\r\nInjected: yes".replace("\r\n", ""));
        try {
            exchange.sendResponseHeaders(current.status(), bytes.length == 0 ? -1 : bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        } catch (IOException e) {
            // 클라이언트(수집기)가 시간 상한으로 끊은 경우다. 테스트가 바라는 상황이다.
            exchange.close();
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
