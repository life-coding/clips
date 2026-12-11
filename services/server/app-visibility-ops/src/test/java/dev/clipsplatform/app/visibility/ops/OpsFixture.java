package dev.clipsplatform.app.visibility.ops;

// 테스트 공용: 가짜 지표 본문, 설정, 응답 받기.

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.clipsplatform.app.visibility.search.ApiRequest;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

final class OpsFixture {

    private OpsFixture() {
    }

    /**
     * ingest(Go 꼴)의 지표. 일부러 섞어 둔 것: 명세에 없는 필드(unknown_extra, bogus), 범위 밖 값(cpu_percent -5,
     * tmpfs_used_ratio 1.5 → null이 되어야 한다), 0인 값(udp_dropped_total → 0으로 남아야 한다), null 값.
     */
    static String ingest(Instant collectedAt, String listenerId, int port) {
        return """
                {"process":"ingest","collected_at":"%s","started_at":"2026-12-01T00:00:00Z","last_recovery_ms":120,
                 "window_seconds":1,"unknown_extra":1,
                 "ingest":{"listeners":[{"id":"%s","protocol":"udp","port":%d,"received_events_total":100,
                    "received_bytes_total":20000,"eps":10.5,"bytes_per_sec":2000,"udp_dropped_total":0,"connections":null}],
                   "by_device_type":[{"device_type":1,"label":"fw","events_total":60,"eps":6},
                                     {"device_type":2,"label":null,"events_total":40,"eps":4}],
                   "by_module":[{"module_id":2101,"label":"traffic","events_total":100,"eps":10}],
                   "top_n_limit":20,"unregistered_devices":0,"quarantined_events_total":0,"parse_failed_total":3,
                   "parse_partial_total":null},
                 "stages":[{"stage":"parse","eps":10,"events_total":100,"queue_depth":0,"backpressure":false},
                           {"stage":"recv","eps":10.5,"events_total":100,"bogus":7},
                           {"stage":"no-such-stage","eps":1}],
                 "journal":{"streams":[{"stream":"received","head_next_offset":100,"segments":1,
                    "segments_force_deleted_total":0}]},
                 "resources":{"process":"ingest","runtime":"go","rss_bytes":1000000,"go_heap_bytes":500000,
                    "jvm_heap_used_bytes":null,"cpu_percent":-5},
                 "io":{"journal_write_bytes_per_sec":2000,"spill_active":false,"tmpfs_used_ratio":1.5,
                    "spill_events_total":2}}
                """.formatted(collectedAt, listenerId, port);
    }

    /** store-lucene의 지표. */
    static String storeLucene(Instant collectedAt) {
        return """
                {"process":"store-lucene","collected_at":"%s","window_seconds":1,
                 "stages":[{"stage":"store_insert","eps":9,"events_total":90}],
                 "consumers":[{"stream":"received","consumer":"store","lag_records":10,"lag_seconds":0.5}],
                 "resources":{"process":"store-lucene","runtime":"jvm","jvm_heap_used_bytes":123},
                 "io":{"store_disk_used_bytes":5000,"spill_active":false,"store_last_refresh_age_seconds":0.4,"store_refresh_failures_total":2},
                 "latency":{"recv_to_searchable_p50_ms":800}}
                """.formatted(collectedAt);
    }

    /** server 자신의 지표(bootstrap ServerMetrics와 같은 모양). 부를 때마다 지금 시각이다. */
    static Supplier<String> self() {
        return () -> "{\"process\":\"server\",\"collected_at\":\"" + Instant.now()
                + "\",\"window_seconds\":1,\"resources\":{\"process\":\"server\",\"runtime\":\"jvm\"}}";
    }

    /** 부하 생성 경로를 켠(개발 설정) 설정. 위임 동작을 보는 테스트가 쓴다. */
    static OpsSettings settings(List<ScrapeTarget> targets, Duration scrapeTimeout, Optional<URI> loadgen) {
        return settings(targets, scrapeTimeout, true, loadgen);
    }

    static OpsSettings settings(List<ScrapeTarget> targets, Duration scrapeTimeout, boolean loadgenEnabled,
            Optional<URI> loadgen) {
        return new OpsSettings(targets, Duration.ofSeconds(1), scrapeTimeout, Duration.ofSeconds(5), 3, 2,
                Duration.ofSeconds(15), Duration.ofSeconds(10), loadgenEnabled, loadgen, Duration.ofSeconds(2));
    }

    /** 부하 생성 경로를 켠(개발 설정) API. */
    static OpsApi api(List<ScrapeTarget> targets, Optional<URI> loadgen) {
        return OpsApi.manual(settings(targets, Duration.ofMillis(800), loadgen), self(), Clock.systemUTC());
    }

    static ScrapeTarget target(String process, String instance, URI url) {
        return new ScrapeTarget(process, Optional.ofNullable(instance), Optional.ofNullable(url));
    }

    /** 닫힌 포트 주소(연결 거절). */
    static URI closedPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            return URI.create("http://127.0.0.1:" + socket.getLocalPort());
        }
    }

    static JsonObject parse(String text) {
        try {
            return (JsonObject) Json.parse(text);
        } catch (JsonParseException e) {
            throw new AssertionError("JSON이 아니다: " + text, e);
        }
    }

    /** JSON 포인터 비슷한 경로(/a/0/b). */
    static Json at(Json root, String pointer) {
        Json current = root;
        for (String part : pointer.substring(1).split("/")) {
            if (current instanceof JsonArray array) {
                current = array.get(Integer.parseInt(part));
            } else {
                current = ((JsonObject) current).find(part)
                        .orElseThrow(() -> new AssertionError("없는 경로: " + pointer));
            }
        }
        return current;
    }

    static String json(Json root, String pointer) {
        return at(root, pointer).toJson();
    }

    /** 요청 하나를 처리해 받은 응답. */
    static RecordingSink call(OpsApi api, String method, String path, String body, String requestId)
            throws IOException {
        RecordingSink sink = new RecordingSink();
        Map<String, String> headers = requestId == null ? Map.of() : Map.of("X-Request-Id", requestId);
        api.handle(new ApiRequest(method, path, Map.of(), headers, body), sink);
        return sink;
    }

    /** {@code instance} 질의 인자를 단 요청. */
    static RecordingSink call(OpsApi api, String method, String path, String instance, String body,
            String requestId) throws IOException {
        RecordingSink sink = new RecordingSink();
        Map<String, String> headers = requestId == null ? Map.of() : Map.of("X-Request-Id", requestId);
        api.handle(new ApiRequest(method, path, Map.of("instance", List.of(instance)), headers, body), sink);
        return sink;
    }

    static void assertConforms(OpenApiSchema spec, String schema, Json value) {
        assertEquals(List.of(), spec.violations(schema, value), schema + " 명세와 다르다: " + value.toJson());
    }

    /** 다른 명세 파일(device-registry.yaml 등)의 스키마로 검사한다. */
    static void assertConforms(OpenApiSchema spec, String document, String schema, Json value) {
        assertEquals(List.of(), spec.violations(document, schema, value),
                document + " " + schema + " 명세와 다르다: " + value.toJson());
    }
}
