package dev.clipsplatform.data.query;

// 실행 계층의 강제 사항: 테넌트 주입을 우회할 수 없다, 엔진을 이름으로 고른다, 상한을 올릴 수 없다.
// 근거: ADR-0002, spec/interfaces/query-engine.md §1·§3, docs/coding-rules.md §3.3.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.fields.StaticFieldRegistry;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.CountQuery;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.ir.TimeField;
import dev.clipsplatform.data.query.ir.TimeRange;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import java.lang.reflect.Method;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class QueryExecutorTest {

    private static final TimeRange DAY = new TimeRange(TimeField.EVENT_TIME,
            Instant.parse("2026-11-30T00:00:00Z"), Instant.parse("2026-12-01T00:00:00Z"));

    private static final QueryCaller CALLER =
            new QueryCaller(SampleRecords.TENANT, Set.of(SampleRecords.SITE_HQ), "request-1");

    @Test
    @DisplayName("엔진은 호출자가 아니라 실행 계층이 만든 ExecutionContext를 받는다")
    void tenantIsInjected() throws QueryException {
        RecordingEngine engine = new RecordingEngine("recording");
        QueryExecutor executor = executor(List.of(engine), QueryLimits.defaults());
        executor.search(search(), CALLER, ExecutionOptions.defaults(), row -> true);
        ExecutionContext seen = engine.lastContext().orElseThrow();
        assertEquals(SampleRecords.TENANT, seen.tenantId());
        assertEquals(Set.of(SampleRecords.SITE_HQ), seen.siteIds());
        assertEquals("request-1", seen.requestId());
        assertEquals(QueryLimits.DEFAULT_MAX_SCANNED_ROWS, seen.maxScannedRows());
        assertEquals(QueryLimits.DEFAULT_TIMEOUT, seen.timeout());
    }

    @Test
    @DisplayName("등록부는 엔진 인스턴스를 내주지 않는다 (주입을 우회할 길을 없앤다)")
    void registryDoesNotLeakEngines() {
        for (Method method : QueryEngineRegistry.class.getMethods()) {
            if (method.getDeclaringClass() != QueryEngineRegistry.class) {
                continue;
            }
            String signature = method.getName() + " -> " + method.getGenericReturnType().getTypeName();
            assertFalse(signature.contains(QueryEngine.class.getName()),
                    "공개 메서드가 엔진을 돌려준다: " + signature);
        }
    }

    @Test
    @DisplayName("요청의 engine 이름으로 구현을 고르고, 없으면 기본 엔진을 쓴다")
    void engineSelection() throws QueryException {
        InMemoryQueryEngine clickhouseLike = new InMemoryQueryEngine("engine-a", SampleRecords.all());
        InMemoryQueryEngine luceneLike = new InMemoryQueryEngine("engine-b", SampleRecords.all());
        QueryExecutor executor = executor(List.of(clickhouseLike, luceneLike), QueryLimits.defaults());

        SearchExecution byName = executor.search(search(), CALLER,
                ExecutionOptions.ofEngine(Optional.of("engine-b")), row -> true);
        assertEquals("engine-b", byName.engine());
        assertFalse(byName.engineDefaultUsed());

        SearchExecution byDefault =
                executor.search(search(), CALLER, ExecutionOptions.defaults(), row -> true);
        assertEquals("engine-a", byDefault.engine(), "등록 순서의 첫 번째가 기본 엔진이다");
        assertTrue(byDefault.engineDefaultUsed());
    }

    @Test
    @DisplayName("모르는 엔진 이름은 engine-unavailable로 거절한다")
    void unknownEngineRejected() {
        QueryExecutor executor = executor(List.of(new InMemoryQueryEngine(SampleRecords.all())),
                QueryLimits.defaults());
        QueryException e = assertThrows(QueryException.class, () -> executor.search(search(), CALLER,
                ExecutionOptions.ofEngine(Optional.of("clickhouse")), row -> true));
        assertEquals(ProblemTypes.ENGINE_UNAVAILABLE, e.problemType());
    }

    @Test
    @DisplayName("죽은 엔진도 engine-unavailable로 거절한다")
    void deadEngineRejected() {
        QueryExecutor executor = executor(List.of(new UnavailableEngine()), QueryLimits.defaults());
        QueryException e = assertThrows(QueryException.class,
                () -> executor.search(search(), CALLER, ExecutionOptions.defaults(), row -> true));
        assertEquals(ProblemTypes.ENGINE_UNAVAILABLE, e.problemType());
    }

    @Test
    @DisplayName("측정값이 실행 정보에 담긴다 (콘솔·bench가 저장소를 비교하는 근거)")
    void measurementsReturned() throws QueryException {
        QueryExecutor executor = executor(List.of(new InMemoryQueryEngine(SampleRecords.all())),
                QueryLimits.defaults());
        List<Long> rows = new ArrayList<>();
        SearchExecution execution = executor.search(search(), CALLER, ExecutionOptions.defaults(),
                row -> rows.add(row.timeMicros()));
        assertTrue(execution.outcome().tookMillis() >= 0);
        assertTrue(execution.outcome().scannedRows().isPresent());
        assertEquals(rows.size(), execution.outcome().returnedRows());
        assertEquals(Math.min(QueryLimits.DEFAULT_MAX_ROWS, 100), execution.limitApplied());
    }

    @Test
    @DisplayName("질의의 limit보다 설정 상한이 낮으면 상한이 이긴다")
    void rowLimitCannotBeRaisedByQuery() throws QueryException {
        QueryExecutor executor = executor(List.of(new InMemoryQueryEngine(SampleRecords.all())),
                QueryLimits.defaults().withMaxRows(1));
        List<Long> rows = new ArrayList<>();
        SearchExecution execution = executor.search(search(), CALLER, ExecutionOptions.defaults(),
                row -> rows.add(row.timeMicros()));
        assertEquals(1, rows.size());
        assertEquals(1, execution.limitApplied());
        assertTrue(execution.outcome().truncated());
    }

    @Test
    @DisplayName("요청은 시간 상한을 낮출 수만 있다")
    void timeoutCanOnlyBeLowered() throws QueryException {
        RecordingEngine engine = new RecordingEngine("recording");
        QueryExecutor executor = executor(List.of(engine), QueryLimits.defaults());

        executor.search(search(), CALLER,
                ExecutionOptions.defaults().withTimeoutAtMost(Duration.ofSeconds(1)), row -> true);
        assertEquals(Duration.ofSeconds(1), engine.lastContext().orElseThrow().timeout());

        executor.search(search(), CALLER,
                ExecutionOptions.defaults().withTimeoutAtMost(Duration.ofHours(1)), row -> true);
        assertEquals(QueryLimits.DEFAULT_TIMEOUT, engine.lastContext().orElseThrow().timeout());
    }

    @Test
    @DisplayName("건수 질의도 같은 검증과 주입을 거친다")
    void countGoesThroughTheSamePath() throws QueryException {
        RecordingEngine engine = new RecordingEngine("recording");
        QueryExecutor executor = executor(List.of(engine), QueryLimits.defaults());
        CountExecution execution = executor.count(search().toCountQuery(), CALLER,
                ExecutionOptions.defaults());
        assertEquals("recording", execution.engine());
        assertEquals(SampleRecords.TENANT, engine.lastContext().orElseThrow().tenantId());
    }

    @Test
    @DisplayName("요청 ID 없는 호출자를 만들 수 없다 (감사 추적이 끊기지 않게)")
    void callerNeedsRequestId() {
        assertThrows(IllegalArgumentException.class, () -> new QueryCaller(0, Set.of(), " "));
        assertThrows(IllegalArgumentException.class, () -> new QueryCaller(-1, Set.of(), "request"));
    }

    @Test
    @DisplayName("엔진을 하나도 등록하지 않으면 조립 시점에 실패한다")
    void registryNeedsAtLeastOneEngine() {
        assertThrows(IllegalArgumentException.class, () -> new QueryEngineRegistry(List.of()));
        assertThrows(IllegalArgumentException.class, () -> new QueryEngineRegistry(List.of(
                new InMemoryQueryEngine("same", SampleRecords.all()),
                new InMemoryQueryEngine("same", SampleRecords.all()))));
    }

    private static QueryExecutor executor(List<? extends QueryEngine> engines, QueryLimits limits) {
        return new QueryExecutor(new QueryEngineRegistry(engines), StaticFieldRegistry.provisional(),
                limits);
    }

    private static SearchQuery search() {
        return SearchQuery.of(DAY, Optional.empty());
    }

    /** 엔진이 받은 {@link ExecutionContext}를 기록한다. 주입을 증명하는 데 쓴다. */
    private static final class RecordingEngine implements QueryEngine {

        private final String name;
        private final InMemoryQueryEngine delegate;
        private ExecutionContext lastContext;

        RecordingEngine(String name) {
            this.name = name;
            this.delegate = new InMemoryQueryEngine(name, SampleRecords.all());
        }

        Optional<ExecutionContext> lastContext() {
            return Optional.ofNullable(lastContext);
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public Capabilities capabilities() {
            return delegate.capabilities();
        }

        @Override
        public boolean available() {
            return true;
        }

        @Override
        public SearchOutcome search(SearchQuery query, ExecutionContext ctx, RowSink sink)
                throws QueryException {
            lastContext = ctx;
            return delegate.search(query, ctx, sink);
        }

        @Override
        public AggregationOutcome aggregate(AggregationQuery query, ExecutionContext ctx)
                throws QueryException {
            lastContext = ctx;
            return delegate.aggregate(query, ctx);
        }

        @Override
        public CountOutcome count(CountQuery query, ExecutionContext ctx) throws QueryException {
            lastContext = ctx;
            return delegate.count(query, ctx);
        }
    }

    /** 저장소가 죽은 엔진. */
    private static final class UnavailableEngine implements QueryEngine {

        private final InMemoryQueryEngine delegate = new InMemoryQueryEngine("down", List.of());

        @Override
        public String name() {
            return "down";
        }

        @Override
        public Capabilities capabilities() {
            return delegate.capabilities();
        }

        @Override
        public boolean available() {
            return false;
        }

        @Override
        public SearchOutcome search(SearchQuery query, ExecutionContext ctx, RowSink sink) {
            throw new IllegalStateException("available()이 false인 엔진은 호출되지 않는다");
        }

        @Override
        public AggregationOutcome aggregate(AggregationQuery query, ExecutionContext ctx) {
            throw new IllegalStateException("available()이 false인 엔진은 호출되지 않는다");
        }

        @Override
        public CountOutcome count(CountQuery query, ExecutionContext ctx) {
            throw new IllegalStateException("available()이 false인 엔진은 호출되지 않는다");
        }
    }
}
