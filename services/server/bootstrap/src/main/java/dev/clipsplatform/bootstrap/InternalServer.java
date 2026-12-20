package dev.clipsplatform.bootstrap;

// server의 내부 전용 포트: GET /internal/config/snapshot, POST /internal/config/applied (spec/openapi/ingest-config.yaml).
//
// 공개 API 포트(platform.http.port)와 나눈다 — /internal/을 바깥에 열지 않으려고(ADR-0008). 바인드는 루프백 고정이다.
// 인증 스킴이 없는 경로라 전송 계층(루프백)이 유일한 막이다. long-poll(최대 60초)이 요청 스레드를 붙잡으므로 가상 스레드다.

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.clipsplatform.data.ingestconfig.InternalConfigApi;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/** 내부 포트 HTTP 서버. {@link #close()}는 한 번만 효과가 있고 스레드 안전하다. */
final class InternalServer implements AutoCloseable {

    /** 내부 경로의 앞부분(이 아래만 연다). */
    static final String PREFIX = "/internal/config/";

    private final HttpServer server;
    private final ExecutorService executor;
    private final AtomicBoolean closed = new AtomicBoolean();

    private InternalServer(HttpServer server, ExecutorService executor) {
        this.server = server;
        this.executor = executor;
    }

    /**
     * 루프백 {@code port}에 바인딩하고 받기 시작한다.
     *
     * @param port 0이면 빈 포트(테스트)
     * @throws IOException 바인딩할 수 없다
     */
    static InternalServer start(int port, InternalConfigApi api) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
        server.createContext(PREFIX, exchange -> handle(exchange, api));
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(executor);
        server.start();
        return new InternalServer(server, executor);
    }

    int port() {
        return server.getAddress().getPort();
    }

    private static void handle(HttpExchange exchange, InternalConfigApi api) throws IOException {
        try (exchange) {
            Optional<Map<String, List<String>>> parsed = ApiHandler.queryParameters(exchange.getRequestURI().getRawQuery());
            Map<String, String> query = new LinkedHashMap<>();
            parsed.ifPresent(parameters -> parameters.forEach((name, values) -> {
                if (!values.isEmpty()) {
                    query.put(name, values.get(0));
                }
            }));
            String body = readBody(exchange.getRequestBody());
            InternalConfigApi.Response response = parsed.isEmpty()
                    // 질의 문자열이 상한을 넘었거나 깨졌다. 같은 400 모양을 api가 만들도록 틀린 값을 넘긴다.
                    ? api.handle(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                            Map.of("since", "-1"), requestId(exchange), body)
                    : api.handle(exchange.getRequestMethod(), exchange.getRequestURI().getPath(), query,
                            requestId(exchange), body);
            response.headers().forEach((name, value) -> exchange.getResponseHeaders().set(name, value));
            if (response.body().isEmpty()) {
                exchange.sendResponseHeaders(response.status(), -1);
                return;
            }
            exchange.getResponseHeaders().set("Content-Type", response.contentType());
            byte[] bytes = response.body().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(response.status(), bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        }
    }

    private static Optional<String> requestId(HttpExchange exchange) {
        return Optional.ofNullable(exchange.getRequestHeaders().getFirst("X-Request-Id"));
    }

    /**
     * 본문을 상한 + 1바이트까지만 읽는다. 넘었는지는 api가 길이로 보고 413을 준다(적용 보고 64 KiB).
     * 깨진 UTF-8은 대체 문자가 되어 JSON 해석에서 400이 된다.
     */
    private static String readBody(InputStream in) throws IOException {
        byte[] bytes = in.readNBytes(InternalConfigApi.MAX_REPORT_BYTES + 1);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    /** 새 요청을 받지 않고, 진행 중인 long-poll을 끊는다(ingest는 다시 묻는다). */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        executor.shutdownNow();
        server.stop(0);
    }
}
