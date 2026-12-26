package dev.clipsplatform.bootstrap;

// server의 내부 전용 포트: GET /internal/config/snapshot, POST /internal/config/applied (spec/openapi/ingest-config.yaml),
// POST /internal/alerting/firings (alerting.yaml), GET /internal/forwarding/snapshot, POST /internal/forwarding/applied (forwarding.yaml).
//
// 공개 API 포트(platform.http.port)와 나눈다 — /internal/을 바깥에 열지 않으려고(ADR-0008). 바인드는 루프백 고정이다.
// 루프백만으로는 같은 장비의 다른 계정·프로세스를 막지 못하므로 모든 경로가 내부 토큰(X-Internal-Token, common.yaml internalToken)을
// 요구한다(FX10). 본문을 읽기 전에 보고, 없음·틀림은 이유 없이 401이다. long-poll(최대 60초)이 요청 스레드를 붙잡으므로 가상 스레드다.

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.clipsplatform.data.alerting.AlertingApi;
import dev.clipsplatform.data.alerting.Firing;
import dev.clipsplatform.data.forwarding.InternalForwardingApi;
import dev.clipsplatform.data.ingestconfig.InternalConfigApi;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.platform.internalauth.InternalToken;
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
import java.util.concurrent.atomic.AtomicReference;

/** 내부 포트 HTTP 서버. {@link #close()}는 한 번만 효과가 있고 스레드 안전하다. */
final class InternalServer implements AutoCloseable {

    /** 내부 경로의 앞부분(이 아래만 연다). */
    static final String PREFIX = "/internal/config/";

    /** 알람 내부 경로의 앞부분(H30, alerting.yaml internal 태그). realtime이 발동을 넘긴다. */
    static final String ALERTING_PREFIX = "/internal/alerting/";

    private final HttpServer server;
    private final ExecutorService executor;
    private final AtomicBoolean closed = new AtomicBoolean();
    /** 알람 API. 조립 순서상 내부 포트가 먼저 뜨므로 나중에 꽂는다. 꽂기 전에는 503이다. */
    private final AtomicReference<AlertingApi> alerting = new AtomicReference<>();
    /** 전송 내부 API(H32 — forwarder의 스냅샷 long-poll·적용 보고). 알람처럼 나중에 꽂고, 꽂기 전에는 503이다. */
    private final AtomicReference<InternalForwardingApi> forwarding = new AtomicReference<>();

    private final InternalToken token;

    private InternalServer(HttpServer server, ExecutorService executor, InternalToken token) {
        this.server = server;
        this.executor = executor;
        this.token = token;
    }

    void useAlerting(AlertingApi api) {
        alerting.set(api);
    }

    void useForwarding(InternalForwardingApi api) {
        forwarding.set(api);
    }

