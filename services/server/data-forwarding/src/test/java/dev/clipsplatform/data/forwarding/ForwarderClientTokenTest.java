package dev.clipsplatform.data.forwarding;

// FX10: server → forwarder 호출(미리 보기·테스트 전송·지표)은 내부 토큰 헤더를 보낸다. forwarder는 미리 보기·테스트에서 그것을 요구한다.

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.sun.net.httpserver.HttpServer;
import dev.clipsplatform.platform.internalauth.InternalToken;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

class ForwarderClientTokenTest {

    private static final String TOKEN = "dev-not-a-real-internal-test-token-0123"; // gitleaks:allow — 명백한 가짜 값

    @Test
    void 모든_호출에_토큰을_보낸다() throws Exception {
        List<String> seen = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/internal/", exchange -> {
            try (exchange) {
                seen.add(exchange.getRequestURI().getPath() + " " + exchange.getRequestHeaders().getFirst(InternalToken.HEADER));
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(204, -1);
            }
        });
        server.start();
        try (ForwarderClient client = new ForwarderClient(URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                InternalToken.of(TOKEN))) {
            client.post(ForwarderClient.PREVIEW_PATH, "{}", Optional.of("r1"), Duration.ofSeconds(5), 1024);
            client.post(ForwarderClient.TEST_PATH, "{}", Optional.empty(), Duration.ofSeconds(5), 1024);
            client.get(ForwarderClient.METRICS_PATH, Duration.ofSeconds(5), 1024);
        } finally {
            server.stop(0);
        }
        assertEquals(List.of(ForwarderClient.PREVIEW_PATH + " " + TOKEN, ForwarderClient.TEST_PATH + " " + TOKEN,
                ForwarderClient.METRICS_PATH + " " + TOKEN), seen);
    }
}
