package dev.clipsplatform.data.lucene;

// 프로세스 조립 시험: 실제 C3 소비자 런너가 Go writer가 만든 픽스처 저널(journal/go/store/testdata/journal-v1)을 읽어
// LuceneStoreWriter에 넘기고, 조회 API와 /internal/metrics가 뜬다. 재시작하면 커밋 지점부터 다시 받는다.
//
// 픽스처의 레코드는 런너 시나리오용이라 스키마에 없는 field_id(30, 31 …)와 목록 필드를 담고 있다. 그래서
// 레코드는 전부 PARTIAL로 거절되어야 한다 — 조용히 필드를 빼고 넣지 않는다는 것을 여기서 함께 본다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.engine.remote.RemoteEngineConfig;
import dev.clipsplatform.data.query.engine.remote.RemoteQueryEngine;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import dev.clipsplatform.data.store.ConsumerRunnerConfig;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StoreLuceneProcessTest {

    /** 픽스처: offset 0~11, FLAG_SKIP_STORE는 2·3·11 (scenarios.json). */
    private static final long FIXTURE_NEXT_OFFSET = 12;
    private static final long FIXTURE_STORED = 9;

    @TempDir
    Path dir;

    @Test
    @DisplayName("런너 + 저장 + 조회 + 지표가 함께 뜨고, 재시작하면 커밋 지점부터 이어 받는다")
    void runsAndRestarts() throws Exception {
        Path journal = copyFixtureJournal(dir.resolve("journal"));
        StoreLuceneConfig config = new StoreLuceneConfig(journal.resolve("primary"), Optional.empty(),
                dir.resolve("index"), InetAddress.getLoopbackAddress(), 0, Duration.ofDays(36_500),
                Duration.ofMillis(100), 2);
        ConsumerRunnerConfig fast = ConsumerRunnerConfig.builder()
                .maxBatchWait(Duration.ofMillis(50))
                .flushInterval(Duration.ofMillis(50))
                .commitInterval(Duration.ofMillis(50))
                .build();

        try (StoreLuceneProcess process = StoreLuceneProcess.start(config, fast)) {
            waitUntil(() -> process.runnerMetrics().committedNextOffset() == FIXTURE_NEXT_OFFSET);
            assertEquals(FIXTURE_STORED, process.writer().recordsRejected());
            assertEquals(0, process.writer().documentsAdded());

            try (RemoteQueryEngine remote = new RemoteQueryEngine(
                    RemoteEngineConfig.of("lucene", URI.create("http://127.0.0.1:" + process.port())))) {
                assertTrue(remote.available());
            }
            waitUntil(() -> metricsOf(process).toJson().contains("\"errors_total\":" + FIXTURE_STORED));
            JsonObject metrics = metricsOf(process);
            assertEquals("store-lucene", text(metrics, "process"));
            JsonObject stage = (JsonObject) ((JsonArray) metrics.find("stages").orElseThrow()).get(0);
            assertEquals("store_insert", text(stage, "stage"));
            JsonObject consumer = (JsonObject) ((JsonArray) metrics.find("consumers").orElseThrow()).get(0);
            assertEquals("store", text(consumer, "consumer"));
            assertEquals(FIXTURE_NEXT_OFFSET, ((JsonNumber) consumer.find("committed_next_offset").orElseThrow())
                    .longValue());
            JsonObject io = (JsonObject) metrics.find("io").orElseThrow();
            assertTrue(io.has("store_disk_used_bytes") && io.has("store_merges_running"));
            // S18: 새로 고침 나이·실패 수(G23).
            assertTrue(io.has("store_last_refresh_age_seconds"));
            assertEquals(0L, ((JsonNumber) io.find("store_refresh_failures_total").orElseThrow()).longValue());
            JsonObject latency = (JsonObject) metrics.find("latency").orElseThrow();
            // 검색 가능해진 문서가 없으니 지연은 모른다. 0이 아니라 null이다.
            assertEquals("null", latency.find("recv_to_searchable_p50_ms").orElseThrow().toJson());
        }

        // 재시작: 런너는 커밋 지점(12)에서 시작하므로 같은 레코드를 다시 받지 않는다.
        try (StoreLuceneProcess restarted = StoreLuceneProcess.start(config, fast)) {
            waitUntil(() -> restarted.runnerMetrics().state().name().equals("RUNNING"));
            Thread.sleep(300);
            assertEquals(FIXTURE_NEXT_OFFSET, restarted.runnerMetrics().committedNextOffset());
            assertEquals(0, restarted.writer().recordsRejected() + restarted.writer().documentsAdded());
        }
    }

    @Test
    @DisplayName("새로 고침의 OOM: 처리기(기본은 프로세스 종료)를 부르고, 조회를 '쓸 수 없음'으로 알리며, 지표에 실패가 보인다 (G23)")
    void outOfMemoryInRefreshFailsFast() throws Exception {
        Path journal = copyFixtureJournal(dir.resolve("journal"));
        StoreLuceneConfig config = new StoreLuceneConfig(journal.resolve("primary"), Optional.empty(),
                dir.resolve("index"), InetAddress.getLoopbackAddress(), 0, Duration.ofDays(36_500),
                Duration.ofMillis(50), 2);
        java.util.List<VirtualMachineError> fatal = new java.util.concurrent.CopyOnWriteArrayList<>();
        try (StoreLuceneProcess process = StoreLuceneProcess.start(config, ConsumerRunnerConfig.defaults(), fatal::add)) {
            assertTrue(process.available());
            process.index().injectRefreshFault(() -> {
                throw new OutOfMemoryError("시험: 새로 고침 중 힙 부족");
            });
            waitUntil(() -> !fatal.isEmpty());
            assertTrue(fatal.get(0) instanceof OutOfMemoryError);
            assertTrue(!process.available(), "JVM 오류 뒤에는 조회를 받지 않는다(멈춘 결과를 내지 않는다)");
            try (RemoteQueryEngine remote = new RemoteQueryEngine(
                    RemoteEngineConfig.of("lucene", URI.create("http://127.0.0.1:" + process.port())))) {
                assertTrue(!remote.available(), "server가 보는 엔진 상태도 내려간다");
            }
            waitUntil(() -> {
                JsonObject io = (JsonObject) metricsOf(process).find("io").orElseThrow();
                return ((JsonNumber) io.find("store_refresh_failures_total").orElseThrow()).longValue() >= 2;
            });
        }
    }

    private static JsonObject metricsOf(StoreLuceneProcess process) {
        try (HttpClient http = HttpClient.newHttpClient()) {
            HttpResponse<String> response = http.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + process.port() + "/internal/metrics")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode());
            return (JsonObject) Json.parse(response.body());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String text(JsonObject object, String name) {
        return ((JsonString) object.find(name).orElseThrow()).value();
    }

    private static void waitUntil(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("조건이 15초 안에 참이 되지 않았다");
            }
            Thread.sleep(20);
        }
    }

    /** 픽스처 저널을 복사한다. 테스트가 offset 파일을 쓰므로 원본을 쓰지 않는다. */
    private static Path copyFixtureJournal(Path target) throws IOException {
        Path source = Path.of(System.getProperty("clips.storeScenarioDir"), "journal-v1");
        try (Stream<Path> paths = Files.walk(source)) {
            paths.forEach(path -> {
                Path dest = target.resolve(source.relativize(path).toString());
                try {
                    if (Files.isDirectory(path)) {
                        Files.createDirectories(dest);
                    } else {
                        Files.copy(path, dest);
                    }
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        }
        // writer가 만드는 빈 consumers/는 git에 없다(운영에서는 writer가 먼저 만든다).
        Files.createDirectories(target.resolve("primary").resolve("received").resolve("consumers"));
        return target;
    }
}
