package dev.clipsplatform.app.visibility.ops;

// 장비 표 "바뀐 장비만" 따라가기 (ops-metrics.yaml GET /internal/metrics devices_since, alerting.md §4.2.4 #3 — 작업 H33).
// 루프백 가짜 ingest만 쓴다(AGENTS.md §6).

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class IngestTablesTest {

    private static final Instant T0 = Instant.parse("2026-12-22T00:00:00Z");

    private HttpServer server;
    private final List<String> queries = new CopyOnWriteArrayList<>();

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void mergesChangedDevicesAfterFullTable() throws IOException {
        URI base = serve(query -> query.contains("devices_since=c1")
                ? "{\"ingest\":{\"by_device_mode\":\"changed\",\"by_device_cursor\":\"c2\",\"by_device\":["
                        + row(2, "2026-12-22T00:00:09Z") + "]}}"
                : "{\"ingest\":{\"by_device_mode\":\"full\",\"by_device_cursor\":\"c1\",\"by_device\":["
                        + row(1, "2026-12-22T00:00:01Z") + "," + row(2, "2026-12-22T00:00:02Z") + "]}}");
        try (IngestTables tables = new IngestTables(List.of(target(base)), Clock.fixed(T0, ZoneOffset.UTC))) {
            tables.collect(false);
            tables.collect(false);
            Map<Long, Instant> devices = devices(tables);
            // 바뀐 행(2)만 덮어 쓰고 바뀌지 않은 행(1)은 앞 표의 값을 지킨다.
            assertEquals(Map.of(1L, Instant.parse("2026-12-22T00:00:01Z"), 2L, Instant.parse("2026-12-22T00:00:09Z")),
                    devices);
            assertEquals(2, queries.size());
            assertTrue(queries.get(1).contains("devices_since=c1"), queries.get(1));
            // 다음은 새 커서로 묻는다(1초 박자 — 표 전체 간격 5초를 기다리지 않는다).
            tables.collect(false);
            assertTrue(queries.get(2).contains("devices_since=c2"), queries.get(2));
        }
    }

    @Test
    void ingestWithoutCursorGetsFullTableEveryFiveSeconds() throws IOException {
        URI base = serve(query -> "{\"ingest\":{\"by_device\":[" + row(7, "2026-12-22T00:00:01Z") + "]}}");
        try (IngestTables tables = new IngestTables(List.of(target(base)), Clock.fixed(T0, ZoneOffset.UTC))) {
            tables.collect(false);
            tables.collect(false);
            // 커서가 없는 ingest(바뀐 장비만 주는 기능이 없는 판)에는 같은 5초 안에 다시 묻지 않는다.
            assertEquals(1, queries.size());
            assertEquals(Map.of(7L, Instant.parse("2026-12-22T00:00:01Z")), devices(tables));
        }
    }

    private static Map<Long, Instant> devices(IngestTables tables) {
        return tables.latest().get(0).devices().orElseThrow().stream().collect(Collectors.toMap(
                IngestTables.DeviceReceipt::deviceId, receipt -> receipt.lastReceivedAt().orElseThrow()));
    }

    private static String row(long id, String at) {
        return "{\"device_id\":" + id + ",\"events_total\":1,\"last_received_at\":\"" + at + "\"}";
    }

    private static ScrapeTarget target(URI base) {
        return new ScrapeTarget(ListenerView.INGEST, Optional.empty(), Optional.of(base));
    }

    private URI serve(Function<String, String> body) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(PipelineCollector.METRICS_PATH, exchange -> {
            String query = Optional.ofNullable(exchange.getRequestURI().getRawQuery()).orElse("");
            queries.add(query);
            byte[] bytes = body.apply(query).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }
}
