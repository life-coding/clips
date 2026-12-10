package dev.clipsplatform.data.lucene;

// G21: S13 집계 뒤 조건(having, spec/ir/README.md §3.6)과 백분위(percentile, §3.5)를 Lucene이 기준 구현과 같게 답하는지(직접·원격),
// capability 신고, 백분위 입력 값의 메모리 상한(§5.3과 같은 방식)을 본다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.ExecutionContext;
import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryLimits;
import dev.clipsplatform.data.query.QueryValidator;
import dev.clipsplatform.data.query.engine.remote.RemoteEngineConfig;
import dev.clipsplatform.data.query.engine.remote.RemoteQueryEngine;
import dev.clipsplatform.data.query.engine.remote.RemoteWire;
import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.IrException;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.ir.Source;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HavingPercentileTest {

    private static final String RANGE = "\"time_range\":{\"from\":\"2026-11-01T00:00:00Z\",\"to\":\"2026-12-01T00:00:00Z\"}";

    @TempDir
    static Path dir;

    private LuceneFixture fixture;
    private InMemoryQueryEngine memory;
    private QueryServer server;
    private RemoteQueryEngine remote;
    private final QueryValidator validator = new QueryValidator(SchemaFieldRegistry.load(), QueryLimits.defaults());

    @BeforeAll
    void setUp() throws Exception {
        fixture = LuceneFixture.withDataset(dir);
        memory = new InMemoryQueryEngine(Dataset.memory(fixture.catalog, Dataset.records(fixture.catalog)));
        server = new QueryServer(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 4, fixture.engine,
                SchemaFieldRegistry.load(), () -> "{}");
        remote = new RemoteQueryEngine(RemoteEngineConfig.of("lucene", URI.create("http://127.0.0.1:" + server.port())));
        assertTrue(remote.available());
    }

    @AfterAll
    void tearDown() throws Exception {
        remote.close();
        server.close();
        fixture.close();
    }

    static Stream<String[]> queries() {
        return Stream.of(
                new String[] {"q20 모양: 고유 목적지 포트 ≥ 2인 출발지, limit은 조건 뒤", "{\"kind\":\"group_by\","
                        + "\"fields\":[\"src_ip\"],\"metrics\":[{\"op\":\"distinct_count\",\"field\":\"dst_port\","
                        + "\"alias\":\"ports\",\"approximate\":false},{\"op\":\"count\"}],\"having\":[{\"key\":\"ports\","
                        + "\"op\":\"gte\",\"value\":{\"type\":\"int64\",\"value\":2}}],\"sort\":[{\"key\":\"ports\","
                        + "\"order\":\"desc\"}],\"limit\":1}"},
                new String[] {"조건 둘(and)·double 리터럴·sum", "{\"kind\":\"group_by\",\"fields\":[\"category\"],"
                        + "\"metrics\":[{\"op\":\"count\"},{\"op\":\"sum\",\"field\":\"bytes\"}],\"having\":[{\"key\":"
                        + "\"count\",\"op\":\"gt\",\"value\":{\"type\":\"int64\",\"value\":2}},{\"key\":\"sum_bytes\","
                        + "\"op\":\"lt\",\"value\":{\"type\":\"double\",\"value\":100000.5}}],\"limit\":10}"},
                new String[] {"q23 모양: 정확·근사 백분위(근사도 정확으로 답한다), int64", "{\"kind\":\"group_by\","
                        + "\"fields\":[\"category\"],\"metrics\":[{\"op\":\"percentile\",\"field\":\"bytes\",\"p\":50},"
                        + "{\"op\":\"percentile\",\"field\":\"bytes\",\"p\":95},{\"op\":\"percentile\",\"field\":\"bytes\","
                        + "\"p\":99,\"approximate\":false},{\"op\":\"count\"}],\"sort\":[{\"key\":\"p95_bytes\","
                        + "\"order\":\"desc\"}],\"limit\":20}"},
                new String[] {"백분위 null 그룹(값 없음)은 정렬 맨 뒤, int32·double 필드", "{\"kind\":\"group_by\","
                        + "\"fields\":[\"user\"],\"metrics\":[{\"op\":\"percentile\",\"field\":\"score\",\"p\":10},"
                        + "{\"op\":\"percentile\",\"field\":\"severity\",\"p\":90,\"approximate\":false}],"
                        + "\"sort\":[{\"key\":\"p10_score\",\"order\":\"asc\"}],\"limit\":20}"},
                new String[] {"백분위에 having(null이면 ne도 거짓)", "{\"kind\":\"group_by\",\"fields\":[\"user\"],"
                        + "\"metrics\":[{\"op\":\"percentile\",\"field\":\"score\",\"p\":50,\"alias\":\"mid\"}],"
                        + "\"having\":[{\"key\":\"mid\",\"op\":\"ne\",\"value\":{\"type\":\"double\",\"value\":-9.5}}],"
                        + "\"limit\":20}"},
                new String[] {"top_n 순위 지표가 백분위", "{\"kind\":\"top_n\",\"field\":\"src_country\",\"limit\":3,"
                        + "\"metric\":{\"op\":\"percentile\",\"field\":\"bytes\",\"p\":75,\"approximate\":false}}"},
                new String[] {"시계열 지표가 백분위", "{\"kind\":\"time_series\",\"interval\":\"1d\",\"metrics\":["
                        + "{\"op\":\"percentile\",\"field\":\"bytes\",\"p\":50},{\"op\":\"count\"}]}"});
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("queries")
    @DisplayName("기준 구현과 같은 표 (직접, 스키마 필드만 쓰면 원격도)")
    void matchesReference(String name, String aggregation) throws Exception {
        AggregationQuery query = query(aggregation);
        // 테스트가 더한 double 필드(score)는 스키마 레지스트리에 없어 검증기·원격(같은 검증기)을 거치지 않는다 — 직접 경로만 본다
        // (InMemoryParityTest.testFieldQuery와 같다).
        boolean schemaFieldsOnly = !aggregation.contains("\"score\"");
        if (schemaFieldsOnly) {
            validator.validate(query, fixture.engine.capabilities(), 100_000);
            validator.validate(query, remote.capabilities(), 100_000);
        }
        ExecutionContext ctx = Results.context(Dataset.TENANT);
        Results.Table expected = Results.Table.of(memory.aggregate(query, ctx));
        assertFalse(expected.rows().isEmpty(), "데이터셋이 질의를 덮어야 대조가 뜻이 있다: " + name);
        assertEquals(expected, Results.Table.of(fixture.engine.aggregate(query, ctx)), name);
        if (schemaFieldsOnly) {
            assertEquals(expected, Results.Table.of(remote.aggregate(query, ctx)), name + " (원격)");
        }
    }

    @Test
    @DisplayName("q20 모양: limit 1이어도 조건에 맞는 출발지 — 건수 순위가 아니다")
    void havingBeforeLimit() throws Exception {
        var rows = fixture.engine.aggregate(query(queries().toList().get(0)[1]), Results.context(Dataset.TENANT)).rows();
        // 203.0.113.45는 포트 445·443·22 — 고유 3. 다른 출발지는 2 미만.
        assertEquals(List.of(List.of("203.0.113.45", 3L, 3L)), rows);
    }

    @Test
    @DisplayName("capability: metricOps에 percentile을 알린다(원격도 같게). 원천은 여전히 records뿐 — attacks 시계열은 4.14로 거절")
    void capabilities() throws Exception {
        assertTrue(fixture.engine.capabilities().metricOps().contains("percentile"));
        assertTrue(remote.capabilities().metricOps().contains("percentile"));
        assertFalse(fixture.engine.capabilities().supportsSource(Source.ATTACKS));
        AggregationQuery attackSeries = IrReader.readAggregationQuery(Json.parse("{\"version\":\"v0\",\"source\":"
                + "\"attacks\"," + RANGE + ",\"aggregation\":{\"kind\":\"time_series\",\"interval\":\"1d\",\"metrics\":["
                + "{\"op\":\"count\"}]}}"), "/ir");
        IrException e = assertThrows(IrException.class,
                () -> validator.validate(attackSeries, remote.capabilities(), 100_000));
        assertEquals(ProblemTypes.UNSUPPORTED_CAPABILITY, e.problemType());
        assertEquals("/source", e.errors().get(0).pointer());
    }

    @Test
    @DisplayName("§5.3 방식: 백분위 입력 값도 메모리 상한에 센다 — 넘으면 근사로 바꾸지 않고 거절한다")
    void percentileValuesCountAgainstMemory() throws Exception {
        // category 둘(traffic·threat) = 그룹 2 + 값 묶음 2(그룹마다 값 32개 안). 항목 하나 256바이트.
        AggregationQuery query = query("{\"kind\":\"top_n\",\"field\":\"category\",\"limit\":5,\"metric\":{\"op\":"
                + "\"percentile\",\"field\":\"bytes\",\"p\":50,\"approximate\":false}}");
        LimitExceededException e = assertThrows(LimitExceededException.class,
                () -> fixture.engine.aggregate(query, bytes(3 * LuceneEngine.BYTES_PER_AGG_ENTRY)));
        assertEquals(RemoteWire.LIMIT_MAX_BYTES, e.limit());
        assertEquals(2, fixture.engine.aggregate(query, bytes(4 * LuceneEngine.BYTES_PER_AGG_ENTRY)).rows().size());
        assertEquals(32, Aggregator.PERCENTILE_VALUES_PER_ENTRY);
    }

    // ------------------------------------------------------------------ 도우미

    private static ExecutionContext bytes(long maxBytes) {
        return new ExecutionContext(Dataset.TENANT, Set.of(), 100, 0, maxBytes, Duration.ofSeconds(30), "t");
    }

    private static AggregationQuery query(String aggregation) throws Exception {
        return IrReader.readAggregationQuery(Json.parse("{\"version\":\"v0\"," + RANGE + ",\"aggregation\":"
                + aggregation + "}"), "/ir");
    }
}
