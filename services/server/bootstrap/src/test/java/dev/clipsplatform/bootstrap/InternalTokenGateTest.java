package dev.clipsplatform.bootstrap;

// FX10: server 내부 포트의 모든 경로(설정·알람·전송)는 내부 토큰을 요구한다. 없음·틀림은 같은 401이고 본문을 읽지 않는다.
// 토큰이 맞으면 원래 처리로 간다(여기서는 알람·전송 API를 꽂지 않아 503 — DB 없이 볼 수 있는 응답이다).

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.platform.internalauth.InternalToken;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class InternalTokenGateTest {

    private static final String TOKEN = "dev-not-a-real-internal-test-token-0123"; // gitleaks:allow — 명백한 가짜 값

    private final HttpClient http = HttpClient.newHttpClient();
    private InternalServer server;

    @BeforeEach
    void start() throws Exception {
        // 설정 API는 DB가 있어야 만든다. 토큰이 없는 요청은 그 처리에 닿지 않아야 하므로 비워 둔다 — 닿으면 500이 되어 드러난다.
        server = InternalServer.start(0, null, InternalToken.of(TOKEN));
    }

    @AfterEach
    void stop() {
        server.close();
    }

    private HttpResponse<String> post(String path, Map<String, String> headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("{}"));
        headers.forEach(request::header);
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void 토큰이_없거나_틀리면_모든_경로가_401이다() throws Exception {
        List<String> paths = List.of("/internal/config/applied", "/internal/config/snapshot", "/internal/alerting/firings",
                "/internal/alerting/rules/snapshot", "/internal/forwarding/snapshot", "/internal/forwarding/applied");
        for (String path : paths) {
            HttpResponse<String> missing = post(path, Map.of());
            HttpResponse<String> wrong = post(path, Map.of(InternalToken.HEADER, TOKEN + "x"));
            HttpResponse<String> devDefault = post(path, Map.of(InternalToken.HEADER, InternalToken.DEVELOPMENT_DEFAULT));
            for (HttpResponse<String> response : List.of(missing, wrong, devDefault)) {
                assertEquals(401, response.statusCode(), path);
                assertTrue(response.body().contains("urn:problem:common.unauthorized"), path);
                assertFalse(response.body().contains(TOKEN), "응답에 토큰이 나왔다");
            }
            // 없음과 틀림이 같은 본문이다(이유를 가르지 않는다). request_id는 둘 다 없어서 "-"다.
            assertEquals(missing.body(), wrong.body(), path);
        }
    }

    @Test
    void 토큰이_맞으면_원래_처리로_간다() throws Exception {
        assertEquals(503, post("/internal/alerting/firings", Map.of(InternalToken.HEADER, TOKEN)).statusCode());
        assertEquals(503, post("/internal/forwarding/applied", Map.of(InternalToken.HEADER, TOKEN)).statusCode());
    }
}
