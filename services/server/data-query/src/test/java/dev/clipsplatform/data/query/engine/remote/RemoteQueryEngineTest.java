package dev.clipsplatform.data.query.engine.remote;

// 원격 어댑터의 실패 처리(query-engine.md §9.4, remote-query.yaml S.4·S.7·T.2)를 각본대로 답하는 가짜 서버로 본다.
// 서버는 루프백에만 뜬다(AGENTS.md §6: 외부 네트워크에 의존하지 않는다). 정상 경로의 대조는 store-lucene의
// InMemoryParityTest·RemoteProtocolTest가 진짜 저장소 프로세스로 한다.

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.clipsplatform.data.query.AggregationOutcome;
import dev.clipsplatform.data.query.ColumnRole;
import dev.clipsplatform.data.query.CountOutcome;
import dev.clipsplatform.data.query.ExecutionContext;
import dev.clipsplatform.data.query.FieldValueType;
import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.QueryTimeoutException;
import dev.clipsplatform.data.query.ResultFieldCursor;
import dev.clipsplatform.data.query.SearchOutcome;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.Aggregation;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.ir.TimeRange;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class RemoteQueryEngineTest {

    private static final String CAPS = "{\"unsupported_field_uses\":{\"duration\":[\"sort\",\"future-use\"]},"
            + "\"filter_ops\":[\"eq\"],\"aggregation_kinds\":[\"count\"],"
            + "\"metric_ops\":[\"count\"],\"intervals\":[\"1m\"],\"max_group_by_fields\":2,\"max_sort_keys\":1,"
            + "\"exact_distinct_count\":true,\"case_sensitive_match\":false,\"reports_scanned_rows\":true,"
            + "\"has_rollups\":false,\"stores_raw\":true,\"cursor_paging\":true}";

    /** 경로 → 각본. */
    @FunctionalInterface
    private interface Script {
        void respond(HttpExchange exchange) throws IOException;
    }

    private HttpServer server;
    private final Map<String, Script> scripts = new ConcurrentHashMap<>();
    private final Map<String, String> lastRequest = new ConcurrentHashMap<>();
    private RemoteQueryEngine engine;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                lastRequest.put("body", new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                String requestId = exchange.getRequestHeaders().getFirst("X-Request-Id");
                lastRequest.put("requestId", requestId == null ? "" : requestId);
                String features = exchange.getRequestHeaders().getFirst(RemoteWire.HEADER_STREAM_FEATURES);
                lastRequest.put("features", features == null ? "" : features);
                Script script = scripts.get(path);
                if (script == null) {
                    send(exchange, 404, "application/problem+json", "{\"type\":\"urn:problem:common.not-found\"}");
                } else {
                    script.respond(exchange);
                }
            }
        });
        server.start();
        engineInfo("lucene", "0.0", true);
        engine = new RemoteQueryEngine(new RemoteEngineConfig("lucene", uri(), Duration.ofSeconds(2),
                Duration.ofMillis(200), Duration.ofSeconds(2), Duration.ofMillis(1)));
    }

    @AfterEach
    void tearDown() {
        engine.close();
        server.stop(0);
    }

    private URI uri() {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    private void engineInfo(String name, String version, boolean available) {
        scripts.put(RemoteWire.PATH_ENGINE, exchange -> send(exchange, 200, "application/json",
                "{\"name\":\"" + name + "\",\"protocol_version\":\"" + version + "\",\"available\":" + available
                        + ",\"capabilities\":" + CAPS + "}"));
    }

    private void stream(String... lines) {
        scripts.put(RemoteWire.PATH_SEARCH, exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/x-ndjson");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                for (String line : lines) {
                    out.write(line.getBytes(StandardCharsets.UTF_8));
                    out.write('\n');
                }
            }
        });
    }

    private static void send(HttpExchange exchange, int status, String type, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static SearchQuery query() {
        return SearchQuery.of(TimeRange.of(Instant.parse("2026-11-30T00:00:00Z"),
                Instant.parse("2026-12-01T00:00:00Z")), Optional.empty());
    }

    private static ExecutionContext ctx(Duration timeout) {
        return new ExecutionContext(7, Set.of(3, 1), 100, 1000, 0, timeout, "req-abc");
    }

    private static final String END = "{\"end\":{\"took_ms\":4,\"scanned_rows\":null,\"returned_rows\":1,"
            + "\"truncated\":false,\"next_cursor\":\"c1\",\"warnings\":[\"w\"]}}";

    // --- available·capabilities ---------------------------------------------------

    @Test
    @DisplayName("엔진 정보: 받기 전에는 아무것도 못 한다는 capability, 받은 뒤에는 그 값")
    void capabilitiesFromRemote() {
        assertTrue(engine.capabilities().filterOps().isEmpty(), "추측해서 채우지 않는다");
        assertTrue(engine.available());
        assertEquals(Set.of("eq"), engine.capabilities().filterOps());
        assertEquals(2, engine.capabilities().maxGroupByFields());
        assertEquals(java.util.Map.of("duration", Set.of("sort")), engine.capabilities().unsupportedFieldUses(),
                "모르는 쓰임 값은 버린다");
        assertFalse(engine.capabilities().supportsFieldUse("duration", dev.clipsplatform.data.query.FieldUse.SORT));
    }

    @Test
    @DisplayName("available()=false: 메이저 버전·이름이 다르거나, available=false거나, 200이 아니거나, 죽어 있다")
    void unavailableCases() throws Exception {
        engineInfo("lucene", "1.0", true);
        assertFalse(engine.available());
        engineInfo("clickhouse", "0.0", true);
        assertFalse(engine.available());
        engineInfo("lucene", "0.0", false);
        assertFalse(engine.available());
        scripts.put(RemoteWire.PATH_ENGINE, exchange -> send(exchange, 500, "text/plain", "boom"));
        assertFalse(engine.available());
        engineInfo("lucene", "0.3", true);
        Thread.sleep(2);
        assertTrue(engine.available(), "마이너가 달라도 같은 메이저면 쓴다");
        server.stop(0);
        Thread.sleep(2);
        assertFalse(engine.available());
        assertEquals(ProblemTypes.ENGINE_UNAVAILABLE, assertThrows(QueryException.class,
                () -> engine.search(query(), ctx(Duration.ofSeconds(1)), row -> true)).problemType());
    }

    // --- 요청 --------------------------------------------------------------

    @Test
    @DisplayName("컨텍스트 전체를 본문으로, requestId를 X-Request-Id로 보낸다")
    void sendsContext() throws Exception {
        stream(END);
        engine.search(query(), ctx(Duration.ofSeconds(3)), row -> true);
        JsonObject body = (JsonObject) Json.parse(lastRequest.get("body"));
        assertEquals("{\"tenant_id\":7,\"site_ids\":[1,3],\"max_rows\":100,\"max_scanned_rows\":1000,"
                + "\"max_bytes\":0,\"timeout_ms\":3000}", body.find("context").orElseThrow().toJson());
        assertTrue(body.has("ir"));
        assertEquals("req-abc", lastRequest.get("requestId"));
    }

    // --- 검색 스트림 --------------------------------------------------------

    @Test
    @DisplayName("값 인코딩을 타입대로 푼다 (ip·timestamp·NaN·목록·raw), 모르는 줄은 건너뛴다")
    void decodesValues() throws Exception {
        stream("{\"types\":{\"s\":\"string\",\"n\":\"int32\",\"d\":\"double\",\"ip\":\"ip\",\"t\":\"timestamp\","
                        + "\"sl\":\"string[]\",\"il\":\"int64[]\",\"b\":\"bool\",\"c\":\"country\"}}",
                "{\"future\":{\"x\":1}}",
                "{\"row\":{\"time_micros\":5,\"fields\":{\"s\":\"a\",\"n\":9007199254740993,\"d\":\"NaN\","
                        + "\"ip\":\"2001:db8::1\",\"t\":-1,\"sl\":[\"x\",\"\"],\"il\":[1,-2],\"b\":true,\"c\":\"KR\"},"
                        + "\"raw\":\"AAEC\"}}",
                END);
        List<String> seen = new ArrayList<>();
        SearchOutcome outcome = engine.search(query(), ctx(Duration.ofSeconds(1)), row -> {
            ResultFieldCursor fields = row.fields();
            while (fields.next()) {
                seen.add(fields.name() + "=" + switch (fields.type()) {
                    case STRING, COUNTRY -> fields.stringValue().toString();
                    case INT32, INT64 -> Long.toString(fields.longValue());
                    case DOUBLE -> Double.toString(fields.doubleValue());
                    case IP -> java.util.Arrays.toString(fields.ipValue());
                    case TIMESTAMP -> Long.toString(fields.timestampMicrosValue());
                    case STRING_LIST -> fields.stringListValue().toString();
                    case INT64_LIST -> java.util.Arrays.toString(fields.longListValue());
                    case BOOL -> Boolean.toString(fields.boolValue());
                });
            }
            assertArrayEquals(new byte[] {0, 1, 2}, row.raw().orElseThrow());
            assertEquals(5, row.timeMicros());
            return true;
        });
        assertEquals(List.of("s=a", "n=9007199254740993", "d=NaN",
                "ip=[32, 1, 13, -72, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1]", "t=-1", "sl=[x, ]", "il=[1, -2]",
                "b=true", "c=KR"), seen);
        assertEquals(1, outcome.returnedRows());
        assertEquals(Optional.of("c1"), outcome.nextCursor());
        assertTrue(outcome.scannedRows().isEmpty(), "null은 모른다이고 0이 아니다");
        assertEquals(4, outcome.storeTookMillis().getAsLong());
        assertEquals(List.of("w"), outcome.warnings());
    }

    @Test
    @DisplayName("S.4: end·error 없이 끝난 스트림은 engine-unavailable (잘린 결과를 성공으로 오인하지 않는다)")
    void missingEndIsUnavailable() {
        stream("{\"types\":{\"s\":\"string\"}}", "{\"row\":{\"time_micros\":1,\"fields\":{\"s\":\"a\"}}}");
        assertEquals(ProblemTypes.ENGINE_UNAVAILABLE, assertThrows(QueryException.class,
                () -> engine.search(query(), ctx(Duration.ofSeconds(1)), row -> true)).problemType());
    }

    @Test
    @DisplayName("S.7: 1 MiB를 넘는 줄은 끊고 internal-error")
    void oversizedLine() {
        stream("{\"types\":{\"s\":\"string\"}}",
                "{\"row\":{\"time_micros\":1,\"fields\":{\"s\":\"" + "x".repeat(RemoteWire.MAX_LINE_BYTES) + "\"}}}",
                END);
        assertEquals(ProblemTypes.INTERNAL_ERROR, assertThrows(QueryException.class,
                () -> engine.search(query(), ctx(Duration.ofSeconds(5)), row -> true)).problemType());
    }

    @Test
    @DisplayName("선언되지 않은 필드는 internal-error")
    void undeclared() {
        stream("{\"row\":{\"time_micros\":1,\"fields\":{\"s\":\"a\"}}}", END);
        assertEquals(ProblemTypes.INTERNAL_ERROR, assertThrows(QueryException.class,
                () -> engine.search(query(), ctx(Duration.ofSeconds(1)), row -> true)).problemType());
    }

    @Test
    @DisplayName("S3 R.1·R.3·R.4: 검색에 retype을 협상하고, 재선언 뒤의 행은 새 타입으로 읽는다 (A→B→A)")
    void retype() throws Exception {
        stream("{\"types\":{\"d\":\"int64\"}}",
                "{\"row\":{\"time_micros\":1,\"fields\":{\"d\":30}}}",
                "{\"types\":{\"d\":\"string\"}}",
                "{\"row\":{\"time_micros\":2,\"fields\":{\"d\":\"00:00:30\"}}}",
                "{\"types\":{\"d\":\"int64\"}}",
                "{\"row\":{\"time_micros\":3,\"fields\":{\"d\":7}}}",
                END);
        List<String> seen = new ArrayList<>();
        engine.search(query(), ctx(Duration.ofSeconds(1)), row -> {
            ResultFieldCursor fields = row.fields();
            fields.next();
            seen.add(fields.type() + ":" + (fields.type() == FieldValueType.STRING
                    ? fields.stringValue().toString() : Long.toString(fields.longValue())));
            return true;
        });
        assertEquals(List.of("INT64:30", "STRING:00:00:30", "INT64:7"), seen);
        assertEquals(RemoteWire.FEATURE_RETYPE, lastRequest.get("features"));

        // 선언과 다른 값은 재선언이 없으면 여전히 명세 위반이다.
        stream("{\"types\":{\"d\":\"int64\"}}", "{\"row\":{\"time_micros\":1,\"fields\":{\"d\":\"x\"}}}", END);
        assertEquals(ProblemTypes.ENGINE_UNAVAILABLE, assertThrows(QueryException.class,
                () -> engine.search(query(), ctx(Duration.ofSeconds(1)), row -> true)).problemType());
    }

    @Test
    @DisplayName("옛 원격 쪽(재선언 없음)의 스트림도 그대로 읽는다 (R.6)")
    void oldRemoteStream() throws Exception {
        stream("{\"types\":{\"d\":\"int64\"}}", "{\"row\":{\"time_micros\":1,\"fields\":{\"d\":30}}}",
                "{\"row\":{\"time_micros\":2,\"fields\":{}}}",
                "{\"end\":{\"took_ms\":1,\"scanned_rows\":2,\"returned_rows\":2,\"truncated\":false,"
                        + "\"next_cursor\":null,\"warnings\":[\"필드 d 값을 뺐다\"]}}");
        SearchOutcome outcome = engine.search(query(), ctx(Duration.ofSeconds(1)), row -> true);
        assertEquals(2, outcome.returnedRows());
        assertEquals(List.of("필드 d 값을 뺐다"), outcome.warnings());
    }

    @Test
    @DisplayName("S.3: error 줄의 type을 그대로 던지고, limit=timeout이면 시간 초과로 구분한다")
    void errorLine() {
        stream("{\"error\":{\"type\":\"urn:problem:data.query.limit-exceeded\",\"title\":\"t\",\"status\":422,"
                + "\"detail\":\"스캔 상한\",\"limit\":\"max_scanned_rows\"}}");
        QueryException scan = assertThrows(QueryException.class,
                () -> engine.search(query(), ctx(Duration.ofSeconds(1)), row -> true));
        assertEquals(ProblemTypes.LIMIT_EXCEEDED, scan.problemType());
        assertFalse(scan instanceof QueryTimeoutException);
        stream("{\"error\":{\"type\":\"urn:problem:data.query.limit-exceeded\",\"title\":\"t\",\"status\":422,"
                + "\"limit\":\"timeout\"}}");
        assertInstanceOf(QueryTimeoutException.class, assertThrows(QueryException.class,
                () -> engine.search(query(), ctx(Duration.ofSeconds(1)), row -> true)));
    }

    @Test
    @DisplayName("problem+json 응답의 type을 그대로 던진다. problem이 아닌 오류 본문은 engine-unavailable")
    void problemResponse() {
        scripts.put(RemoteWire.PATH_SEARCH, exchange -> send(exchange, 400, "application/problem+json",
                "{\"type\":\"urn:problem:data.query.invalid-cursor\",\"title\":\"t\",\"status\":400}"));
        assertEquals(ProblemTypes.INVALID_CURSOR, assertThrows(QueryException.class,
                () -> engine.search(query(), ctx(Duration.ofSeconds(1)), row -> true)).problemType());
        scripts.put(RemoteWire.PATH_COUNT, exchange -> send(exchange, 422, "application/problem+json",
                "{\"type\":\"urn:problem:data.query.limit-exceeded\",\"title\":\"t\",\"status\":422,"
                        + "\"limit\":\"timeout\"}"));
        assertInstanceOf(QueryTimeoutException.class, assertThrows(QueryException.class,
                () -> engine.count(query().toCountQuery(), ctx(Duration.ofSeconds(1)))));
        scripts.put(RemoteWire.PATH_SEARCH, exchange -> send(exchange, 502, "text/html", "<html>bad gateway"));
        assertEquals(ProblemTypes.ENGINE_UNAVAILABLE, assertThrows(QueryException.class,
                () -> engine.search(query(), ctx(Duration.ofSeconds(1)), row -> true)).problemType());
    }

    @Test
    @DisplayName("T.2: 원격이 멈추면 timeout + 여유에서 끊고 시간 초과로 던진다 (스레드를 붙잡히지 않는다)")
    void adapterDeadline() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        scripts.put(RemoteWire.PATH_SEARCH, exchange -> {
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write("{\"types\":{\"s\":\"string\"}}\n".getBytes(StandardCharsets.UTF_8));
            exchange.getResponseBody().flush();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        long start = System.nanoTime();
        assertInstanceOf(QueryTimeoutException.class, assertThrows(QueryException.class,
                () -> engine.search(query(), ctx(Duration.ofMillis(200)), row -> true)));
        release.countDown();
        long millis = (System.nanoTime() - start) / 1_000_000L;
        assertTrue(millis < 5_000, "마감(200ms + 200ms) 근처에서 끝나야 한다: " + millis + "ms");
    }

    // --- 집계·건수 -----------------------------------------------------------

    @Test
    @DisplayName("집계: 버킷의 epoch 마이크로초를 프로세스 안 엔진과 같은 RFC 3339 문자열로, null 칸은 null로")
    void aggregateDecodes() throws Exception {
        scripts.put(RemoteWire.PATH_AGGREGATE, exchange -> send(exchange, 200, "application/json",
                "{\"took_ms\":3,\"scanned_rows\":10,\"columns\":["
                        + "{\"name\":\"bucket_start\",\"role\":\"bucket\",\"type\":\"timestamp\",\"approximate\":false},"
                        + "{\"name\":\"user\",\"role\":\"dimension\",\"type\":\"string\",\"approximate\":false},"
                        + "{\"name\":\"sum_x\",\"role\":\"metric\",\"type\":\"double\",\"approximate\":false}],"
                        + "\"rows\":[[1764547200000000,null,1.5]],\"from_rollup\":null,\"rollup_interval\":null,"
                        + "\"truncated\":false,\"warnings\":[]}"));
        AggregationQuery query = new AggregationQuery(Optional.empty(), query().timeRange(), Optional.empty(),
                new Aggregation.Count());
        AggregationOutcome outcome = engine.aggregate(query, ctx(Duration.ofSeconds(1)));
        assertEquals(ColumnRole.BUCKET, outcome.columns().get(0).role());
        assertEquals(FieldValueType.DOUBLE, outcome.columns().get(2).type());
        List<Object> row = new ArrayList<>(outcome.rows().get(0));
        assertEquals("2025-12-01T00:00:00Z", row.get(0));
        assertEquals(null, row.get(1));
        assertEquals(1.5, row.get(2));
        assertTrue(outcome.fromRollup().isEmpty());
        assertEquals(3, outcome.storeTookMillis().getAsLong());
        assertEquals(10, outcome.scannedRows().getAsLong());
    }

    @Test
    @DisplayName("건수: count·approximate·저장소 안 시간")
    void countDecodes() throws Exception {
        scripts.put(RemoteWire.PATH_COUNT, exchange -> send(exchange, 200, "application/json",
                "{\"took_ms\":2,\"scanned_rows\":null,\"count\":42,\"approximate\":false}"));
        CountOutcome outcome = engine.count(query().toCountQuery(), ctx(Duration.ofSeconds(1)));
        assertEquals(42, outcome.count());
        assertTrue(outcome.scannedRows().isEmpty());
        assertEquals(2, outcome.storeTookMillis().getAsLong());
        assertEquals("", lastRequest.get("features"), "스트림이 아닌 요청에는 협상 헤더를 보내지 않는다");
        JsonObject body = (JsonObject) Json.parse(lastRequest.get("body"));
        JsonObject ir = (JsonObject) body.find("ir").orElseThrow();
        assertFalse(ir.has("sort") || ir.has("limit") || ir.has("page") || ir.has("fields"),
                "건수 IR에는 sort·page·limit·fields가 없다");
    }
}
