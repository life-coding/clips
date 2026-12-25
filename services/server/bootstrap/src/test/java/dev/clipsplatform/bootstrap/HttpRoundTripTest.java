package dev.clipsplatform.bootstrap;

// 루프백 HTTP 통합 테스트 (H4 완료 기준 2): InMemory 엔진으로 검색·통계·fields·compare 왕복, 오류(problem) 응답,
// 큰 결과 스트리밍, 스트리밍 중 실패의 연결 끊기, 정상 종료.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryEngine;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import dev.clipsplatform.data.query.memory.MemoryRecord;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class HttpRoundTripTest {

    private static final String SEARCH = "/api/v1/logs/search";
    private static final String STATS = "/api/v1/stats/query";
    private static final String COMPARE = "/api/v1/query/compare";
    private static final String FIELDS = "/api/v1/logs/fields";
    private static final String PROBLEM_JSON = "application/problem+json";

    /** 큰 결과의 행 수. 행 하나가 300바이트 안팎이라 쓰기 버퍼(16K자)의 수십 배다. */
    private static final int LARGE = 3000;

    private static final long WAIT_SECONDS = 20;

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private QueryServer server;

    @AfterEach
    void stop() {
        if (server != null) {
            server.close();
        }
    }

    @Test
    @DisplayName("검색: DSL로 조건에 맞는 행만, 측정값과 X-Request-Id와 함께 돌아온다")
    void search() throws Exception {
        start(memoryEngines(30));
        HttpResponse<String> response = post(SEARCH,
                "{\"dsl\":\"action = deny\",\"time_range\":" + Fixture.dayRange() + ",\"limit\":1000}",
                Map.of("X-Request-Id", "rt-search-1"));

        assertEquals(200, response.statusCode());
        assertEquals("application/json", response.headers().firstValue("content-type").orElseThrow());
        assertEquals("rt-search-1", response.headers().firstValue("x-request-id").orElseThrow());
        JsonObject body = Fixture.parse(response.body());
        assertEquals(20, Fixture.size(body, "/rows"));
        assertEquals("memory", Fixture.text(body, "/meta/engine"));
        assertEquals(20, Fixture.number(body, "/meta/returned_rows"));
        assertFalse(response.body().contains(Fixture.INTRUDER), "다른 테넌트의 레코드가 보인다");
    }

    @Test
    @DisplayName("통계: 건수 집계 표가 돌아온다")
    void stats() throws Exception {
        start(memoryEngines(30));
        HttpResponse<String> response = post(STATS,
                "{\"dsl\":\"action = deny\",\"time_range\":" + Fixture.dayRange()
                        + ",\"aggregation\":{\"kind\":\"count\"}}", Map.of());

        assertEquals(200, response.statusCode());
        assertEquals(20, Fixture.number(Fixture.parse(response.body()), "/result/rows/0/0"));
    }

    @Test
    @DisplayName("fields: GET과 질의 문자열이 그대로 전달된다")
    void fields() throws Exception {
        start(memoryEngines(1));
        HttpResponse<String> all = get(FIELDS);
        HttpResponse<String> traffic = get(FIELDS + "?category=traffic");
        HttpResponse<String> unknown = get(FIELDS + "?category=no-such-category");

        assertEquals(200, all.statusCode());
        assertTrue(Fixture.size(Fixture.parse(all.body()), "/fields") > 0);
        assertEquals(200, traffic.statusCode());
        // 질의 파라미터가 QueryApi까지 닿았다는 증거: 사전에 없는 코드는 거절된다.
        assertEquals(400, unknown.statusCode());
        assertEquals(PROBLEM_JSON, unknown.headers().firstValue("content-type").orElseThrow());
    }

    @Test
    @DisplayName("compare: 두 엔진의 결과가 같다고 알린다")
    void compare() throws Exception {
        start(memoryEngines(30));
        HttpResponse<String> response = post(COMPARE,
                "{\"kind\":\"search\",\"engines\":[\"memory\",\"memory-two\"],\"request\":{\"dsl\":\"action = deny\","
                        + "\"time_range\":" + Fixture.dayRange() + "}}", Map.of());

        assertEquals(200, response.statusCode());
        JsonObject body = Fixture.parse(response.body());
        assertEquals(2, Fixture.size(body, "/engines"));
        assertEquals("true", Fixture.at(body, "/results_match").toJson());
    }

    @Test
    @DisplayName("오류는 RFC 9457 본문이다: DSL 오류 400, 모르는 경로 404, 모르는 엔진 503")
    void problems() throws Exception {
        start(memoryEngines(1));
        HttpResponse<String> dsl = post(SEARCH,
                "{\"dsl\":\"action = \",\"time_range\":" + Fixture.dayRange() + "}", Map.of());
        HttpResponse<String> path = get("/api/v1/no-such-endpoint");
        HttpResponse<String> engine = post(SEARCH,
                "{\"dsl\":\"\",\"time_range\":" + Fixture.dayRange() + ",\"engine\":\"lucene\"}", Map.of());

        assertProblem(dsl, 400, ProblemTypes.DSL_PARSE_ERROR);
        assertProblem(path, 404, ProblemTypes.NOT_FOUND);
        assertProblem(engine, 503, ProblemTypes.ENGINE_UNAVAILABLE);
    }

    @Test
    @DisplayName("알람 API(H30)는 설정 저장소가 없으면 503이다 — 모르는 경로(404)로 보이지 않는다")
    void alertingWithoutDatabase() throws Exception {
        start(memoryEngines(1));
        assertProblem(get("/api/v1/alerts"), 503, ProblemTypes.SERVICE_UNAVAILABLE);
        assertProblem(get("/api/v1/notification-channels"), 503, ProblemTypes.SERVICE_UNAVAILABLE);
    }

    @Test
    @DisplayName("보고서 API(H38)는 설정 저장소·작업 실행이 없으면 503이다 — 모르는 경로(404)로 보이지 않는다")
    void reportsWithoutDatabase() throws Exception {
        start(memoryEngines(1));
        assertProblem(get("/api/v1/reports/runs"), 503, ProblemTypes.SERVICE_UNAVAILABLE);
        assertProblem(get("/api/v1/reports/schedules"), 503, ProblemTypes.SERVICE_UNAVAILABLE);
    }

    @Test
    @DisplayName("요청 본문 상한을 넘으면 413(detail에 상한), UTF-8이 아니면 400이다")
    void requestBodyLimits() throws Exception {
        server = ServerApplication.serve(Fixture.config(Map.of()).withMaxRequestBytesForTesting(1024),
                memoryEngines(1), System.nanoTime());
        HttpResponse<String> large = post(SEARCH, "{\"dsl\":\"" + "a".repeat(2000) + "\"}", Map.of());
        HttpResponse<String> notUtf8 = client.send(HttpRequest.newBuilder(uri(SEARCH))
                .POST(HttpRequest.BodyPublishers.ofByteArray(new byte[] {'{', (byte) 0xC3, (byte) 0x28, '}'}))
                .build(), HttpResponse.BodyHandlers.ofString());

        assertProblem(large, 413, ProblemTypes.PAYLOAD_TOO_LARGE);
        assertTrue(large.body().contains("본문이 상한 1024바이트를 넘었다"), large.body());
        assertProblem(notUtf8, 400, ProblemTypes.BAD_REQUEST);
    }

    @Test
    @DisplayName("413은 본문을 끝까지 읽지 않는다: 큰 Content-Length는 읽기 전에, chunked는 상한 + 1바이트에서 거절한다")
    void oversizedBodyIsNotRead() throws Exception {
        server = ServerApplication.serve(Fixture.config(Map.of()).withMaxRequestBytesForTesting(1024),
                memoryEngines(1), System.nanoTime());
        // 1 GB를 보낸다고 선언하고 본문은 한 바이트도 보내지 않는다. 서버가 본문을 기다리면 응답이 오지 않는다.
        String declared = rawExchange("POST " + SEARCH + " HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                + "Content-Type: application/json\r\nContent-Length: 1000000000\r\n\r\n");
        assertTrue(declared.startsWith("HTTP/1.1 413"), declared);
        assertTrue(declared.contains(ProblemTypes.PAYLOAD_TOO_LARGE), declared);
        // 길이를 모르는 본문: 상한을 넘는 조각 하나만 보내고 끝 조각(0)을 보내지 않는다.
        String chunk = "x".repeat(2048);
        String chunked = rawExchange("POST " + SEARCH + " HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                + "Content-Type: application/json\r\nTransfer-Encoding: chunked\r\n\r\n"
                + Integer.toHexString(chunk.length()) + "\r\n" + chunk + "\r\n");
        assertTrue(chunked.startsWith("HTTP/1.1 413"), chunked);
    }

    /**
     * 요청을 보내고 연결을 열어 둔 채(본문을 다 보내지 않은 채) 응답 머리와 본문 일부를 읽는다. 서버가 남은 본문을
     * 기다리면 읽기 시간 초과로 실패한다.
     */
    private String rawExchange(String request) throws IOException {
        try (java.net.Socket socket = new java.net.Socket("127.0.0.1", server.port())) {
            socket.setSoTimeout((int) TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            byte[] buffer = new byte[4096];
            StringBuilder response = new StringBuilder();
            InputStream in = socket.getInputStream();
            while (!response.toString().contains("payload-too-large") && response.length() < 16_384) {
                int read = in.read(buffer);
                if (read < 0) {
                    break;
                }
                response.append(new String(buffer, 0, read, StandardCharsets.UTF_8));
            }
            return response.toString();
        }
    }

    @Test
    @DisplayName("큰 결과는 흘러 나간다: 엔진이 아직 실행 중일 때 클라이언트가 이미 행을 받는다")
    void largeResultStreams() throws Exception {
        CountDownLatch clientSawRows = new CountDownLatch(1);
        AtomicBoolean engineWaitedInVain = new AtomicBoolean();
        long blockAt = LARGE / 3;
        QueryEngine engine = new Fixture.InterceptingEngine("memory", Fixture.records(LARGE), -1, null) {
            @Override
            void afterRow(long rowsPassed) {
                if (rowsPassed == blockAt) {
                    // 응답을 모아 두는 구현이면 클라이언트는 아무것도 못 받고, 여기서 시간이 다 간다.
                    try {
                        if (!clientSawRows.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                            engineWaitedInVain.set(true);
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        };
        start(List.of(engine));

        HttpResponse<InputStream> response = client.send(HttpRequest.newBuilder(uri(SEARCH))
                .POST(HttpRequest.BodyPublishers.ofString("{\"dsl\":\"\",\"time_range\":" + Fixture.dayRange()
                        + ",\"limit\":" + LARGE + "}"))
                .build(), HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, response.statusCode());
        // 길이를 미리 알리지 않는다(chunked). 길이를 안다면 본문을 다 모았다는 뜻이다.
        assertTrue(response.headers().firstValue("content-length").isEmpty());

        String body;
        try (InputStream in = response.body()) {
            byte[] first = in.readNBytes(32 * 1024);
            clientSawRows.countDown();
            body = new String(first, StandardCharsets.UTF_8) + new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }

        assertFalse(engineWaitedInVain.get(), "엔진이 막혀 있는 동안 클라이언트가 행을 하나도 받지 못했다");
        JsonObject parsed = Fixture.parse(body);
        assertEquals(LARGE, Fixture.size(parsed, "/rows"));
        assertEquals(LARGE, Fixture.number(parsed, "/meta/returned_rows"));
    }

    @Test
    @DisplayName("첫 행 전에 엔진이 실패하면 problem 응답이다")
    void failureBeforeFirstRow() throws Exception {
        start(List.of(new Fixture.InterceptingEngine("memory", Fixture.records(10), 0,
                ProblemTypes.LIMIT_EXCEEDED)));
        HttpResponse<String> response = post(SEARCH,
                "{\"dsl\":\"\",\"time_range\":" + Fixture.dayRange() + "}", Map.of());
        assertProblem(response, 422, ProblemTypes.LIMIT_EXCEEDED);
    }

    @Test
    @DisplayName("첫 행 뒤에 엔진이 실패하면 응답을 끝맺지 않고 연결을 끊는다: 클라이언트는 전송 오류를 본다")
    void failureAfterFirstRowCutsConnection() throws Exception {
        start(List.of(new Fixture.InterceptingEngine("memory", Fixture.records(LARGE), LARGE / 2,
                ProblemTypes.LIMIT_EXCEEDED)));
        HttpRequest request = HttpRequest.newBuilder(uri(SEARCH))
                .POST(HttpRequest.BodyPublishers.ofString("{\"dsl\":\"\",\"time_range\":" + Fixture.dayRange()
                        + ",\"limit\":" + LARGE + "}"))
                .build();

        HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, response.statusCode());
        assertThrows(IOException.class, () -> {
            try (InputStream in = response.body()) {
                in.readAllBytes();
            }
        });
        // 서버 쪽 실패로 끊은 응답은 query.stream_aborted_total과 엔진 몫에 하나씩 센다(S4).
        JsonObject metrics = Fixture.parse(get(MetricsHandler.PATH).body());
        assertEquals(1L, Fixture.number(metrics, "/query/stream_aborted_total"));
        assertEquals("memory", Fixture.text(metrics, "/query/by_engine/0/engine"));
        assertEquals(1L, Fixture.number(metrics, "/query/by_engine/0/stream_aborted_total"));
        // 끊은 응답이 있어도 종료가 유예(10초)를 꽉 채워 기다리지 않는다(QueryServer.close 주석).
        long closeStarted = System.nanoTime();
        server.close();
        server = null;
        assertTrue(Duration.ofNanos(System.nanoTime() - closeStarted).toSeconds() < 5, "끊은 응답 뒤 종료가 늦다");
    }

    @Test
    @DisplayName("정상 종료: 진행 중인 요청은 끝까지 응답받고, 그 뒤에는 새 연결을 받지 않는다")
    void gracefulShutdown() throws Exception {
        CountDownLatch reached = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        QueryEngine engine = new Fixture.InterceptingEngine("memory", Fixture.records(50), -1, null) {
            @Override
            void afterRow(long rowsPassed) {
                if (rowsPassed == 1) {
                    reached.countDown();
                    try {
                        release.await(WAIT_SECONDS, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        };
        start(List.of(engine));
        CompletableFuture<HttpResponse<String>> inFlight = client.sendAsync(HttpRequest.newBuilder(uri(SEARCH))
                .POST(HttpRequest.BodyPublishers.ofString("{\"dsl\":\"\",\"time_range\":" + Fixture.dayRange() + "}"))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertTrue(reached.await(WAIT_SECONDS, TimeUnit.SECONDS));

        URI later = uri(SEARCH);
        Thread closing = Thread.ofPlatform().start(server::close);
        // close가 리스너를 닫을 시간을 준 뒤 막힌 요청을 풀어 준다.
        Thread.sleep(300);
        release.countDown();
        HttpResponse<String> response = inFlight.get(WAIT_SECONDS, TimeUnit.SECONDS);
        closing.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));

        assertEquals(200, response.statusCode());
        assertEquals(50, Fixture.number(Fixture.parse(response.body()), "/meta/returned_rows"));
        HttpClient fresh = HttpClient.newHttpClient();
        assertThrows(IOException.class, () -> fresh.send(HttpRequest.newBuilder(later).GET().build(),
                HttpResponse.BodyHandlers.ofString()));
        server = null;
    }

    private void start(List<? extends QueryEngine> engines) throws IOException {
        server = ServerApplication.serve(Fixture.config(Map.of()), engines, System.nanoTime());
    }

    private static List<QueryEngine> memoryEngines(int records) {
        List<MemoryRecord> data = Fixture.records(records);
        return List.of(new InMemoryQueryEngine("memory", data), new InMemoryQueryEngine("memory-two", data));
    }

    private URI uri(String pathAndQuery) {
        return URI.create("http://127.0.0.1:" + server.port() + pathAndQuery);
    }

    private HttpResponse<String> post(String path, String body, Map<String, String> headers)
            throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri(path))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .header("Content-Type", "application/json");
        headers.forEach(builder::header);
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String pathAndQuery) throws IOException, InterruptedException {
        return client.send(HttpRequest.newBuilder(uri(pathAndQuery)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static void assertProblem(HttpResponse<String> response, int status, String type) {
        assertEquals(status, response.statusCode(), response.body());
        assertEquals(PROBLEM_JSON, response.headers().firstValue("content-type").orElseThrow());
        JsonObject body = Fixture.parse(response.body());
        assertEquals(type, Fixture.text(body, "/type"));
        assertEquals(response.headers().firstValue("x-request-id").orElseThrow(),
                Fixture.text(body, "/request_id"));
    }
}
