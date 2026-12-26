package dev.clipsplatform.app.visibility.ops;

// SSE: 이벤트 형식, 최신 것만, keep-alive, 연결 수 상한, 정상 종료, 느린 클라이언트 끊기.
// 실제 HTTP 위의 SSE는 bootstrap의 HttpRoundTripTest가 본다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.app.visibility.search.ApiRequest;
import dev.clipsplatform.data.query.json.JsonObject;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

// 닫힘이 연결을 끝내는지를 보려고 try 안에서 일부러 close를 먼저 부른다(close는 여러 번 불러도 된다).
@SuppressWarnings("try")
class SnapshotStreamsTest {

    private static final Duration WAIT = Duration.ofSeconds(5);

    @Test
    @DisplayName("연결하면 최신 스냅샷부터 받고(밀린 것을 몰아 보내지 않는다), 이후 새 스냅샷마다 이벤트 하나다")
    void latestThenNew() throws Exception {
        try (SnapshotStreams streams = new SnapshotStreams(4, Duration.ofSeconds(15), Duration.ofSeconds(10))) {
            for (long i = 1; i <= 3; i++) {
                streams.publish(snapshot(i));
            }
            RecordingSink sink = new RecordingSink();
            CompletableFuture<Void> running = run(streams, sink);

            String first = next(sink);
            assertEquals("event: snapshot\nid: 3000\ndata: {\"seq\":3}\n\n", first);
            assertEquals(200, sink.status);
            assertEquals(SnapshotStreams.CONTENT_TYPE, sink.contentType);
            assertEquals("no-cache", sink.headers.get("Cache-Control"));

            streams.publish(snapshot(4));
            assertEquals("event: snapshot\nid: 4000\ndata: {\"seq\":4}\n\n", next(sink));

            streams.close();
            running.get(WAIT.toSeconds(), TimeUnit.SECONDS);
            assertEquals(0, streams.openConnections());
        }
    }

