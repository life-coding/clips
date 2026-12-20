package dev.clipsplatform.bootstrap;

// 실제 HTTP(루프백) 위의 운영 API: 조립(설정 → OpsApi → 바인딩), SSE 프레임, 종료 때 SSE가 서버를 붙잡지 않는 것,
// 그리고 304 응답에서 JDK HttpServer가 경고를 남기지 않는 것(H3 남은 문제).

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class OpsHttpTest {

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @Test
    @DisplayName("GET /api/v1/ops/pipeline: server 자신이 ok인 스냅샷, 설정에서 뺀 대상은 not_configured")
    void pipelineOverHttp() throws Exception {
        try (QueryServer server = serve(Map.of(ServerConfig.OPS_TARGETS, "store-lucene="))) {
            HttpResponse<String> response = awaitSnapshot(server);
            JsonObject body = Fixture.parse(response.body());
            assertEquals("server", Fixture.text(body, "/processes/0/process"));
            assertEquals("ok", Fixture.text(body, "/processes/0/status"));
            assertEquals("jvm", Fixture.text(body, "/processes/0/runtime"));
            assertEquals("not_configured", Fixture.text(body, "/processes/1/status"));
            assertEquals("server", Fixture.text(body, "/resources/0/process"));
        }
    }

    @Test
    @DisplayName("SSE: event·id·data 프레임이 1초마다 오고, 서버 종료가 열린 스트림을 기다리며 멈추지 않는다")
    void streamOverHttp() throws Exception {
        QueryServer server = serve(Map.of());
        try {
            HttpResponse<InputStream> response = client.send(HttpRequest.newBuilder(
                    uri(server, "/api/v1/ops/pipeline/stream")).header("X-Request-Id", "sse-1").GET().build(),
                    HttpResponse.BodyHandlers.ofInputStream());
            assertEquals(200, response.statusCode());
            assertEquals("text/event-stream", response.headers().firstValue("Content-Type").orElseThrow());
            assertEquals("sse-1", response.headers().firstValue("X-Request-Id").orElseThrow());
            BufferedReader reader = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8));
            List<String> first = readEvent(reader);
            List<String> second = readEvent(reader);
            for (List<String> event : List.of(first, second)) {
                assertEquals("event: snapshot", event.get(0));
                JsonObject data = Fixture.parse(event.get(2).substring("data: ".length()));
                long id = Long.parseLong(event.get(1).substring("id: ".length()));
                assertEquals(Instant.parse(Fixture.text(data, "/collected_at")).toEpochMilli(), id);
            }
            assertTrue(Long.parseLong(second.get(1).substring(4)) > Long.parseLong(first.get(1).substring(4)));

            long started = System.nanoTime();
            server.close();
            long closeMillis = Duration.ofNanos(System.nanoTime() - started).toMillis();
            // 종료 유예는 10초(Fixture). SSE를 먼저 닫지 않으면 유예를 꽉 채운다.
            assertTrue(closeMillis < 5_000, "종료가 열린 SSE에 붙잡혔다: " + closeMillis + "ms");
            // 서버가 스트림을 정상 종료했으므로 클라이언트는 본문 끝을 본다.
            assertEquals(null, reader.readLine());
        } finally {
            server.close();
        }
    }

    @Test
    @DisplayName("loadgen: 기본(제품) 설정이면 GET·PUT 모두 404, 개발 설정으로 켜면 경고 로그를 남기고 기존 위임 동작이다")
    void loadgenDevOnly() throws Exception {
        try (QueryServer server = serve(Map.of())) {
            assertEquals(404, loadgen(server, "GET", null).statusCode());
            assertEquals(404, loadgen(server, "PUT", "{\"action\":\"stop\"}").statusCode());
        }

        Logger ops = Logger.getLogger("dev.clipsplatform.app.visibility.ops.OpsApi");
        List<String> warnings = new ArrayList<>();
        Handler capture = new Handler() {
            @Override
            public void publish(LogRecord record) {
                if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
                    warnings.add(String.valueOf(record.getMessage()));
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        ops.addHandler(capture);
        // 주소는 Fixture가 비워 둔다 — 켜도 실제 loggen을 부르지 않고 "닿을 수 없음" 응답(기존 동작)이 나온다.
        try (QueryServer server = serve(Map.of(ServerConfig.OPS_LOADGEN_ENABLED, "true"))) {
            HttpResponse<String> get = loadgen(server, "GET", null);
            assertEquals(200, get.statusCode());
            assertEquals("unavailable", Fixture.text(Fixture.parse(get.body()), "/state"));
            assertEquals(503, loadgen(server, "PUT", "{\"action\":\"stop\"}").statusCode());
        } finally {
            ops.removeHandler(capture);
        }
        assertTrue(warnings.stream().anyMatch(message -> message.contains("/api/v1/ops/loadgen")),
                "켰는데 경고 로그가 없다: " + warnings);
    }

    private HttpResponse<String> loadgen(QueryServer server, String method, String body) throws Exception {
        HttpRequest.BodyPublisher publisher = body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body);
        HttpRequest.Builder request = HttpRequest.newBuilder(uri(server, "/api/v1/ops/loadgen"))
                .method(method, publisher);
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    @DisplayName("304 응답은 본문 없음(-1)으로 보내 JDK HttpServer가 경고를 남기지 않는다")
    void notModifiedWithoutWarning() throws Exception {
        Logger jdk = Logger.getLogger("com.sun.net.httpserver");
        List<String> warnings = new ArrayList<>();
        Handler capture = new Handler() {
            @Override
            public void publish(LogRecord record) {
                if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
                    warnings.add(String.valueOf(record.getMessage()));
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        jdk.addHandler(capture);
        try (QueryServer server = serve(Map.of())) {
            HttpResponse<String> first = client.send(HttpRequest.newBuilder(uri(server, "/api/v1/dictionaries"))
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, first.statusCode());
            String etag = first.headers().firstValue("ETag").orElseThrow();
            HttpResponse<String> second = client.send(HttpRequest.newBuilder(uri(server, "/api/v1/dictionaries"))
                    .header("If-None-Match", etag).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(304, second.statusCode());
            assertEquals("", second.body());
            assertEquals(etag, second.headers().firstValue("ETag").orElseThrow());
            assertTrue(second.headers().firstValue("X-Request-Id").isPresent());
        } finally {
            jdk.removeHandler(capture);
        }
        assertEquals(List.of(), warnings);
    }

    private QueryServer serve(Map<String, String> extra) throws Exception {
        return ServerApplication.serve(Fixture.config(extra), List.of(new InMemoryQueryEngine(List.of())),
                System.nanoTime());
    }

    /** 첫 수집은 기동 직후 곧바로 한다. 그 전에 부르면 503이므로 잠깐 기다린다. */
    private HttpResponse<String> awaitSnapshot(QueryServer server) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (true) {
            HttpResponse<String> response = client.send(HttpRequest.newBuilder(uri(server, "/api/v1/ops/pipeline"))
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200 || System.nanoTime() > deadline) {
                assertEquals(200, response.statusCode(), response.body());
                return response;
            }
            Thread.sleep(50);
        }
    }

    /** 빈 줄까지 한 이벤트. keep-alive 주석은 건너뛴다. */
    private static List<String> readEvent(BufferedReader reader) throws Exception {
        List<String> lines = new ArrayList<>();
        while (true) {
            String line = reader.readLine();
            assertNotNull(line, "스트림이 일찍 끝났다");
            if (line.isEmpty()) {
                if (!lines.isEmpty()) {
                    return lines;
                }
                continue;
            }
            if (!line.startsWith(":")) {
                lines.add(line);
            }
        }
    }

    private static URI uri(QueryServer server, String path) {
        return URI.create("http://127.0.0.1:" + server.port() + path);
    }
}
