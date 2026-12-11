package dev.clipsplatform.app.visibility.ops;

// 가짜 /internal/metrics 서버들(루프백)로 스냅샷 조립, 대상 다운, 시간 상한, 명세 대조를 본다 (H6 완료 기준).

import static dev.clipsplatform.app.visibility.ops.OpsFixture.assertConforms;
import static dev.clipsplatform.app.visibility.ops.OpsFixture.json;
import static dev.clipsplatform.app.visibility.ops.OpsFixture.target;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpConnectTimeoutException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class PipelineCollectorTest {

    private final OpenApiSchema spec = new OpenApiSchema();

    @Test
    @DisplayName("모든 대상이 응답하면 스냅샷이 명세 모양이고, 모르는 필드는 버리고 틀린 값은 0이 아니라 null이다")
    void assemblesSnapshot() throws Exception {
        try (FakeProcess ingest = FakeProcess.metrics(OpsFixture.ingest(Instant.now(), "syslog-udp", 5514));
                FakeProcess lucene = FakeProcess.metrics(OpsFixture.storeLucene(Instant.now()));
                OpsApi api = OpsFixture.api(List.of(target("ingest", "go", ingest.baseUrl()),
                        target("store-lucene", null, lucene.baseUrl())), Optional.empty())) {
            JsonObject snapshot = api.collectNow().body();

            assertConforms(spec, "PipelineSnapshot", snapshot);
            assertEquals("[\"server:ok\",\"ingest/go:ok\",\"store-lucene:ok\"]", statuses(snapshot));
            // 단계도 순서(recv → parse → journal_append → store_insert), 모르는 단계는 빠진다. process를 채운다.
            assertEquals("[\"recv:ingest\",\"parse:ingest\",\"store_insert:store-lucene\"]", stages(snapshot));
            assertFalse(json(snapshot, "/stages/0").contains("bogus"));
            assertFalse(snapshot.toJson().contains("unknown_extra"));
            // 0은 0, null은 null, 범위 밖은 null.
            assertEquals("0", json(snapshot, "/ingest/listeners/0/udp_dropped_total"));
            assertEquals("null", json(snapshot, "/ingest/parse_partial_total"));
            assertEquals("null", json(snapshot, "/resources/1/cpu_percent"));
            assertEquals("null", json(snapshot, "/io/tmpfs_used_ratio"));
            // 같은 역할이 여럿일 수 있으므로 설정의 instance를 자원 행에 채운다.
            assertEquals("\"go\"", json(snapshot, "/resources/1/instance"));
            assertEquals("\"go\"", json(snapshot, "/processes/1/runtime"));
            // 한 원천만 낸 io 값은 그대로, 둘이 같게 낸 값도 그대로.
            assertEquals("2000", json(snapshot, "/io/journal_write_bytes_per_sec"));
            assertEquals("5000", json(snapshot, "/io/store_disk_used_bytes"));
            assertEquals("false", json(snapshot, "/io/spill_active"));
            // S18 새로 고침 지표가 store-lucene에서 그대로 넘어온다(H25).
            assertEquals("0.4", json(snapshot, "/io/store_last_refresh_age_seconds"));
            assertEquals("2", json(snapshot, "/io/store_refresh_failures_total"));
            assertEquals("800", json(snapshot, "/latency/recv_to_searchable_p50_ms"));
            assertEquals("\"store\"", json(snapshot, "/consumers/0/consumer"));
            // 소비자 행의 process는 그 행을 낸 프로세스다. 이름이 하나뿐인 역할은 instance를 생략한다.
            assertEquals("\"store-lucene\"", json(snapshot, "/consumers/0/process"));
            assertFalse(((JsonObject) OpsFixture.at(snapshot, "/consumers/0")).has("instance"));
            assertEquals("1.0", json(snapshot, "/window_seconds"));
            assertEquals("\"2026-12-01T00:00:00Z\"", json(snapshot, "/processes/1/started_at"));
            assertTrue(json(snapshot, "/host/cpu_cores").matches("\\d+"));
        }
    }

    @Test
    @DisplayName("죽은 대상은 unreachable이고, 그 대상이 원천인 값은 0으로 채워지지 않고 빠진다")
    void downTarget() throws Exception {
        try (FakeProcess lucene = FakeProcess.metrics(OpsFixture.storeLucene(Instant.now()));
                OpsApi api = OpsFixture.api(List.of(target("ingest", null, OpsFixture.closedPort()),
                        target("store-lucene", null, lucene.baseUrl())), Optional.empty())) {
            JsonObject snapshot = api.collectNow().body();

            assertConforms(spec, "PipelineSnapshot", snapshot);
            assertEquals("[\"server:ok\",\"ingest:unreachable\",\"store-lucene:ok\"]", statuses(snapshot));
            assertEquals("null", json(snapshot, "/processes/1/collected_at"));
            assertEquals("null", json(snapshot, "/processes/1/age_ms"));
            assertEquals("null", json(snapshot, "/processes/1/started_at"));
            assertEquals("\"연결하지 못했다\"", json(snapshot, "/processes/1/scrape_error"));
            assertFalse(snapshot.has("ingest"), "죽은 ingest의 수신 묶음을 0으로 만들어 내면 안 된다");
            assertEquals("[\"store_insert:store-lucene\"]", stages(snapshot));
            assertFalse(snapshot.has("journal"));
            assertEquals("[\"server\",\"store-lucene\"]", resourceProcesses(snapshot));
            // 살아 있는 대상의 값은 그대로다.
            assertEquals("5000", json(snapshot, "/io/store_disk_used_bytes"));
            assertFalse(((JsonObject) OpsFixture.at(snapshot, "/io")).has("journal_write_bytes_per_sec"));
        }
    }

    @Test
    @DisplayName("주소가 비어 있으면 not_configured다")
    void notConfigured() throws Exception {
        try (OpsApi api = OpsFixture.api(List.of(target("store-lucene", null, null)), Optional.empty())) {
            JsonObject snapshot = api.collectNow().body();
            assertConforms(spec, "PipelineSnapshot", snapshot);
            assertEquals("[\"server:ok\",\"store-lucene:not_configured\"]", statuses(snapshot));
        }
    }

    @Test
    @DisplayName("해석할 수 없는 응답(깨진 JSON, 모양 다름, 다른 프로세스, HTTP 503, 크기 초과)은 error다")
    void errors() throws Exception {
        String big = "{\"process\":\"ingest\",\"pad\":\"" + "x".repeat(BoundedHttp.MAX_RESPONSE_BYTES) + "\"}";
        List<FakeProcess.Reply> replies = List.of(
                FakeProcess.Reply.json("{not json"),
                FakeProcess.Reply.json("{\"process\":\"ingest\"}"),
                FakeProcess.Reply.json(OpsFixture.storeLucene(Instant.now())),
                new FakeProcess.Reply(503, "application/problem+json", "{}", Duration.ZERO),
                FakeProcess.Reply.json(big));
        for (FakeProcess.Reply reply : replies) {
            try (FakeProcess ingest = new FakeProcess(PipelineCollector.METRICS_PATH, reply);
                    OpsApi api = OpsFixture.api(List.of(target("ingest", null, ingest.baseUrl())), Optional.empty())) {
                JsonObject snapshot = api.collectNow().body();
                assertConforms(spec, "PipelineSnapshot", snapshot);
                assertEquals("\"error\"", json(snapshot, "/processes/1/status"), reply.body().substring(0, Math.min(10, reply.body().length())));
                assertFalse(snapshot.has("ingest"));
            }
        }
    }

    @Test
    @DisplayName("프로세스가 내준 collected_at이 오래되었으면 stale이고 값은 쓰지 않는다(age_ms로 알린다)")
    void stale() throws Exception {
        Instant old = Instant.now().minusSeconds(60);
        try (FakeProcess ingest = FakeProcess.metrics(OpsFixture.ingest(old, "syslog-udp", 5514));
                OpsApi api = OpsFixture.api(List.of(target("ingest", null, ingest.baseUrl())), Optional.empty())) {
            JsonObject snapshot = api.collectNow().body();

            assertConforms(spec, "PipelineSnapshot", snapshot);
            assertEquals("\"stale\"", json(snapshot, "/processes/1/status"));
            assertTrue(Long.parseLong(json(snapshot, "/processes/1/age_ms")) >= 59_000);
            assertEquals("\"" + old + "\"", json(snapshot, "/processes/1/collected_at"));
            assertEquals("null", json(snapshot, "/processes/1/started_at"));
            assertFalse(snapshot.has("ingest"), "오래된 값을 계속 내려보내지 않는다(명세 규칙 3)");
            assertEquals("[]", stages(snapshot));
        }
    }

    @Test
    @DisplayName("응답이 늦은 대상은 시간 상한에서 끊고 unreachable — 수집 한 번이 상한을 크게 넘지 않는다")
    void slowTargetTimesOut() throws Exception {
        FakeProcess.Reply slow = new FakeProcess.Reply(200, "application/json",
                OpsFixture.storeLucene(Instant.now()), Duration.ofSeconds(5));
        try (FakeProcess lucene = new FakeProcess(PipelineCollector.METRICS_PATH, slow);
                OpsApi api = OpsApi.manual(OpsFixture.settings(List.of(target("store-lucene", null, lucene.baseUrl())),
                        Duration.ofMillis(200), Optional.empty()), OpsFixture.self(), Clock.systemUTC())) {
            long started = System.nanoTime();
            JsonObject snapshot = api.collectNow().body();
            long tookMillis = Duration.ofNanos(System.nanoTime() - started).toMillis();

            // 요청 timeout과 기다림 상한(둘 다 200ms) 중 어느 쪽이 먼저 끝나도 같은 결과여야 한다. 예전에는 요청
            // timeout이 먼저 끝나면 "연결하지 못했다"가 되어 CI에서 가끔 실패했다(BoundedHttp.timedOut).
            assertEquals("\"unreachable\"", json(snapshot, "/processes/1/status"));
            assertEquals("\"시간 상한(200ms) 안에 응답하지 않았다\"", json(snapshot, "/processes/1/scrape_error"));
            // 2초의 근거: 상한에서 끊으면 ≈200ms, 대상에 묶이면 ≥5초(대상의 지연)다. 둘 사이 가운데쯤에 두어 CI의
            // 스레드 일정 지연(수백 ms)에는 흔들리지 않고, 대상을 기다리는 회귀는 반드시 잡는다.
            assertTrue(tookMillis < 2_000, "수집이 늦은 대상에 묶였다: " + tookMillis + "ms");
        }
    }

    @Test
    @DisplayName("요청 자체의 timeout으로 끝난 실패도 시간 상한으로 분류된다 — 두 타이머의 순서에 결과가 달려 있지 않다")
    void requestTimeoutIsClassifiedAsTimeLimit() throws Exception {
        // 기다림 상한 없이 future를 끝까지 기다려, 요청 timeout이 먼저 끝나는 경로를 항상 탄다(순서 경쟁 없음).
        FakeProcess.Reply slow = new FakeProcess.Reply(200, "application/json",
                OpsFixture.storeLucene(Instant.now()), Duration.ofSeconds(5));
        try (FakeProcess lucene = new FakeProcess(PipelineCollector.METRICS_PATH, slow);
                BoundedHttp http = new BoundedHttp(Duration.ofSeconds(5))) {
            CompletableFuture<?> call = http.send(BoundedHttp.get(
                    URI.create(lucene.baseUrl() + PipelineCollector.METRICS_PATH), Duration.ofMillis(100), "t"));
            ExecutionException failure = assertThrows(ExecutionException.class, call::get);
            assertTrue(BoundedHttp.timedOut(failure.getCause()), String.valueOf(failure.getCause()));
        }
        assertTrue(BoundedHttp.timedOut(new CompletionException(new HttpConnectTimeoutException("connect"))));
        assertFalse(BoundedHttp.timedOut(new ConnectException("refused")));
        assertFalse(BoundedHttp.timedOut(new BoundedHttp.TooLargeException(1)));
        assertFalse(BoundedHttp.timedOut(null));
    }

    @Test
    @DisplayName("ingest 둘(Go·Java): 분포는 코드값별로 더하고, _total은 더하고, 서로 다른 비율은 null이다")
    void twoIngestsMerge() throws Exception {
        Instant now = Instant.now();
        String java = OpsFixture.ingest(now, "syslog-tcp", 6514).replace("\"journal_write_bytes_per_sec\":2000",
                "\"journal_write_bytes_per_sec\":3000").replace("\"runtime\":\"go\"", "\"runtime\":\"jvm\"");
        // 형식 묶음 거절 수(S16)는 Go ingest만 낸다 — 합은 낸 원천의 값이다.
        String goIngest = OpsFixture.ingest(now, "syslog-udp", 5514).replace("\"parse_failed_total\":3,",
                "\"parse_failed_total\":3,\"shape_unmatched_total\":2,");
        try (FakeProcess go = FakeProcess.metrics(goIngest);
                FakeProcess jvm = FakeProcess.metrics(java);
                OpsApi api = OpsFixture.api(List.of(target("ingest", "go", go.baseUrl()),
                        target("ingest", "java", jvm.baseUrl())), Optional.empty())) {
            JsonObject snapshot = api.collectNow().body();

            assertConforms(spec, "PipelineSnapshot", snapshot);
            assertEquals(2, ((JsonArray) OpsFixture.at(snapshot, "/ingest/listeners")).size());
            assertEquals("{\"device_type\":1,\"label\":\"fw\",\"events_total\":120,\"eps\":12}",
                    json(snapshot, "/ingest/by_device_type/0"));
            assertEquals("null", json(snapshot, "/ingest/by_device_type/1/label"));
            assertEquals("6", json(snapshot, "/ingest/parse_failed_total"));
            assertEquals("null", json(snapshot, "/ingest/parse_partial_total"));
            assertEquals("2", json(snapshot, "/ingest/shape_unmatched_total"));
            assertEquals("4", json(snapshot, "/io/spill_events_total"));
            assertEquals("null", json(snapshot, "/io/journal_write_bytes_per_sec"));
            assertEquals("20", json(snapshot, "/ingest/top_n_limit"));
            assertEquals("[\"server\",\"ingest\",\"ingest\"]", resourceProcesses(snapshot));
            assertEquals("\"java\"", json(snapshot, "/resources/2/instance"));
            // 행마다 원천의 process·instance를 채운다(S4 규칙 4). 같은 이름의 행을 합산하지 않는다.
            assertEquals("\"ingest\"", json(snapshot, "/ingest/listeners/0/process"));
            assertEquals("\"go\"", json(snapshot, "/ingest/listeners/0/instance"));
            assertEquals("\"java\"", json(snapshot, "/ingest/listeners/1/instance"));
            assertEquals("\"go\"", json(snapshot, "/journal/streams/0/instance"));
            assertEquals("\"java\"", json(snapshot, "/journal/streams/1/instance"));
            assertEquals("\"ingest\"", json(snapshot, "/journal/streams/1/process"));
            assertEquals("[\"recv:ingest/go\",\"recv:ingest/java\",\"parse:ingest/go\",\"parse:ingest/java\"]",
                    items(snapshot, "stages").stream().map(stage -> "\"" + text(stage, "stage") + ":"
                            + text(stage, "process") + "/" + text(stage, "instance") + "\"")
                            .collect(Collectors.joining(",", "[", "]")));
        }
    }

    @Test
    @DisplayName("server의 query 묶음(끊긴 스트림 수)이 스냅샷의 query로 옮겨지고, 다른 프로세스의 query는 섞지 않는다 (S4)")
    void queryMetricsFromServer() throws Exception {
        String selfWithQuery = "{\"process\":\"server\",\"collected_at\":\"" + Instant.now()
                + "\",\"window_seconds\":1,\"query\":{\"stream_aborted_total\":3,\"bogus\":1,"
                + "\"by_engine\":[{\"engine\":\"lucene\",\"stream_aborted_total\":2},"
                + "{\"engine\":\"clickhouse\",\"stream_aborted_total\":1}]}}";
        String luceneWithQuery = OpsFixture.storeLucene(Instant.now())
                .replaceFirst("\\{", "{\"query\":{\"stream_aborted_total\":99},");
        try (FakeProcess lucene = FakeProcess.metrics(luceneWithQuery);
                OpsApi api = OpsApi.manual(OpsFixture.settings(List.of(target("store-lucene", null, lucene.baseUrl())),
                        Duration.ofMillis(800), Optional.empty()), () -> selfWithQuery, Clock.systemUTC())) {
            JsonObject snapshot = api.collectNow().body();

            assertConforms(spec, "PipelineSnapshot", snapshot);
            assertEquals("{\"stream_aborted_total\":3,\"by_engine\":[{\"engine\":\"lucene\",\"stream_aborted_total\":2},"
                    + "{\"engine\":\"clickhouse\",\"stream_aborted_total\":1}]}", json(snapshot, "/query"));
        }
    }

    @Test
    @DisplayName("링버퍼는 설정한 수만 남기고 순번이 늘어난다")
    void ringBuffer() throws Exception {
        try (OpsApi api = OpsFixture.api(List.of(), Optional.empty())) {
            for (int i = 0; i < 5; i++) {
                api.collectNow();
            }
            List<CollectedSnapshot> recent = api.recent();
            assertEquals(3, recent.size());
            assertEquals(List.of(3L, 4L, 5L), recent.stream().map(CollectedSnapshot::sequence).toList());
            assertConforms(spec, "PipelineSnapshot", recent.get(2).body());
        }
    }

    private static String statuses(JsonObject snapshot) {
        return items(snapshot, "processes").stream().map(process -> "\"" + text(process, "process")
                + (process.has("instance") ? "/" + text(process, "instance") : "") + ":" + text(process, "status") + "\"")
                .collect(Collectors.joining(",", "[", "]"));
    }

    private static String stages(JsonObject snapshot) {
        return items(snapshot, "stages").stream()
                .map(stage -> "\"" + text(stage, "stage") + ":" + text(stage, "process") + "\"")
                .collect(Collectors.joining(",", "[", "]"));
    }

    private static String resourceProcesses(JsonObject snapshot) {
        return items(snapshot, "resources").stream().map(row -> "\"" + text(row, "process") + "\"")
                .collect(Collectors.joining(",", "[", "]"));
    }

    private static List<JsonObject> items(JsonObject snapshot, String name) {
        return ((JsonArray) snapshot.find(name).orElseThrow()).items().stream().map(JsonObject.class::cast).toList();
    }

    private static String text(Json object, String name) {
        Json value = ((JsonObject) object).find(name).orElseThrow();
        String json = value.toJson();
        return json.substring(1, json.length() - 1);
    }
}
