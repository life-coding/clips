package dev.clipsplatform.data.lucene;

// 완료 기준: InMemoryQueryEngine(기준 구현)과 같은 데이터·같은 IR로 결과가 같다. spec/ir/examples 전부 +
// 의미 규칙을 가르는 질의들. "다르면 엔진이 틀린 것"(query-engine.md §6.1, H1).
// 원격 경로(RemoteQueryEngine → HTTP 루프백 → QueryServer → LuceneEngine)도 같은 결과를 내는지 함께 본다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.ExecutionContext;
import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryEngine;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.QueryLimits;
import dev.clipsplatform.data.query.QueryValidator;
import dev.clipsplatform.data.query.engine.remote.RemoteEngineConfig;
import dev.clipsplatform.data.query.engine.remote.RemoteQueryEngine;
import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.query.ir.Aggregation;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.FilterNode;
import dev.clipsplatform.data.query.ir.IrException;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.ir.Metric;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.ir.Source;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class InMemoryParityTest {

    @TempDir
    static Path dir;

    private LuceneFixture fixture;
    private InMemoryQueryEngine memory;
    private QueryServer server;
    private RemoteQueryEngine remote;
    private final QueryValidator validator =
            new QueryValidator(SchemaFieldRegistry.load(), QueryLimits.defaults());

    @BeforeAll
    void setUp() throws Exception {
        fixture = LuceneFixture.withDataset(dir);
        memory = new InMemoryQueryEngine(Dataset.memory(fixture.catalog, Dataset.records(fixture.catalog)));
        server = new QueryServer(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 4, fixture.engine,
                SchemaFieldRegistry.load(), () -> "{}");
        remote = new RemoteQueryEngine(RemoteEngineConfig.of("lucene",
                URI.create("http://127.0.0.1:" + server.port())));
        assertTrue(remote.available(), "루프백의 store-lucene에 닿아야 한다");
    }

    @AfterAll
    void tearDown() throws Exception {
        remote.close();
        server.close();
        fixture.close();
    }

    static Stream<Path> searchExamples() throws Exception {
        return examples("search");
    }

    static Stream<Path> statsExamples() throws Exception {
        return examples("stats");
    }

    private static Stream<Path> examples(String kind) throws Exception {
        Path dir = Path.of(System.getProperty("spec.dir"), "ir", "examples", kind);
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(p -> p.toString().endsWith(".json")).sorted().toList().stream();
        }
    }

    /** 질의가 이 엔진이 알리지 않은 지표 연산을 쓰는가(S7 min·max·avg). */
    private boolean usesUnsupportedMetric(AggregationQuery query) {
        List<Metric> metrics = switch (query.aggregation()) {
            case Aggregation.TopN topN -> List.of(topN.effectiveMetric());
            case Aggregation.TimeSeries ts -> ts.metrics();
            case Aggregation.GroupBy gb -> gb.metrics();
            case Aggregation.Count ignored -> List.of();
            case Aggregation.DistinctCount ignored -> List.of();
        };
        return metrics.stream().anyMatch(m -> !fixture.engine.capabilities().metricOps().contains(m.op().wireName()));
    }

    /** 필터에 이 엔진이 알리지 않은 op가 있는가. 지금 Lucene은 S15까지 모두 알린다(G22) — 새 op가 spec에 먼저 들어올 때를 위한 자리. */
    private boolean usesUnsupportedFilterOp(Optional<FilterNode> filter) {
        return filter.isPresent() && unsupported(filter.get(), fixture.engine.capabilities().filterOps());
    }

    private static boolean unsupported(FilterNode node, Set<String> ops) {
        if (!ops.contains(node.op())) {
            return true;
        }
        return switch (node) {
            case FilterNode.And and -> and.nodes().stream().anyMatch(child -> unsupported(child, ops));
            case FilterNode.Or or -> or.nodes().stream().anyMatch(child -> unsupported(child, ops));
            case FilterNode.Not not -> unsupported(not.node(), ops);
            default -> false;
        };
    }

    /** 직접·원격 capability 모두 원천을 알리지 않아 실행 전에 unsupported-capability다(spec/ir 4.14). */
    private static void assertUnsupportedSource(org.junit.jupiter.api.function.Executable direct,
            org.junit.jupiter.api.function.Executable viaRemote) {
        for (org.junit.jupiter.api.function.Executable check : List.of(direct, viaRemote)) {
            IrException e = assertThrows(IrException.class, check);
            assertEquals(ProblemTypes.UNSUPPORTED_CAPABILITY, e.problemType());
        }
    }

    private static Json read(Path path) throws Exception {
        return Json.parse(Files.readString(path, StandardCharsets.UTF_8));
    }

    // --- spec/ir/examples --------------------------------------------------

    @ParameterizedTest(name = "{0}")
    @MethodSource("searchExamples")
    @DisplayName("검색 예제: 기준 구현과 행·순서·잘림·커서 유무가 같다 (직접·원격)")
    void searchExample(Path path) throws Exception {
        SearchQuery example = IrReader.readSearchQuery(read(path), "/ir");
        ExecutionContext ctx = Results.context(Dataset.TENANT);
        if (example.source() != Source.RECORDS) {
            // 원천 attacks(S8)는 이 엔진이 하지 않는다: capability에 없어 실행 전에 거절하고(4.14), 검증을 건너뛰어도
            // 레코드로 조용히 읽지 않는다. 원격 경로도 같은 capability를 알린다.
            assertUnsupportedSource(() -> validator.validate(example,
                    fixture.engine.capabilities()), () -> validator.validate(example, remote.capabilities()));
            QueryException e = assertThrows(QueryException.class, () -> Results.search(fixture.engine, example, ctx));
            assertEquals(ProblemTypes.UNSUPPORTED_CAPABILITY, e.problemType());
            return;
        }
        if (usesUnsupportedFilterOp(example.filter())) {
            // 이 엔진이 아직 알리지 않는 필터 op — 실행 전에 unsupported-capability(4.10). 원격도 같다.
            assertUnsupportedSource(() -> validator.validate(example, fixture.engine.capabilities()),
                    () -> validator.validate(example, remote.capabilities()));
            return;
        }
        validator.validate(example, fixture.engine.capabilities());
        if (example.cursor().isPresent()) {
            // 예제의 자리표시 커서는 어느 엔진의 것도 아니다 — 모두 거절해야 한다(§4.7).
            for (QueryEngine engine : List.of(memory, fixture.engine, remote)) {
                QueryException e = assertThrows(QueryException.class,
                        () -> Results.search(engine, example, ctx));
                assertEquals(ProblemTypes.INVALID_CURSOR, e.problemType(), engine.name());
            }
            assertPagingMatches(new SearchQuery(example.comment(), example.timeRange(), example.filter(),
                    example.sort(), Optional.empty(), example.limit(), example.fields()));
            return;
        }
        assertSearchMatches(example, ctx);
        assertEquals(memory.count(example.toCountQuery(), ctx).count(),
                fixture.engine.count(example.toCountQuery(), ctx).count());
        assertEquals(memory.count(example.toCountQuery(), ctx).count(),
                remote.count(example.toCountQuery(), ctx).count());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("statsExamples")
    @DisplayName("통계 예제: 기준 구현과 표가 같다 (직접·원격)")
    void statsExample(Path path) throws Exception {
        AggregationQuery query = IrReader.readAggregationQuery(read(path), "/ir");
        if (query.source() != Source.RECORDS) {
            assertUnsupportedSource(() -> validator.validate(query,
                    fixture.engine.capabilities(), 100_000), () -> validator.validate(query, remote.capabilities(), 100_000));
            QueryException e = assertThrows(QueryException.class,
                    () -> fixture.engine.aggregate(query, Results.context(Dataset.TENANT)));
            assertEquals(ProblemTypes.UNSUPPORTED_CAPABILITY, e.problemType());
            return;
        }
        if (usesUnsupportedFilterOp(query.filter())) {
            assertUnsupportedSource(() -> validator.validate(query, fixture.engine.capabilities(), 100_000),
                    () -> validator.validate(query, remote.capabilities(), 100_000));
            return;
        }
        if (usesUnsupportedMetric(query)) {
            // S7 min·max·avg는 이 엔진이 아직 하지 않는다. 틀린 값 대신 실행 전에 unsupported-capability로
            // 거절하는지 본다(spec/ir/README.md 4.10). 원격 경로도 같은 capability를 알린다.
            IrException e = assertThrows(IrException.class,
                    () -> validator.validate(query, fixture.engine.capabilities(), 100_000));
            assertEquals(ProblemTypes.UNSUPPORTED_CAPABILITY, e.problemType());
            assertThrows(IrException.class, () -> validator.validate(query, remote.capabilities(), 100_000));
            return;
        }
        validator.validate(query, fixture.engine.capabilities(), 100_000);
        ExecutionContext ctx = Results.context(Dataset.TENANT);
        Results.Table expected = Results.Table.of(memory.aggregate(query, ctx));
        assertFalse(expected.rows().isEmpty() && query.aggregation().kind().wireName().equals("top_n"),
                "데이터셋이 예제를 비어 있지 않게 덮어야 대조가 뜻이 있다");
        var lucene = fixture.engine.aggregate(query, ctx);
        assertEquals(expected, Results.Table.of(lucene));
        assertTrue(lucene.fromRollup().isEmpty(), "롤업이 없는 엔진은 from_rollup을 비워 둔다");
        assertTrue(lucene.scannedRows().isPresent());
        assertEquals(expected, Results.Table.of(remote.aggregate(query, ctx)));
    }

    // --- 의미 규칙 -----------------------------------------------------------

    /** 스키마 필드만 쓰는 질의: 세 경로 모두 대조한다. */
    static Stream<String> schemaQueries() {
        String range = "\"time_range\":{\"from\":\"2026-11-01T00:00:00Z\",\"to\":\"2026-12-01T00:00:00Z\"}";
        return Stream.of(
                // ne는 "있고 다르다", not+eq는 "없거나 다르다" (§3.2)
                "{\"version\":\"v0\"," + range + ",\"filter\":{\"op\":\"ne\",\"field\":\"user\",\"value\":{\"type\":\"string\",\"value\":\"alice\"}}}",
                "{\"version\":\"v0\"," + range + ",\"filter\":{\"op\":\"not\",\"node\":{\"op\":\"eq\",\"field\":\"user\",\"value\":{\"type\":\"string\",\"value\":\"alice\"}}}}",
                // eq는 대소문자를 구분한다(기준 구현)
                "{\"version\":\"v0\"," + range + ",\"filter\":{\"op\":\"eq\",\"field\":\"action\",\"value\":{\"type\":\"string\",\"value\":\"deny\"}}}",
                // contains: 기본 대소문자 무시, case_sensitive, 와일드카드 글자를 그대로 찾는다
                "{\"version\":\"v0\"," + range + ",\"filter\":{\"op\":\"contains\",\"field\":\"user\",\"value\":\"ALI\"}}",
                "{\"version\":\"v0\"," + range + ",\"filter\":{\"op\":\"contains\",\"field\":\"user\",\"value\":\"Ali\",\"case_sensitive\":true}}",
                "{\"version\":\"v0\"," + range + ",\"filter\":{\"op\":\"contains\",\"field\":\"url\",\"value\":\"login*\"}}",
                "{\"version\":\"v0\"," + range + ",\"filter\":{\"op\":\"starts_with\",\"field\":\"url\",\"value\":\"HTTPS://EXAMPLE.TEST/a\"}}",
                // 숫자 범위·경계
                "{\"version\":\"v0\"," + range + ",\"filter\":{\"op\":\"range\",\"field\":\"severity\",\"from\":{\"type\":\"int64\",\"value\":4},\"to\":{\"type\":\"int64\",\"value\":8},\"include_to\":true}}",
                // ip: 같음, 범위(IPv4가 IPv6보다 앞), in
                "{\"version\":\"v0\"," + range + ",\"filter\":{\"op\":\"range\",\"field\":\"src_ip\",\"from\":{\"type\":\"ip\",\"value\":\"198.51.100.0\"},\"to\":{\"type\":\"ip\",\"value\":\"203.0.113.100\"}}}",
                "{\"version\":\"v0\"," + range + ",\"filter\":{\"op\":\"gte\",\"field\":\"src_ip\",\"value\":{\"type\":\"ip\",\"value\":\"203.0.113.200\"}}}",
                "{\"version\":\"v0\"," + range + ",\"filter\":{\"op\":\"in\",\"field\":\"src_ip\",\"values\":[{\"type\":\"ip\",\"value\":\"2001:db8::1\"},{\"type\":\"ip\",\"value\":\"10.0.0.1\"}]}}",
                // 문자열·국가 범위, 시각 비교, 존재
                "{\"version\":\"v0\"," + range + ",\"filter\":{\"op\":\"lt\",\"field\":\"action\",\"value\":{\"type\":\"string\",\"value\":\"deny\"}}}",
                "{\"version\":\"v0\"," + range + ",\"filter\":{\"op\":\"in\",\"field\":\"src_country\",\"values\":[{\"type\":\"country\",\"value\":\"KR\"},{\"type\":\"country\",\"value\":\"JP\"}]}}",
                "{\"version\":\"v0\"," + range + ",\"filter\":{\"op\":\"gte\",\"field\":\"recv_time\",\"value\":{\"type\":\"timestamp\",\"value\":\"2026-11-30T23:10:02Z\"}}}",
                "{\"version\":\"v0\"," + range + ",\"filter\":{\"op\":\"not\",\"node\":{\"op\":\"exists\",\"field\":\"signature\"}}}",
                // 타입이 맞지 않는 비교는 거짓이다(ne는 참)
                "{\"version\":\"v0\"," + range + ",\"filter\":{\"op\":\"ne\",\"field\":\"src_ip\",\"value\":{\"type\":\"ip\",\"value\":\"203.0.113.45\"}}}",
                // 정렬: 값이 없는 문서는 asc에서 앞, desc에서 뒤. 같은 값은 offset 순
                "{\"version\":\"v0\"," + range + ",\"sort\":[{\"field\":\"user\",\"order\":\"asc\"}]}",
                "{\"version\":\"v0\"," + range + ",\"sort\":[{\"field\":\"user\",\"order\":\"desc\"}]}",
                "{\"version\":\"v0\"," + range + ",\"sort\":[{\"field\":\"dst_port\",\"order\":\"asc\"},{\"field\":\"src_ip\",\"order\":\"desc\"}]}",
                "{\"version\":\"v0\"," + range + ",\"sort\":[{\"field\":\"event_time\",\"order\":\"desc\"}],\"limit\":3}",
                // 투영: 시간 축은 빠뜨려도 들어간다
                "{\"version\":\"v0\",\"time_range\":{\"field\":\"recv_time\",\"from\":\"2026-11-01T00:00:00Z\",\"to\":\"2026-12-01T00:00:00Z\"},\"fields\":[\"action\"]}");
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("schemaQueries")
    @DisplayName("의미 규칙: 기준 구현과 같다 (직접·원격)")
    void schemaQuery(String ir) throws Exception {
        SearchQuery query = IrReader.readSearchQuery(Json.parse(ir), "/ir");
        validator.validate(query, fixture.engine.capabilities());
        assertSearchMatches(query, Results.context(Dataset.TENANT));
    }

    /** 테스트가 더한 필드(double·bool·타입이 둘인 이름). 스키마 검증기를 거치지 않으므로 직접 경로만 본다. */
    static Stream<String> testFieldQueries() {
        String range = "\"time_range\":{\"from\":\"2026-11-01T00:00:00Z\",\"to\":\"2026-12-01T00:00:00Z\"}";
        return Stream.of(
                // double 같음: 0.0과 -0.0은 같다
                "{\"version\":\"v0\"," + range + ",\"filter\":{\"op\":\"eq\",\"field\":\"score\",\"value\":{\"type\":\"double\",\"value\":0.0}}}",
                "{\"version\":\"v0\"," + range + ",\"filter\":{\"op\":\"eq\",\"field\":\"score\",\"value\":{\"type\":\"int64\",\"value\":2}}}",
                "{\"version\":\"v0\"," + range + ",\"filter\":{\"op\":\"gte\",\"field\":\"score\",\"value\":{\"type\":\"int64\",\"value\":0}}}",
                "{\"version\":\"v0\"," + range + ",\"filter\":{\"op\":\"in\",\"field\":\"score\",\"values\":[{\"type\":\"double\",\"value\":0.0},{\"type\":\"double\",\"value\":1.5}]}}",
                // 정수 필드와 double 리터럴(스키마 검증기는 int32 필드에 double을 막지만 엔진은 규칙대로 답해야 한다)
                "{\"version\":\"v0\"," + range + ",\"filter\":{\"op\":\"gt\",\"field\":\"severity\",\"value\":{\"type\":\"double\",\"value\":4.5}}}",
                "{\"version\":\"v0\"," + range + ",\"filter\":{\"op\":\"eq\",\"field\":\"severity\",\"value\":{\"type\":\"double\",\"value\":5.0}}}",
                "{\"version\":\"v0\"," + range + ",\"filter\":{\"op\":\"lte\",\"field\":\"severity\",\"value\":{\"type\":\"double\",\"value\":-0.5}}}",
                "{\"version\":\"v0\"," + range + ",\"filter\":{\"op\":\"eq\",\"field\":\"flag\",\"value\":{\"type\":\"bool\",\"value\":false}}}",
                // 목록: 같음·in은 "원소 중 하나", 순서 비교는 언제나 거짓, 빈 목록은 값이 있다(exists 참)
                "{\"version\":\"v0\"," + range + ",\"filter\":{\"op\":\"eq\",\"field\":\"tags\",\"value\":{\"type\":\"string\",\"value\":\"scan\"}}}",
                "{\"version\":\"v0\"," + range + ",\"filter\":{\"op\":\"eq\",\"field\":\"tags\",\"value\":{\"type\":\"string\",\"value\":\"\"}}}",
                "{\"version\":\"v0\"," + range + ",\"filter\":{\"op\":\"ne\",\"field\":\"tags\",\"value\":{\"type\":\"string\",\"value\":\"Scan\"}}}",
                "{\"version\":\"v0\"," + range + ",\"filter\":{\"op\":\"in\",\"field\":\"tags\",\"values\":[{\"type\":\"string\",\"value\":\"lateral\"},{\"type\":\"string\",\"value\":\"T1190\"}]}}",
                "{\"version\":\"v0\"," + range + ",\"filter\":{\"op\":\"contains\",\"field\":\"tags\",\"value\":\"SCA\"}}",
                "{\"version\":\"v0\"," + range + ",\"filter\":{\"op\":\"contains\",\"field\":\"tags\",\"value\":\"Sca\",\"case_sensitive\":true}}",
                "{\"version\":\"v0\"," + range + ",\"filter\":{\"op\":\"starts_with\",\"field\":\"tags\",\"value\":\"t1\"}}",
                "{\"version\":\"v0\"," + range + ",\"filter\":{\"op\":\"lt\",\"field\":\"tags\",\"value\":{\"type\":\"string\",\"value\":\"z\"}}}",
                "{\"version\":\"v0\"," + range + ",\"filter\":{\"op\":\"exists\",\"field\":\"tags\"}}",
                "{\"version\":\"v0\"," + range + ",\"filter\":{\"op\":\"not\",\"node\":{\"op\":\"exists\",\"field\":\"codes\"}}}",
                "{\"version\":\"v0\"," + range + ",\"filter\":{\"op\":\"eq\",\"field\":\"codes\",\"value\":{\"type\":\"int64\",\"value\":89}}}",
                "{\"version\":\"v0\"," + range + ",\"filter\":{\"op\":\"ne\",\"field\":\"codes\",\"value\":{\"type\":\"int64\",\"value\":89}}}",
                "{\"version\":\"v0\"," + range + ",\"filter\":{\"op\":\"in\",\"field\":\"codes\",\"values\":[{\"type\":\"int64\",\"value\":-1},{\"type\":\"int64\",\"value\":5}]}}",
                "{\"version\":\"v0\"," + range + ",\"filter\":{\"op\":\"gt\",\"field\":\"codes\",\"value\":{\"type\":\"int64\",\"value\":0}}}",
                "{\"version\":\"v0\"," + range + ",\"filter\":{\"op\":\"eq\",\"field\":\"codes\",\"value\":{\"type\":\"double\",\"value\":89.0}}}",
                "{\"version\":\"v0\"," + range + ",\"sort\":[{\"field\":\"score\",\"order\":\"asc\"}]}");
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("testFieldQueries")
    @DisplayName("double·bool·목록 필드: 기준 구현과 같다")
    void testFieldQuery(String ir) throws Exception {
        SearchQuery query = IrReader.readSearchQuery(Json.parse(ir), "/ir");
        ExecutionContext ctx = Results.context(Dataset.TENANT);
        Results.Search expected = Results.search(memory, query, ctx);
        Results.Search actual = Results.search(fixture.engine, query, ctx);
        assertEquals(expected.rows(), actual.rows());
    }

    @org.junit.jupiter.api.Test
    @DisplayName("집계: sum(double)·distinct_count(정확)·값 없는 차원이 기준 구현과 같다")
    void aggregationEdges() throws Exception {
        String range = "\"time_range\":{\"from\":\"2026-11-01T00:00:00Z\",\"to\":\"2026-12-01T00:00:00Z\"}";
        for (String ir : List.of(
                "{\"version\":\"v0\"," + range + ",\"aggregation\":{\"kind\":\"group_by\",\"fields\":[\"user\"],\"metrics\":[{\"op\":\"sum\",\"field\":\"score\"},{\"op\":\"distinct_count\",\"field\":\"src_ip\",\"approximate\":false}],\"limit\":100}}",
                "{\"version\":\"v0\"," + range + ",\"aggregation\":{\"kind\":\"top_n\",\"field\":\"flag\",\"limit\":5}}",
                "{\"version\":\"v0\"," + range + ",\"aggregation\":{\"kind\":\"time_series\",\"interval\":\"1h\",\"metrics\":[{\"op\":\"count\"}],\"group_by\":[\"src_country\",\"proto\"],\"limit\":2}}",
                "{\"version\":\"v0\",\"time_range\":{\"from\":\"2020-01-01T00:00:00Z\",\"to\":\"2020-01-02T00:00:00Z\"},\"aggregation\":{\"kind\":\"group_by\",\"fields\":[\"user\"],\"metrics\":[{\"op\":\"sum\",\"field\":\"bytes\"}],\"limit\":10}}")) {
            AggregationQuery query = IrReader.readAggregationQuery(Json.parse(ir), "/ir");
            ExecutionContext ctx = Results.context(Dataset.TENANT);
            assertEquals(Results.Table.of(memory.aggregate(query, ctx)),
                    Results.Table.of(fixture.engine.aggregate(query, ctx)), ir);
        }
    }

    // --- 도우미 --------------------------------------------------------------

    private void assertSearchMatches(SearchQuery query, ExecutionContext ctx) throws QueryException {
        Results.Search expected = Results.search(memory, query, ctx);
        for (QueryEngine engine : List.of(fixture.engine, remote)) {
            Results.Search actual = Results.search(engine, query, ctx);
            assertEquals(expected.rows(), actual.rows(), engine.getClass().getSimpleName());
            assertEquals(expected.outcome().returnedRows(), actual.outcome().returnedRows());
            assertEquals(expected.outcome().truncated(), actual.outcome().truncated());
            assertEquals(expected.outcome().nextCursor().isPresent(), actual.outcome().nextCursor().isPresent());
            assertTrue(actual.outcome().scannedRows().isPresent(), "스캔 행 수를 채운다(§3.9)");
        }
    }

    /** 한 행씩 페이지를 넘기며 전부 읽은 결과가 기준 구현과 같다(§4.6 이어 읽기). */
    private void assertPagingMatches(SearchQuery query) throws QueryException {
        ExecutionContext ctx = Results.context(Dataset.TENANT);
        List<String> expected = pageThrough(memory, query, ctx);
        assertFalse(expected.isEmpty());
        assertEquals(expected, pageThrough(fixture.engine, query, ctx));
        assertEquals(expected, pageThrough(remote, query, ctx));
    }

    private static List<String> pageThrough(QueryEngine engine, SearchQuery query, ExecutionContext ctx)
            throws QueryException {
        List<String> rows = new java.util.ArrayList<>();
        Optional<String> cursor = Optional.empty();
        for (int page = 0; page < 1000; page++) {
            SearchQuery one = new SearchQuery(query.comment(), query.timeRange(), query.filter(), query.sort(),
                    cursor, Optional.of(1), query.fields());
            Results.Search result = Results.search(engine, one, ctx);
            rows.addAll(result.rows());
            cursor = result.outcome().nextCursor();
            if (cursor.isEmpty()) {
                return rows;
            }
        }
        throw new AssertionError("페이지가 끝나지 않는다");
    }
}