    @Test
    @DisplayName("세션이 끝나면(다시 본 판정이 거짓) 더 보내지 않고 스트림을 정상 종료한다")
    void endsWhenSessionEnds() throws Exception {
        try (SnapshotStreams streams = new SnapshotStreams(4, Duration.ofSeconds(15), Duration.ofSeconds(10))) {
            java.util.concurrent.atomic.AtomicBoolean alive = new java.util.concurrent.atomic.AtomicBoolean(true);
            streams.publish(snapshot(1));
            RecordingSink sink = new RecordingSink();
            SnapshotStreams.Connection connection = streams.open().orElseThrow();
            CompletableFuture<Void> running = CompletableFuture.runAsync(() -> {
                try {
                    connection.run(sink, new java.util.LinkedHashMap<>(), new SessionCheck(alive::get, Duration.ZERO));
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            });
            assertEquals("event: snapshot\nid: 1000\ndata: {\"seq\":1}\n\n", next(sink));
            alive.set(false);
            streams.publish(snapshot(2));
            running.get(WAIT.toSeconds(), TimeUnit.SECONDS);
            assertTrue(!sink.body.toString().contains("\"seq\":2"), "끝난 세션에는 보내지 않는다: " + sink.body);
            assertEquals(0, streams.openConnections());
        }
    }

    @Test
    @DisplayName("세션 조회가 실패하면(저장소 오류) 끝낸다 — 다시 연결할 때 다시 판정한다")
    void endsWhenSessionLookupFails() {
        SessionCheck check = new SessionCheck(() -> {
            throw new IllegalStateException("저장소 없음");
        }, Duration.ZERO);
        assertTrue(!check.stillAllowed());
        assertTrue(SessionCheck.always().stillAllowed());
    }

    @Test
    @DisplayName("새 스냅샷이 없으면 keep-alive 주석 줄을 보낸다")
    void keepAlive() throws Exception {
        try (SnapshotStreams streams = new SnapshotStreams(4, Duration.ofMillis(50), Duration.ofSeconds(10))) {
            RecordingSink sink = new RecordingSink();
            CompletableFuture<Void> running = run(streams, sink);
            assertEquals(": keep-alive\n\n", next(sink));
            streams.close();
            running.get(WAIT.toSeconds(), TimeUnit.SECONDS);
        }
    }

    @Test
    @DisplayName("연결 수 상한을 넘으면 503 problem이고, 연결이 끝나면 자리가 돌아온다")
    void maxClients() throws Exception {
        OpsSettings settings = new OpsSettings(List.of(), Duration.ofSeconds(1), Duration.ofMillis(800),
                Duration.ofSeconds(5), 3, 1, Duration.ofSeconds(15), Duration.ofSeconds(10), false, Optional.empty(),
                Duration.ofSeconds(1));
        try (OpsApi api = OpsApi.manual(settings, OpsFixture.self(), Clock.systemUTC())) {
            api.collectNow();
            RecordingSink first = new RecordingSink();
            CompletableFuture<Void> running = CompletableFuture.runAsync(() -> stream(api, first));
            JsonObject data = OpsFixture.parse(dataOf(next(first)));
            assertEquals(List.of(), new OpenApiSchema().violations("PipelineSnapshot", data));

            RecordingSink second = OpsFixture.call(api, "GET", OpsApi.STREAM_PATH, "", null);
            assertEquals(503, second.status);
            assertEquals("\"" + OpsProblems.SERVICE_UNAVAILABLE + "\"", OpsFixture.json(second.json(), "/type"));

            api.close();
            running.get(WAIT.toSeconds(), TimeUnit.SECONDS);
            assertEquals(0, api.openStreams());
        }
    }

    @Test
    @DisplayName("쓰기가 상한보다 오래 막히면(읽지 않는 클라이언트) 연결을 끊고 자리를 돌려준다")
    void slowClientIsCut() throws Exception {
        try (SnapshotStreams streams = new SnapshotStreams(1, Duration.ofSeconds(15), Duration.ofMillis(100))) {
            streams.publish(snapshot(1));
            CountDownLatch never = new CountDownLatch(1);
            RecordingSink stuck = new RecordingSink() {
                @Override
                public void flush() throws IOException {
                    // 소켓 버퍼가 찬 쓰기처럼 막힌다. 인터럽트로만 풀린다(실제 소켓 채널과 같다).
                    try {
                        never.await();
                    } catch (InterruptedException e) {
                        throw new InterruptedIOException("인터럽트");
                    }
                }
            };
            long started = System.nanoTime();
            CompletableFuture<Void> running = run(streams, stuck);
            ExecutionException failed = org.junit.jupiter.api.Assertions.assertThrows(ExecutionException.class,
                    () -> running.get(WAIT.toSeconds(), TimeUnit.SECONDS));
            assertInstanceOf(IOException.class, failed.getCause().getCause());
            assertTrue(Duration.ofNanos(System.nanoTime() - started).toMillis() < 3_000);
            assertEquals(0, streams.openConnections());
            assertTrue(streams.open().isPresent(), "끊긴 연결의 자리가 돌아와야 한다");
        }
    }

    private static CompletableFuture<Void> run(SnapshotStreams streams, RecordingSink sink) {
        SnapshotStreams.Connection connection = streams.open().orElseThrow();
        return CompletableFuture.runAsync(() -> {
            try {
                connection.run(sink, new java.util.LinkedHashMap<>(Map.of("Cache-Control", "no-cache")));
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        });
    }

    private static void stream(OpsApi api, RecordingSink sink) {
        try {
            api.handle(new ApiRequest("GET", OpsApi.STREAM_PATH, Map.of(), Map.of(), ""), sink);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static String next(RecordingSink sink) throws InterruptedException {
        String event = sink.flushed.poll(WAIT.toMillis(), TimeUnit.MILLISECONDS);
        assertNotNull(event, "이벤트가 오지 않았다");
        return event;
    }

    private static String dataOf(String event) {
        for (String line : event.split("\n")) {
            if (line.startsWith("data: ")) {
                return line.substring("data: ".length());
            }
        }
        throw new AssertionError("data 줄이 없다: " + event);
    }

    private static CollectedSnapshot snapshot(long sequence) {
        JsonObject body = JsonObject.builder().put("seq", sequence).build();
        return new CollectedSnapshot(sequence, Instant.ofEpochMilli(sequence * 1000), body, body.toJson(), List.of());
    }
}