    /**
     * 루프백 {@code port}에 바인딩하고 받기 시작한다.
     *
     * @param port 0이면 빈 포트(테스트)
     * @param token 모든 경로가 요구할 공유 토큰
     * @throws IOException 바인딩할 수 없다
     */
    static InternalServer start(int port, InternalConfigApi api, InternalToken token) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(executor);
        InternalServer internal = new InternalServer(server, executor, token);
        server.createContext(PREFIX, exchange -> internal.guarded(exchange, () -> handle(exchange, api)));
        server.createContext(ALERTING_PREFIX, exchange -> internal.guarded(exchange, () -> internal.handleAlerting(exchange)));
        server.createContext(InternalForwardingApi.PREFIX,
                exchange -> internal.guarded(exchange, () -> internal.handleForwarding(exchange)));
        server.start();
        return internal;
    }

    int port() {
        return server.getAddress().getPort();
    }

    private interface Handler {
        void run() throws IOException;
    }

    /** 토큰이 맞을 때만 {@code handler}를 부른다. 틀리면 본문을 읽지 않고 401로 닫는다. */
    private void guarded(HttpExchange exchange, Handler handler) throws IOException {
        if (token.matches(Optional.ofNullable(exchange.getRequestHeaders().getFirst(InternalToken.HEADER)))) {
            handler.run();
            return;
        }
        try (exchange) {
            unauthorized(exchange);
        }
    }

    /** 401 problem(common.yaml internalToken). 없음과 틀림을 가르지 않고 이유를 적지 않는다 — 받은 값도 쓰지 않는다. */
    private static void unauthorized(HttpExchange exchange) throws IOException {
        String id = requestId(exchange).orElse("-");
        byte[] bytes = JsonObject.builder().put("type", "urn:problem:common.unauthorized")
                .put("title", "인증이 없거나 유효하지 않다").put("status", 401).put("request_id", id).build().toJson()
                .getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/problem+json");
        exchange.getResponseHeaders().set("X-Request-Id", id);
        exchange.sendResponseHeaders(401, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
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
            Optional<String> read = readCapped(exchange.getRequestBody(), InternalConfigApi.MAX_REPORT_BYTES);
            if (read.isEmpty()) {
                tooLarge(exchange, InternalConfigApi.MAX_REPORT_BYTES);
                return;
            }
            String body = read.get();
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

    /** {@code POST /internal/alerting/firings}. 본문 상한 1 MiB(+1바이트까지 읽어 바이트 수로 넘었는지 보고 413). */
    private void handleAlerting(HttpExchange exchange) throws IOException {
        try (exchange) {
            AlertingApi api = alerting.get();
            Optional<String> read = readCapped(exchange.getRequestBody(), Firing.MAX_BATCH_BYTES);
            if (read.isEmpty()) {
                tooLarge(exchange, Firing.MAX_BATCH_BYTES);
                return;
            }
            String body = read.get();
            AlertingApi.Response response;
            if (api == null) {
                String id = requestId(exchange).orElse("-");
                // 요청 ID는 헤더에서 온 값이라 JSON 빌더로 넣는다(글자 이스케이프).
                response = new AlertingApi.Response(503, "application/problem+json", Map.of("X-Request-Id", id),
                        JsonObject.builder().put("type", "urn:problem:common.service-unavailable")
                                .put("title", "하위 구성요소를 쓸 수 없다").put("status", 503)
                                .put("detail", "알람 저장소가 아직 열리지 않았다").put("request_id", id).build().toJson());
            } else {
                response = api.handleInternal(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                        requestId(exchange), body);
            }
            response.headers().forEach((name, value) -> exchange.getResponseHeaders().set(name, value));
            byte[] bytes = response.body().getBytes(StandardCharsets.UTF_8);
            if (bytes.length == 0) {
                exchange.sendResponseHeaders(response.status(), -1);
                return;
            }
            exchange.getResponseHeaders().set("Content-Type", response.contentType());
            exchange.sendResponseHeaders(response.status(), bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        }
    }

    /**
     * {@code GET /internal/forwarding/snapshot}·{@code POST /internal/forwarding/applied}(forwarding.yaml internal). 본문은
     * 보고 상한 + 1바이트까지만 읽는다(넘었으면 바이트 수로 보고 413). long-poll이 이 가상 스레드를 최대 60초 붙잡는다.
     */
    private void handleForwarding(HttpExchange exchange) throws IOException {
        try (exchange) {
            InternalForwardingApi api = forwarding.get();
            Optional<Map<String, List<String>>> parsed = ApiHandler.queryParameters(exchange.getRequestURI().getRawQuery());
            Map<String, String> query = new LinkedHashMap<>();
            parsed.ifPresent(parameters -> parameters.forEach((name, values) -> {
                if (!values.isEmpty()) {
                    query.put(name, values.get(0));
                }
            }));
            Optional<String> read = readCapped(exchange.getRequestBody(), InternalForwardingApi.MAX_REPORT_BYTES);
            if (read.isEmpty()) {
                tooLarge(exchange, InternalForwardingApi.MAX_REPORT_BYTES);
                return;
            }
            String body = read.get();
            dev.clipsplatform.data.forwarding.Response response;
            if (api == null) {
                String id = requestId(exchange).orElse("-");
                response = new dev.clipsplatform.data.forwarding.Response(503, "application/problem+json",
                        Map.of("X-Request-Id", id), JsonObject.builder()
                                .put("type", "urn:problem:common.service-unavailable")
                                .put("title", "하위 구성요소를 쓸 수 없다").put("status", 503)
                                .put("detail", "전송 설정 저장소가 아직 열리지 않았다").put("request_id", id).build().toJson());
            } else {
                // 질의 문자열이 상한을 넘었거나 깨졌으면 같은 400 모양을 api가 만들도록 틀린 값을 넘긴다.
                response = api.handle(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                        parsed.isEmpty() ? Map.of("since", "-1") : query, requestId(exchange), body);
            }
            response.headers().forEach((name, value) -> exchange.getResponseHeaders().set(name, value));
            byte[] bytes = response.body().getBytes(StandardCharsets.UTF_8);
            if (bytes.length == 0) {
                exchange.sendResponseHeaders(response.status(), -1);
                return;
            }
            exchange.getResponseHeaders().set("Content-Type", response.contentType());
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
     * 본문을 상한 + 1바이트까지만 읽고 <b>바이트 수로</b> 넘었는지 본다. 넘었으면 빈 값(413). 글자 수로 비교하면 다바이트 글자가 든 본문은
     * 상한을 넘어도 통과해, 잘린 JSON이 413 대신 400이 된다. 깨진 UTF-8은 대체 문자가 되어 JSON 해석에서 400이 된다.
     */
    static Optional<String> readCapped(InputStream in, int limit) throws IOException {
        byte[] bytes = in.readNBytes(limit + 1);
        return bytes.length > limit ? Optional.empty() : Optional.of(new String(bytes, StandardCharsets.UTF_8));
    }

    /** 413 problem(common.yaml §7). 남은 본문은 읽지 않는다 — 응답 뒤 연결이 닫힌다. */
    private static void tooLarge(HttpExchange exchange, int limit) throws IOException {
        String id = requestId(exchange).orElse("-");
        byte[] bytes = JsonObject.builder().put("type", "urn:problem:common.payload-too-large")
                .put("title", "요청 본문이 너무 크다").put("status", 413)
                .put("detail", "본문 상한은 " + limit + "바이트다").put("request_id", id).build().toJson()
                .getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/problem+json");
        exchange.getResponseHeaders().set("X-Request-Id", id);
        exchange.sendResponseHeaders(413, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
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
