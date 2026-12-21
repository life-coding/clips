package dev.clipsplatform.data.query.export;

// H29: 내보내기 사전 크기 어림(SS-D16)과 보관 기간 조회(SS-D15)의 약속을 못 박는다.
// 핵심은 "모르면 막지 않는다" — 어림 실패는 -1, 보관 기간 조회 실패·데이터 없음은 Long.MIN_VALUE.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.AggregationOutcome;
import dev.clipsplatform.data.query.Capabilities;
import dev.clipsplatform.data.query.CountOutcome;
import dev.clipsplatform.data.query.ExecutionContext;
import dev.clipsplatform.data.query.QueryCaller;
import dev.clipsplatform.data.query.QueryEngine;
import dev.clipsplatform.data.query.QueryEngineRegistry;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.QueryExecutor;
import dev.clipsplatform.data.query.QueryLimits;
import dev.clipsplatform.data.query.RowSink;
import dev.clipsplatform.data.query.SearchOutcome;
import dev.clipsplatform.data.query.dsl.DslParser;
import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.CountQuery;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import dev.clipsplatform.data.query.memory.MemoryRecord;
import dev.clipsplatform.platform.job.JobContext;
import dev.clipsplatform.platform.job.JobOutcome;
import dev.clipsplatform.platform.job.JobProgress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ExportPrecheckTest {

    private static final int TENANT = 0;
    private static final int OTHER_TENANT = 7;
    private static final int SITE = 1;
    private static final FieldRegistry FIELDS = SchemaFieldRegistry.load();
    private static final QueryCaller CALLER = new QueryCaller(TENANT, Set.of(), "req-1");

    private static final Instant DAY_START = Instant.parse("2026-12-01T00:00:00Z");
    private static final Instant DAY_END = Instant.parse("2026-12-02T00:00:00Z");

    // --- 크기 어림 ---

    @Test
    @DisplayName("어림 = 건수 × 평균 줄 바이트. raw는 원본 + 개행")
    void estimatesRawBytes() {
        // 99바이트 원본 10건 → 줄마다 100바이트 → 1,000바이트.
        QueryExecutor queries = executor(lines(TENANT, DAY_START, 10, 99));
        long estimated = estimator(queries).estimate(request(ExportFormat.RAW, DAY_START, DAY_END), CALLER);
        assertEquals(1_000, estimated);
    }

    @Test
    @DisplayName("표본이 건수보다 적어도 건수로 늘려 잡는다")
    void scalesSampleToCount() {
        QueryExecutor queries = executor(lines(TENANT, DAY_START, 50, 9));
        long estimated = new ExportSizeEstimator(queries, new DslParser(FIELDS, queries.limits()), 5,
                Duration.ofSeconds(30)).estimate(request(ExportFormat.RAW, DAY_START, DAY_END), CALLER);
        assertEquals(50 * 10, estimated, "표본 5건(10바이트씩)의 평균 × 건수 50");
    }

    @Test
    @DisplayName("raw_ndjson은 JSON 껍데기와 빠져나가기만큼 크게 어림한다 — ExportWriter가 실제로 쓰는 크기와 같다")
    void ndjsonMatchesWriter(@TempDir Path dir) throws Exception {
        List<MemoryRecord> records = new ArrayList<>();
        records.add(record(TENANT, DAY_START.plusSeconds(1), "plain line"));
        records.add(record(TENANT, DAY_START.plusSeconds(2), "quote \" back\\slash\ttab"));
        records.add(record(TENANT, DAY_START.plusSeconds(3), "ctl \u0001 char"));
        QueryExecutor queries = executor(records);

        long estimated = estimator(queries).estimate(request(ExportFormat.RAW_NDJSON, DAY_START, DAY_END), CALLER);

        Path file = dir.resolve("out.ndjson");
        try (ExportWriter writer = new ExportWriter(file, ExportFormat.RAW_NDJSON, Long.MAX_VALUE)) {
            queries.search(SearchQuery.of(new dev.clipsplatform.data.query.ir.TimeRange(
                    dev.clipsplatform.data.query.ir.TimeField.EVENT_TIME, DAY_START, DAY_END), Optional.empty()),
                    CALLER, dev.clipsplatform.data.query.ExecutionOptions.defaults(), writer);
        }
        assertEquals(Files.size(file), estimated, "마이크로초가 16자리인 시각이면 바이트까지 같다");
    }

    @Test
    @DisplayName("조건에 걸리는 것이 없으면 0")
    void nothingMatchesIsZero() {
        QueryExecutor queries = executor(lines(TENANT, DAY_START, 10, 99));
        ExportRequest empty = request(ExportFormat.RAW, Instant.parse("2026-11-01T00:00:00Z"),
                Instant.parse("2026-11-02T00:00:00Z"));
        assertEquals(0, estimator(queries).estimate(empty, CALLER));
    }

    @Test
    @DisplayName("다른 테넌트의 데이터는 어림에 끼지 않는다")
    void tenantScoped() {
        List<MemoryRecord> records = new ArrayList<>(lines(TENANT, DAY_START, 10, 99));
        records.addAll(lines(OTHER_TENANT, DAY_START, 1_000, 999));
        assertEquals(1_000, estimator(executor(records)).estimate(request(ExportFormat.RAW, DAY_START, DAY_END),
                CALLER));
    }

    @Test
    @DisplayName("엔진이 거절하면(스캔 상한) 모른다 → -1(통과)")
    void engineFailureIsUnknown() {
        QueryExecutor limited = executor(lines(TENANT, DAY_START, 10, 99), QueryLimits.defaults().withMaxScannedRows(1));
        assertEquals(ExportSizeEstimator.UNKNOWN,
                estimator(limited).estimate(request(ExportFormat.RAW, DAY_START, DAY_END), CALLER));
    }

    @Test
    @DisplayName("없는 엔진 이름도 모른다 → -1(통과). 작업이 같은 오류를 적는다")
    void unknownEngineIsUnknown() {
        ExportRequest request = new ExportRequest(ExportRequest.Target.SEARCH, ExportFormat.RAW, Optional.empty(),
                micros(DAY_START), micros(DAY_END), Optional.of("no-such-engine"), true);
        assertEquals(ExportSizeEstimator.UNKNOWN,
                estimator(executor(lines(TENANT, DAY_START, 10, 99))).estimate(request, CALLER));
    }

    @Test
    @DisplayName("DSL을 해석하지 못해도 여기서 막지 않는다 → -1")
    void badDslIsUnknown() {
        ExportRequest request = new ExportRequest(ExportRequest.Target.SEARCH, ExportFormat.RAW,
                Optional.of("((( 열린 괄호"), micros(DAY_START), micros(DAY_END), Optional.empty(), true);
        assertEquals(ExportSizeEstimator.UNKNOWN,
                estimator(executor(lines(TENANT, DAY_START, 10, 99))).estimate(request, CALLER));
    }

    @Test
    @DisplayName("시간 상한을 넘기면 답이 있어도 버린다 → -1(통과)")
    void overBudgetIsUnknown() {
        SlowEngine slow = new SlowEngine(new InMemoryQueryEngine(lines(TENANT, DAY_START, 10, 99)), 50);
        QueryExecutor queries = new QueryExecutor(new QueryEngineRegistry(List.of(slow)), FIELDS,
                QueryLimits.defaults());
        long estimated = new ExportSizeEstimator(queries, new DslParser(FIELDS, queries.limits()), 10,
                Duration.ofMillis(20)).estimate(request(ExportFormat.RAW, DAY_START, DAY_END), CALLER);
        assertEquals(ExportSizeEstimator.UNKNOWN, estimated);
    }

    @Test
    @DisplayName("격리분·log_raw는 검색 IR로 어림할 수 없다 → -1(통과)")
    void otherTargetsAreUnknown() {
        ExportRequest quarantine = new ExportRequest(ExportRequest.Target.QUARANTINE, ExportFormat.RAW,
                Optional.empty(), micros(DAY_START), micros(DAY_END), Optional.empty(), true);
        assertEquals(ExportSizeEstimator.UNKNOWN,
                estimator(executor(lines(TENANT, DAY_START, 10, 99))).estimate(quarantine, CALLER));
    }

    @Test
    @DisplayName("곱셈이 넘치면 최댓값으로 묶는다 — 음수가 되어 통과하지 않는다. 표본이 비면 모른다")
    void scaleSaturates() {
        assertEquals(Long.MAX_VALUE, ExportSizeEstimator.scale(Long.MAX_VALUE / 2, 1_000, 1));
        assertEquals(ExportSizeEstimator.UNKNOWN, ExportSizeEstimator.scale(10, 0, 0));
        assertEquals(4, ExportSizeEstimator.scale(3, 4, 3), "평균 1.33… × 3 = 4 — 정수 평균(1)이면 3이 된다");
    }

    // --- 보관 기간 ---

    @Test
    @DisplayName("가장 오래된 이벤트 시각을 테넌트별로 읽는다")
    void oldestPerTenant() {
        List<MemoryRecord> records = new ArrayList<>();
        records.add(record(TENANT, Instant.parse("2026-12-05T00:00:00Z"), "b"));
        records.add(record(TENANT, Instant.parse("2026-12-03T00:00:00Z"), "a"));
        records.add(record(OTHER_TENANT, Instant.parse("2026-01-01T00:00:00Z"), "older, other tenant"));
        OldestEventProbe probe = new OldestEventProbe(executor(records));
        assertEquals(micros(Instant.parse("2026-12-03T00:00:00Z")), probe.oldestAvailableMicros(TENANT));
        assertEquals(micros(Instant.parse("2026-01-01T00:00:00Z")), probe.oldestAvailableMicros(OTHER_TENANT));
    }

    @Test
    @DisplayName("데이터가 없으면 자르지 않는다 → Long.MIN_VALUE")
    void noDataIsUnknown() {
        OldestEventProbe probe = new OldestEventProbe(executor(List.of()));
        assertEquals(Long.MIN_VALUE, probe.oldestAvailableMicros(TENANT));
    }

    @Test
    @DisplayName("조회가 실패하면 자르지 않는다 → Long.MIN_VALUE, 그리고 실패는 기억하지 않는다")
    void failureIsUnknownAndNotCached() {
        CountingEngine failing = new CountingEngine(new InMemoryQueryEngine(lines(TENANT, DAY_START, 3, 9)), true);
        MutableClock clock = new MutableClock(Instant.parse("2026-12-10T00:00:00Z"));
        OldestEventProbe probe = new OldestEventProbe(registryOf(failing), Duration.ofMinutes(10),
                Duration.ofSeconds(5), clock);
        assertEquals(Long.MIN_VALUE, probe.oldestAvailableMicros(TENANT));
        assertEquals(Long.MIN_VALUE, probe.oldestAvailableMicros(TENANT));
        assertEquals(2, failing.searches.get(), "실패는 다음 요청에서 다시 묻는다");
    }

    @Test
    @DisplayName("답은 TTL 동안 기억하고, 지나면 다시 묻는다")
    void cachesForTtl() {
        CountingEngine counting = new CountingEngine(new InMemoryQueryEngine(lines(TENANT, DAY_START, 3, 9)), false);
        MutableClock clock = new MutableClock(Instant.parse("2026-12-10T00:00:00Z"));
        OldestEventProbe probe = new OldestEventProbe(registryOf(counting), Duration.ofMinutes(10),
                Duration.ofSeconds(5), clock);
        long first = probe.oldestAvailableMicros(TENANT);
        assertEquals(micros(DAY_START), first);
        clock.advance(Duration.ofMinutes(9));
        assertEquals(first, probe.oldestAvailableMicros(TENANT));
        assertEquals(1, counting.searches.get(), "10분 안에는 다시 묻지 않는다");
        clock.advance(Duration.ofMinutes(2));
        assertEquals(first, probe.oldestAvailableMicros(TENANT));
        assertEquals(2, counting.searches.get(), "10분이 지나면 다시 묻는다");
    }

    @Test
    @DisplayName("요청 시작이 가장 오래된 데이터보다 앞이면 핸들러가 범위를 잘라 range_clamped: true")
    void handlerClampsWithProbe(@TempDir Path dir) throws Exception {
        QueryExecutor queries = executor(lines(TENANT, DAY_START, 5, 9));
        ExportJobHandler handler = new ExportJobHandler(queries, new DslParser(FIELDS, queries.limits()),
                new ExportStore(dir), ExportLimits.defaults(), new OldestEventProbe(queries));

        JobOutcome clamped = handler.run(context(request(ExportFormat.RAW,
                Instant.parse("2026-11-01T00:00:00Z"), DAY_END)));
        assertTrue(clamped.resultJson().orElseThrow().contains("\"range_clamped\":true"),
                clamped.resultJson().orElseThrow());
        assertTrue(clamped.resultJson().orElseThrow().contains("\"rows\":5"), clamped.resultJson().orElseThrow());

        JobOutcome inside = handler.run(context(request(ExportFormat.RAW, DAY_START, DAY_END)));
        assertTrue(inside.resultJson().orElseThrow().contains("\"range_clamped\":false"),
                inside.resultJson().orElseThrow());
    }

    @Test
    @DisplayName("요청 기간 전체가 보관 기간 밖이면 핸들러가 out-of-retention을 던진다")
    void handlerRejectsWhollyOutside(@TempDir Path dir) {
        QueryExecutor queries = executor(lines(TENANT, DAY_START, 5, 9));
        ExportJobHandler handler = new ExportJobHandler(queries, new DslParser(FIELDS, queries.limits()),
                new ExportStore(dir), ExportLimits.defaults(), new OldestEventProbe(queries));
        assertThrows(ExportJobHandler.ExportOutOfRetentionException.class, () -> handler.run(context(
                request(ExportFormat.RAW, Instant.parse("2026-11-01T00:00:00Z"), DAY_START))));
    }

    @Test
    @DisplayName("보관 기간 조회가 실패하면 핸들러는 자르지 않는다")
    void handlerDoesNotClampWhenUnknown(@TempDir Path dir) throws Exception {
        CountingEngine failing = new CountingEngine(new InMemoryQueryEngine(lines(TENANT, DAY_START, 5, 9)), true);
        QueryExecutor working = executor(lines(TENANT, DAY_START, 5, 9));
        ExportJobHandler handler = new ExportJobHandler(working, new DslParser(FIELDS, working.limits()),
                new ExportStore(dir), ExportLimits.defaults(), new OldestEventProbe(registryOf(failing)));
        JobOutcome outcome = handler.run(context(request(ExportFormat.RAW,
                Instant.parse("2026-11-01T00:00:00Z"), DAY_END)));
        assertFalse(outcome.resultJson().orElseThrow().contains("\"range_clamped\":true"));
    }

    // --- 도우미 ---

    private static ExportSizeEstimator estimator(QueryExecutor queries) {
        return new ExportSizeEstimator(queries, new DslParser(FIELDS, queries.limits()));
    }

    private static QueryExecutor executor(List<MemoryRecord> records) {
        return executor(records, QueryLimits.defaults());
    }

    private static QueryExecutor executor(List<MemoryRecord> records, QueryLimits limits) {
        return new QueryExecutor(new QueryEngineRegistry(List.of(new InMemoryQueryEngine(records))), FIELDS, limits);
    }

    private static QueryExecutor registryOf(QueryEngine engine) {
        return new QueryExecutor(new QueryEngineRegistry(List.of(engine)), FIELDS, QueryLimits.defaults());
    }

    /** {@code count}건, 원본 길이 {@code rawLength}바이트(ASCII), 1초 간격. */
    private static List<MemoryRecord> lines(int tenant, Instant from, int count, int rawLength) {
        List<MemoryRecord> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            out.add(record(tenant, from.plusSeconds(i), "x".repeat(rawLength)));
        }
        return out;
    }

    private static MemoryRecord record(int tenant, Instant at, String raw) {
        return MemoryRecord.builder(tenant, SITE, at).raw(raw.getBytes(StandardCharsets.UTF_8)).build();
    }

    private static ExportRequest request(ExportFormat format, Instant from, Instant to) {
        return new ExportRequest(ExportRequest.Target.SEARCH, format, Optional.empty(), micros(from), micros(to),
                Optional.empty(), false);
    }

    private static long micros(Instant value) {
        return value.getEpochSecond() * 1_000_000L + value.getNano() / 1000;
    }

    private static JobContext context(ExportRequest request) {
        String params = ExportRequestJson.toJson(request);
        return new JobContext() {
            @Override
            public String jobId() {
                return "job-1";
            }

            @Override
            public long tenantId() {
                return TENANT;
            }

            @Override
            public String paramsJson() {
                return params;
            }

            @Override
            public String createdBy() {
                return "tester";
            }

            @Override
            public int attempt() {
                return 1;
            }

            @Override
            public void reportProgress(JobProgress progress) {
            }

            @Override
            public boolean cancelRequested() {
                return false;
            }
        };
    }

    /** 검색 횟수를 센다. {@code fail}이면 검색을 거절한다(엔진이 흔들리는 경우). */
    private static final class CountingEngine implements QueryEngine {

        private final InMemoryQueryEngine delegate;
        private final boolean fail;
        final AtomicInteger searches = new AtomicInteger();

        CountingEngine(InMemoryQueryEngine delegate, boolean fail) {
            this.delegate = delegate;
            this.fail = fail;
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
            return true;
        }

        @Override
        public SearchOutcome search(SearchQuery query, ExecutionContext ctx, RowSink sink) throws QueryException {
            searches.incrementAndGet();
            if (fail) {
                throw new IllegalStateException("엔진이 흔들린다");
            }
            return delegate.search(query, ctx, sink);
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

    /** 질의마다 {@code delayMillis}씩 늦는 엔진. 시간 상한을 넘기는 경우를 만든다. */
    private static final class SlowEngine implements QueryEngine {

        private final InMemoryQueryEngine delegate;
        private final long delayMillis;

        SlowEngine(InMemoryQueryEngine delegate, long delayMillis) {
            this.delegate = delegate;
            this.delayMillis = delayMillis;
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
            return true;
        }

        @Override
        public SearchOutcome search(SearchQuery query, ExecutionContext ctx, RowSink sink) throws QueryException {
            pause();
            return delegate.search(query, ctx, sink);
        }

        @Override
        public AggregationOutcome aggregate(AggregationQuery query, ExecutionContext ctx) throws QueryException {
            return delegate.aggregate(query, ctx);
        }

        @Override
        public CountOutcome count(CountQuery query, ExecutionContext ctx) throws QueryException {
            pause();
            return delegate.count(query, ctx);
        }

        private void pause() {
            try {
                Thread.sleep(delayMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static final class MutableClock extends Clock {

        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration by) {
            now = now.plus(by);
        }

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
