package dev.clipsplatform.data.query.export;

// 내보내기 핸들러가 질의 결과를 끝까지 파일로 옮기는지 못 박는다 (H28).
// 고치기 전 핸들러는 IR limit을 생략해 기본 페이지 100건만 쓰고 succeeded·truncated:false로 끝났다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.AggregationOutcome;
import dev.clipsplatform.data.query.Capabilities;
import dev.clipsplatform.data.query.CountOutcome;
import dev.clipsplatform.data.query.ExecutionContext;
import dev.clipsplatform.data.query.QueryEngine;
import dev.clipsplatform.data.query.QueryEngineRegistry;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.QueryExecutor;
import dev.clipsplatform.data.query.QueryLimits;
import dev.clipsplatform.data.query.RowSink;
import dev.clipsplatform.data.query.SearchOutcome;
import dev.clipsplatform.data.query.dsl.DslParser;
import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.CountQuery;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import dev.clipsplatform.data.query.memory.MemoryRecord;
import dev.clipsplatform.platform.job.JobContext;
import dev.clipsplatform.platform.job.JobOutcome;
import dev.clipsplatform.platform.job.JobProgress;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ExportJobHandlerTest {

    private static final String JOB_ID = "job-h28";
    private static final int TENANT = 0;
    private static final Instant FROM = Instant.parse("2026-12-11T09:00:00Z");
    private static final Instant TO = Instant.parse("2026-12-11T10:00:00Z");

    /** IR 기본 페이지(100)의 25배. 고치기 전 코드는 이 중 100건만 썼다. */
    private static final int MANY = 2500;

    /** 시각이 같은 행 수. 페이지 경계가 같은 시각 한가운데 떨어지게 해 커서의 동률 처리를 본다. */
    private static final int ROWS_PER_SECOND = 3;

    @Test
    @DisplayName("기본 페이지(100)보다 많은 행이 전부 나가고 truncated가 false다 (H28 회귀)")
    void exportsEveryRowPastTheDefaultPage(@TempDir Path dir) throws Exception {
        Fixture fixture = new Fixture(dir, QueryLimits.defaults(), ExportLimits.defaults(), records(MANY));

        JobOutcome outcome = fixture.run();

        assertFalse(outcome.partial());
        String result = outcome.resultJson().orElseThrow();
        assertTrue(result.contains("\"rows\":" + MANY), result);
        assertTrue(result.contains("\"truncated\":false"), result);
        assertEquals(MANY, fixture.lines().size());
    }

    @Test
    @DisplayName("페이지 경계를 여러 번 넘어도 빠지거나 겹치는 행이 없고, 시각 오름차순이다")
    void pagesHaveNoGapsOrOverlaps(@TempDir Path dir) throws Exception {
        // 행 수 상한 1000 → 페이지 1000건. 2500건이면 세 페이지이고 경계(1000, 2000)가 같은 시각 묶음 한가운데다.
        Fixture fixture = new Fixture(dir, limitsWithMaxRows(1000), ExportLimits.defaults(), records(MANY));

        JobOutcome outcome = fixture.run();

        assertFalse(outcome.partial());
        List<String> lines = fixture.lines();
        assertEquals(MANY, lines.size(), "겹친 행이 있으면 많고, 빠진 행이 있으면 적다");
        Set<Integer> ids = new HashSet<>();
        int previous = -1;
        for (String line : lines) {
            int id = idOf(line);
            assertTrue(ids.add(id), "겹친 행: " + line);
            // id/ROWS_PER_SECOND가 그 행의 초다. 오름차순이어야 resume_from("그 시각부터 다시")이 뜻이 맞는다.
            assertTrue(id / ROWS_PER_SECOND >= previous / ROWS_PER_SECOND || previous < 0, "시각이 거꾸로다: " + line);
            previous = id;
        }
        for (int i = 0; i < MANY; i++) {
            assertTrue(ids.contains(i), "빠진 행: " + i);
        }
        assertEquals(3, fixture.engine.searches.get(), "페이지 1000건 × 3");
    }

    @Test
    @DisplayName("바이트 상한에 닿으면 partially_succeeded이고, resume_from부터 다시 요청하면 남은 행이 다 들어온다")
    void byteCapIsPartialWithResumePoint(@TempDir Path dir) throws Exception {
        // "row-00000\n"이 10바이트다. 상한 5005면 500줄까지 들어가고 501번째에서 끊긴다 — 여러 페이지에 걸친다.
        ExportLimits tight = new ExportLimits(5005, ExportLimits.DEFAULT_KEEP, ExportLimits.DEFAULT_MAX_CONCURRENT);
        Fixture fixture = new Fixture(dir, limitsWithMaxRows(200), tight, records(MANY));

        JobOutcome outcome = fixture.run();

        assertTrue(outcome.partial());
        String result = outcome.resultJson().orElseThrow();
        assertTrue(result.contains("\"truncated\":true"), result);
        assertTrue(result.contains("\"rows\":500"), result);
        List<String> lines = fixture.lines();
        assertEquals(500, lines.size());
        Instant resume = resumeFrom(result);
        // 오름차순이므로 쓴 행은 모두 resume 이하이고, 안 쓴 행은 모두 resume 이상이다 → 그 시각부터 다시 요청하면 빠지는 것이 없다.
        Set<Integer> written = new HashSet<>();
        for (String line : lines) {
            written.add(idOf(line));
            assertFalse(timeOf(idOf(line)).isAfter(resume), "resume 뒤의 행을 이미 썼다: " + line);
        }
        for (int i = 0; i < MANY; i++) {
            if (!written.contains(i)) {
                assertFalse(timeOf(i).isBefore(resume), "resume 앞의 행을 빠뜨렸다: " + i);
            }
        }
    }

    @Test
    @DisplayName("엔진이 커서 없이 truncated면 조용히 성공하지 않는다 — partially_succeeded + 마지막으로 쓴 시각")
    void engineTruncationWithoutCursorIsNotSilent(@TempDir Path dir) throws Exception {
        Fixture fixture = new Fixture(dir, QueryLimits.defaults(), ExportLimits.defaults(), records(MANY));
        fixture.engine.capRowsWithoutCursor = 700;

        JobOutcome outcome = fixture.run();

        assertTrue(outcome.partial(), "엔진이 끊었는데 성공으로 끝났다");
        String result = outcome.resultJson().orElseThrow();
        assertTrue(result.contains("\"truncated\":true"), result);
        assertTrue(result.contains("\"rows\":700"), result);
        assertEquals(timeOf(699), resumeFrom(result));
    }

    @Test
    @DisplayName("엔진이 커서 없이 truncated인데 쓴 행이 없으면 이어받을 자리가 없으므로 실패다")
    void engineTruncationWithNothingWrittenFails(@TempDir Path dir) throws Exception {
        Fixture fixture = new Fixture(dir, QueryLimits.defaults(), ExportLimits.defaults(), records(MANY));
        fixture.engine.capRowsWithoutCursor = 0;

        assertThrows(IllegalStateException.class, fixture::run);
    }

    @Test
    @DisplayName("페이지 사이에서 취소를 보고 멈춘다. 반쪽 파일을 남기지 않는다")
    void cancelBetweenPages(@TempDir Path dir) throws Exception {
        // 페이지 1000건은 행 안 취소 확인 간격(2000행)보다 작다 → 페이지 사이 확인이 없으면 끝까지 돈다.
        Fixture fixture = new Fixture(dir, limitsWithMaxRows(1000), ExportLimits.defaults(), records(MANY));
        fixture.cancel = () -> fixture.engine.searches.get() >= 1;

        JobOutcome outcome = fixture.run();

        assertEquals(1, fixture.engine.searches.get(), "취소 뒤 다음 페이지를 요청했다");
        assertTrue(outcome.resultJson().isEmpty());
        assertTrue(fixture.store.find(JOB_ID, ExportFormat.RAW).isEmpty(), "취소했는데 파일이 남았다");
    }

    @Test
    @DisplayName("페이지 크기는 행 수 상한·IR 상한·질의당 바이트 상한 안이다")
    void pageSizeStaysWithinLimits() {
        assertEquals(1000, ExportJobHandler.pageSize(limitsWithMaxRows(1000)));
        int page = ExportJobHandler.pageSize(QueryLimits.defaults());
        assertTrue(page > dev.clipsplatform.data.query.ir.IrSchema.DEFAULT_LIMIT, "기본 페이지보다 커야 왕복이 준다");
        assertTrue((long) page * ExportJobHandler.ROW_BYTES_BUDGET <= QueryLimits.DEFAULT_MAX_BYTES,
                "한 페이지가 질의당 바이트 상한을 넘을 수 있다: " + page);
    }

    // ---- 도우미 ----

    private static QueryLimits limitsWithMaxRows(long maxRows) {
        QueryLimits d = QueryLimits.defaults();
        return new QueryLimits(maxRows, d.maxScannedRows(), d.maxBytes(), d.timeout(), d.maxFilterDepth(),
                d.maxFilterNodes(), d.maxDslLength());
    }

    private static List<MemoryRecord> records(int count) {
        List<MemoryRecord> records = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            records.add(MemoryRecord.builder(TENANT, 1, timeOf(i))
                    .string("category", "traffic")
                    .raw(String.format("row-%05d", i).getBytes(StandardCharsets.UTF_8))
                    .build());
        }
        return records;
    }

    private static Instant timeOf(int id) {
        return FROM.plusSeconds(id / ROWS_PER_SECOND);
    }

    private static int idOf(String line) {
        return Integer.parseInt(line.substring("row-".length()));
    }

    private static Instant resumeFrom(String resultJson) {
        String key = "\"resume_from\":\"";
        int start = resultJson.indexOf(key);
        assertTrue(start >= 0, "resume_from이 없다: " + resultJson);
        start += key.length();
        return Instant.parse(resultJson.substring(start, resultJson.indexOf('"', start)));
    }

    private static long micros(Instant at) {
        return at.getEpochSecond() * 1_000_000L + at.getNano() / 1000;
    }

    /** 핸들러 하나와 그 주변(엔진, 저장소, 작업 맥락). */
    private static final class Fixture {

        final CountingEngine engine;
        final ExportStore store;
        final ExportJobHandler handler;
        BooleanSupplier cancel = () -> false;

        Fixture(Path dir, QueryLimits queryLimits, ExportLimits exportLimits, List<MemoryRecord> records) {
            this.engine = new CountingEngine(new InMemoryQueryEngine(records));
            this.store = new ExportStore(dir);
            QueryExecutor executor = new QueryExecutor(new QueryEngineRegistry(List.of(engine)),
                    SchemaFieldRegistry.load(), queryLimits);
            this.handler = new ExportJobHandler(executor, new DslParser(SchemaFieldRegistry.load(), queryLimits),
                    store, exportLimits, tenant -> Long.MIN_VALUE);
        }

        JobOutcome run() throws Exception {
            ExportRequest request = new ExportRequest(ExportRequest.Target.SEARCH, ExportFormat.RAW,
                    Optional.empty(), micros(FROM), micros(TO), Optional.empty(), false);
            return handler.run(new Context(ExportRequestJson.toJson(request), cancel));
        }

        List<String> lines() throws IOException {
            return Files.readAllLines(store.fileOf(JOB_ID, ExportFormat.RAW), StandardCharsets.UTF_8);
        }
    }

    /**
     * 기준 구현을 감싸 검색 횟수를 센다. {@link #capRowsWithoutCursor}를 주면 그만큼만 넘기고 커서 없이
     * {@code truncated}로 답한다 — 스캔 상한에 걸린 엔진이 그렇게 답한다.
     */
    private static final class CountingEngine implements QueryEngine {

        final QueryEngine delegate;
        final AtomicInteger searches = new AtomicInteger();
        int capRowsWithoutCursor = -1;

        CountingEngine(QueryEngine delegate) {
            this.delegate = delegate;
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
            searches.incrementAndGet();
            if (capRowsWithoutCursor < 0) {
                return delegate.search(query, ctx, sink);
            }
            AtomicInteger passed = new AtomicInteger();
            SearchOutcome inner = delegate.search(query, ctx,
                    row -> passed.getAndIncrement() < capRowsWithoutCursor && sink.accept(row));
            return new SearchOutcome(inner.tookMillis(), inner.scannedRows(), Math.min(inner.returnedRows(),
                    capRowsWithoutCursor), true, Optional.empty(), inner.warnings());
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

    private record Context(String paramsJson, BooleanSupplier cancel) implements JobContext {

        @Override
        public String jobId() {
            return JOB_ID;
        }

        @Override
        public long tenantId() {
            return TENANT;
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
            // 진행률은 이 테스트의 관심이 아니다.
        }

        @Override
        public boolean cancelRequested() {
            return cancel.getAsBoolean();
        }
    }
}
