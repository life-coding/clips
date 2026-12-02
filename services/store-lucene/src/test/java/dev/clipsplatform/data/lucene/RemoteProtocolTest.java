package dev.clipsplatform.data.lucene;

// 완료 기준 "원격 어댑터: 스트리밍 중단, 원격 오류 전달, 원격 다운 시 available()=false 테스트(루프백만)".
// 실제 QueryServer(이 프로세스의 서버 쪽)와 RemoteQueryEngine(server의 어댑터)을 루프백으로 잇는다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.AggregationOutcome;
import dev.clipsplatform.data.query.Capabilities;
import dev.clipsplatform.data.query.CountOutcome;
import dev.clipsplatform.data.query.ExecutionContext;
import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryEngine;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.QueryTimeoutException;
import dev.clipsplatform.data.query.RowSink;
import dev.clipsplatform.data.query.SearchOutcome;
import dev.clipsplatform.data.query.engine.remote.RemoteEngineConfig;
import dev.clipsplatform.data.query.engine.remote.RemoteQueryEngine;
import dev.clipsplatform.data.query.engine.remote.RemoteWire;
import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.CountQuery;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RemoteProtocolTest {

    /** 스트림을 중간에 끊어도 서버가 끝까지 쓰지 않음을 보려면 TCP 버퍼보다 훨씬 큰 결과가 필요하다. */
    private static final int MANY = 30_000;

    @TempDir
    static Path dir;

    private LuceneFixture fixture;
    private ScriptedEngine scripted;
    private QueryServer server;
    private RemoteQueryEngine remote;
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @BeforeAll
    void setUp() throws Exception {
        fixture = new LuceneFixture(dir, Dataset.catalog());
        List<TestRecord> records = new ArrayList<>();
        for (int i = 0; i < MANY; i++) {
            records.add(TestRecord.builder(fixture.catalog, i, 0, 1, "2026-11-30T12:00:00Z")
                    .set("action", "deny").set("user", "user-" + i).set("src_ip", "203.0.113.45")
                    .raw("raw line " + i).build());
        }
        fixture.write(records);
        fixture.writer.flush();
        scripted = new ScriptedEngine(fixture.engine);
        server = new QueryServer(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 4, scripted,
                SchemaFieldRegistry.load(), () -> "{\"process\":\"store-lucene\"}");
        remote = new RemoteQueryEngine(RemoteEngineConfig.of("lucene", baseUri()));
    }

    @AfterAll
    void tearDown() throws Exception {
        remote.close();
        server.close();
        fixture.close();
        http.close();
    }

    private URI baseUri() {
        return URI.create("http://127.0.0.1:" + server.port());
    }

    private static SearchQuery all(int limit) throws Exception {
        return IrReader.readSearchQuery(Json.parse("{\"version\":\"v0\",\"time_range\":{\"from\":"
                + "\"2026-11-30T00:00:00Z\",\"to\":\"2026-12-01T00:00:00Z\"},\"limit\":" + limit + "}"), "/ir");
    }

    private static ExecutionContext ctx() {
        return new ExecutionContext(0, java.util.Set.of(), 1_000_000, 0, 0, Duration.ofSeconds(30), "req-1");
    }

    @Test
    @DisplayName("available()·capabilities()·name(): 엔진 정보를 받아 그대로 쓴다")
    void engineInfo() {
        assertTrue(remote.available());
        assertEquals(fixture.engine.capabilities(), remote.capabilities());
        assertEquals("lucene", remote.name());
    }

    @Test
    @DisplayName("검색 스트림: 모든 행이 오고 저장소 안 시간(storeTookMillis)과 왕복 시간이 따로 남는다")
    void streamsAllRows() throws Exception {
        AtomicLong rows = new AtomicLong();
        SearchOutcome outcome = remote.search(all(1000), ctx(), row -> {
            rows.incrementAndGet();
            return true;
        });
        assertEquals(1000, rows.get());
        assertEquals(1000, outcome.returnedRows());
        assertTrue(outcome.nextCursor().isPresent());
        assertTrue(outcome.storeTookMillis().isPresent(), "end 줄의 took_ms");
        assertEquals(MANY, outcome.scannedRows().getAsLong());
    }

    @Test
    @DisplayName("§4.2·S.5: sink가 멈추면 어댑터가 연결을 끊고, 원격은 끝까지 쓰지 않고 읽기를 멈춘다")
    void abortStopsRemote() throws Exception {
        scripted.reset();
        SearchOutcome outcome = remote.search(all(MANY), ctx(), row -> false);
        assertEquals(1, outcome.returnedRows());
        assertTrue(outcome.truncated());
        assertTrue(outcome.nextCursor().isEmpty());
        assertTrue(outcome.scannedRows().isEmpty(), "S.6: end 줄을 받지 못했으면 모른다");
        assertTrue(outcome.storeTookMillis().isEmpty(), "S.6: 원격 실행 시간도 모른다");
        assertTrue(scripted.finished.await(10, TimeUnit.SECONDS), "원격 검색이 끝나지 않았다");
        assertTrue(scripted.rowsWritten.get() < MANY,
                "원격이 끊김을 알아채지 못하고 " + scripted.rowsWritten.get() + "행을 다 썼다");
    }

    @Test
    @DisplayName("§9.4: 원격의 problem은 같은 유형으로 다시 던진다 (실행 전 거절)")
    void preStreamProblem() throws Exception {
        ExecutionContext tight = new ExecutionContext(0, java.util.Set.of(), 100, 10, 0, Duration.ofSeconds(30), "r");
        QueryException e = assertThrows(QueryException.class, () -> remote.search(all(5), tight, row -> true));
        assertEquals(ProblemTypes.LIMIT_EXCEEDED, e.problemType());
        assertFalse(e instanceof QueryTimeoutException);
        QueryException count = assertThrows(QueryException.class,
                () -> remote.count(all(5).toCountQuery(), tight));
        assertEquals(ProblemTypes.LIMIT_EXCEEDED, count.problemType());

        SearchQuery bad = all(5);
        SearchQuery withCursor = new SearchQuery(bad.comment(), bad.timeRange(), bad.filter(), bad.sort(),
                java.util.Optional.of("not-a-cursor"), bad.limit(), bad.fields());
        assertEquals(ProblemTypes.INVALID_CURSOR, assertThrows(QueryException.class,
                () -> remote.search(withCursor, ctx(), row -> true)).problemType());
    }

    @Test
    @DisplayName("§9.4: limit-exceeded + limit=timeout은 시간 초과로 구분한다")
    void timeoutIsDistinguished() {
        scripted.failNext(new QueryTimeoutException("시간 초과"), 0);
        assertInstanceOf(QueryTimeoutException.class, assertThrows(QueryException.class,
                () -> remote.search(all(5), ctx(), row -> true)));
    }

    @Test
    @DisplayName("S.3: 행을 보낸 뒤의 실패는 error 줄로 오고, 같은 유형으로 던진다")
    void midStreamError() {
        scripted.failNext(new LimitExceededException(RemoteWire.LIMIT_MAX_SCANNED_ROWS, "스캔 상한"), 3);
        List<String> seen = new ArrayList<>();
        QueryException e = assertThrows(QueryException.class,
                () -> remote.search(all(10), ctx(), row -> seen.add("row")));
        assertEquals(ProblemTypes.LIMIT_EXCEEDED, e.problemType());
        assertEquals(3, seen.size());
    }

    @Test
    @DisplayName("요청 검사: X-Request-Id·context가 빠지거나 모양이 다르면 400, 시간 범위가 없으면 time-range-required")
    void rejectsMalformedRequests() throws Exception {
        String ctx = "{\"tenant_id\":0,\"site_ids\":[],\"max_rows\":10,\"max_scanned_rows\":0,\"max_bytes\":0,"
                + "\"timeout_ms\":1000}";
        String ir = "{\"version\":\"v0\",\"time_range\":{\"from\":\"2026-11-30T00:00:00Z\","
                + "\"to\":\"2026-12-01T00:00:00Z\"}}";
        assertProblem(post(RemoteWire.PATH_SEARCH, "{\"ir\":" + ir + ",\"context\":" + ctx + "}", false),
                400, ProblemTypes.BAD_REQUEST);
        assertProblem(post(RemoteWire.PATH_SEARCH, "{\"ir\":" + ir + ",\"context\":"
                + ctx.replace("\"tenant_id\":0,", "") + "}", true), 400, ProblemTypes.BAD_REQUEST);
        assertProblem(post(RemoteWire.PATH_SEARCH, "{\"ir\":" + ir + ",\"context\":" + ctx + ",\"x\":1}", true),
                400, ProblemTypes.BAD_REQUEST);
        assertProblem(post(RemoteWire.PATH_COUNT, "{\"ir\":" + ir.replace("}}", "},\"limit\":5}") + ",\"context\":"
                + ctx + "}", true), 400, ProblemTypes.BAD_REQUEST);
        assertProblem(post(RemoteWire.PATH_SEARCH, "{\"ir\":{\"version\":\"v0\"},\"context\":" + ctx + "}", true),
                400, ProblemTypes.TIME_RANGE_REQUIRED);
        // 테넌트를 IR로 고를 수 없다(검증기가 tenant_id를 모르는 필드로 막는다).
        assertProblem(post(RemoteWire.PATH_SEARCH, "{\"ir\":" + ir.replace("}}", "},\"filter\":{\"op\":\"eq\","
                + "\"field\":\"tenant_id\",\"value\":{\"type\":\"int64\",\"value\":1}}}") + ",\"context\":" + ctx
                + "}", true), 400, ProblemTypes.UNKNOWN_FIELD);
    }

    @Test
    @DisplayName("GET /internal/metrics는 미리 만든 지표를 돌려준다")
    void metricsEndpoint() throws Exception {
        HttpResponse<String> response = http.send(HttpRequest.newBuilder(baseUri().resolve("/internal/metrics"))
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        assertEquals("{\"process\":\"store-lucene\"}", response.body());
    }

    @Test
    @DisplayName("§9.4: 원격이 죽어 있으면 available()=false, 호출은 engine-unavailable. 이름이 다르면 false")
    void downIsUnavailable() throws Exception {
        try (LuceneFixture other = LuceneFixture.withDataset(dir.resolve("other"))) {
            QueryServer lone = new QueryServer(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 1,
                    other.engine, SchemaFieldRegistry.load(), () -> "{}");
            URI uri = URI.create("http://127.0.0.1:" + lone.port());
            try (RemoteQueryEngine wrongName = new RemoteQueryEngine(RemoteEngineConfig.of("clickhouse", uri))) {
                assertFalse(wrongName.available(), "다른 저장소에 붙었다");
            }
            RemoteQueryEngine adapter = new RemoteQueryEngine(new RemoteEngineConfig("lucene", uri,
                    Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofMillis(1)));
            try (adapter) {
                assertTrue(adapter.available());
                lone.close();
                Thread.sleep(5);
                assertFalse(adapter.available());
                assertEquals(ProblemTypes.ENGINE_UNAVAILABLE, assertThrows(QueryException.class,
                        () -> adapter.search(all(5), ctx(), row -> true)).problemType());
                assertEquals(ProblemTypes.ENGINE_UNAVAILABLE, assertThrows(QueryException.class,
                        () -> adapter.count(all(5).toCountQuery(), ctx())).problemType());
            }
        }
    }

    private HttpResponse<String> post(String path, String body, boolean withRequestId) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(baseUri().resolve(path))
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (withRequestId) {
            request.header(RemoteWire.HEADER_REQUEST_ID, "req-raw");
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void assertProblem(HttpResponse<String> response, int status, String type) throws Exception {
        assertEquals(status, response.statusCode(), response.body());
        assertEquals("application/problem+json", response.headers().firstValue("Content-Type").orElse(""));
        JsonObject problem = (JsonObject) Json.parse(response.body());
        assertEquals(type, ((JsonString) problem.find("type").orElseThrow()).value());
    }

    /**
     * 실제 엔진에 일을 넘기되, 서버 쪽 sink가 받은 행 수를 세고(끊김 감지 확인), 정한 시점에 실패를 꽂는다.
     */
    private static final class ScriptedEngine implements QueryEngine {

        private final QueryEngine delegate;
        final AtomicLong rowsWritten = new AtomicLong();
        volatile CountDownLatch finished = new CountDownLatch(1);
        private final AtomicReference<QueryException> failure = new AtomicReference<>();
        private volatile int failAfterRows;

        ScriptedEngine(QueryEngine delegate) {
            this.delegate = delegate;
        }

        void reset() {
            rowsWritten.set(0);
            finished = new CountDownLatch(1);
        }

        void failNext(QueryException e, int afterRows) {
            failAfterRows = afterRows;
            failure.set(e);
        }

        @Override
        public String name() {
            return delegate.name();
        }

        @Override
        public Capabilities capabilities() {
            return delegate.capabilities();
        }

        @Override
        public boolean available() {
            return delegate.available();
        }

        @Override
        public SearchOutcome search(SearchQuery query, ExecutionContext ctx, RowSink sink) throws QueryException {
            QueryException planned = failure.getAndSet(null);
            CountDownLatch done = finished;
            try {
                if (planned != null) {
                    int[] sent = {0};
                    delegate.search(query, ctx, row -> sent[0]++ < failAfterRows && sink.accept(row));
                    throw planned;
                }
                return delegate.search(query, ctx, row -> {
                    rowsWritten.incrementAndGet();
                    return sink.accept(row);
                });
            } finally {
                done.countDown();
            }
        }

        @Override
        public AggregationOutcome aggregate(AggregationQuery query, ExecutionContext ctx) throws QueryException {
            return delegate.aggregate(query, ctx);
        }

        @Override
        public CountOutcome count(CountQuery query, ExecutionContext ctx) throws QueryException {
            return delegate.count(query, ctx);
        }
    }
}
