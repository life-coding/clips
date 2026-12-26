package dev.clipsplatform.data.realtime;

// FX10: realtime 내부 포트의 상태 경로는 내부 토큰을 요구하고(없음·틀림 401, 상태를 만들지 않는다), 지표는 토큰 없이 연다.

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.clipsplatform.platform.internalauth.InternalToken;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class InternalTokenGateTest {

    private static final String TOKEN = "dev-not-a-real-internal-test-token-0123"; // gitleaks:allow — 명백한 가짜 값

    @Test
    void 상태는_토큰이_있어야_하고_지표는_없어도_된다() throws Exception {
        // 상태를 만드는 원천(엔진·적재기)은 비워 둔다 — 토큰이 없는 요청이 상태 만들기에 닿으면 500이 되어 드러난다.
        InternalServer.Sources sources = new InternalServer.Sources(null, null, null, new RealtimeMetrics(),
                Optional.empty(), Instant.now(), Clock.systemUTC());
        HttpClient http = HttpClient.newHttpClient();
        try (InternalServer server = InternalServer.start(0, sources, InternalToken.of(TOKEN))) {
            URI base = URI.create("http://127.0.0.1:" + server.port());
            assertEquals(401, http.send(HttpRequest.newBuilder(base.resolve(InternalServer.STATE_PATH)).GET().build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode());
            assertEquals(401, http.send(HttpRequest.newBuilder(base.resolve(InternalServer.STATE_PATH))
                    .header(InternalToken.HEADER, InternalToken.DEVELOPMENT_DEFAULT).GET().build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode());
            assertEquals(200, http.send(HttpRequest.newBuilder(base.resolve(InternalServer.METRICS_PATH)).GET().build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode());
        }
    }
}
