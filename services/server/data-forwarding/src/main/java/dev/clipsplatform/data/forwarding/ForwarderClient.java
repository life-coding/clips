package dev.clipsplatform.data.forwarding;

// server → forwarder 내부 호출 (forwarding.yaml /internal/forwarding/preview·test, ops-metrics.yaml GET /internal/metrics).
//
// forwarder의 내부 포트(기본 127.0.0.1:9401)는 루프백 평문이고, 요청마다 내부 토큰을 보낸다(FX10, common.yaml internalToken —
// 미리 보기·테스트는 토큰을 요구하고 지표는 요구하지 않지만 한 가지로 보낸다). 응답은 다른 프로세스의 값이라
// 크기 상한까지만 읽고(자원 고갈 방지), 해석은 부르는 쪽이 다시 검증한다.

import dev.clipsplatform.platform.internalauth.InternalToken;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;

/** 호출기. 스레드 안전하다(HttpClient가 스레드 안전하다). */
final class ForwarderClient implements AutoCloseable {

    static final String METRICS_PATH = "/internal/metrics";
    static final String PREVIEW_PATH = "/internal/forwarding/preview";
    static final String TEST_PATH = "/internal/forwarding/test";

    private static final Duration CONNECT_TIMEOUT = Duration.ofMillis(500);

    private final URI base;
    private final HttpClient http;
    private final InternalToken internalToken;

    /**
     * @param base {@code http://host:port}(검증은 설정이 한다)
     * @param internalToken forwarder 내부 API에 보낼 공유 토큰
     */
    ForwarderClient(URI base, InternalToken internalToken) {
        this.base = base;
        this.internalToken = java.util.Objects.requireNonNull(internalToken);
        this.http = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER).build();
    }

    /**
     * 응답 하나.
     *
     * @param status HTTP 상태
     * @param body 본문(UTF-8). 상한을 넘었으면 {@link #tooLarge}
     * @param tooLarge 본문이 상한을 넘었다 — 본문을 쓰지 않는다
     */
    record Reply(int status, String body, boolean tooLarge) {
    }

    /**
     * GET 하나.
     *
     * @return 응답. 연결·시간 초과면 빈 값
     */
    Optional<Reply> get(String path, Duration timeout, int maxBytes) {
        return send(HttpRequest.newBuilder(base.resolve(path)).timeout(timeout)
                .header(InternalToken.HEADER, internalToken.value()).GET().build(), maxBytes);
    }

    /** POST JSON 하나. 연결·시간 초과면 빈 값. */
    Optional<Reply> post(String path, String json, Optional<String> requestId, Duration timeout, int maxBytes) {
        HttpRequest.Builder request = HttpRequest.newBuilder(base.resolve(path)).timeout(timeout)
                .header("Content-Type", "application/json").header(InternalToken.HEADER, internalToken.value())
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8));
        requestId.ifPresent(id -> request.header("X-Request-Id", id));
        return send(request.build(), maxBytes);
    }

    private Optional<Reply> send(HttpRequest request, int maxBytes) {
        try {
            HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream in = response.body()) {
                byte[] bytes = in.readNBytes(maxBytes + 1);
                if (bytes.length > maxBytes) {
                    return Optional.of(new Reply(response.statusCode(), "", true));
                }
                return Optional.of(new Reply(response.statusCode(), new String(bytes, StandardCharsets.UTF_8), false));
            }
        } catch (IOException e) {
            // 연결 거부·시간 초과·끊김. 부르는 쪽이 "forwarder를 쓸 수 없다"로 바꾼다 — 원인 문장(주소가 섞인다)은 쓰지 않는다.
            return Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }

    @Override
    public void close() {
        http.close();
    }
}
