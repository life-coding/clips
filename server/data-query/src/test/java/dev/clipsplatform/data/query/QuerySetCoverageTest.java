package dev.clipsplatform.data.query;

// 완료 기준: Q1~Q12 중 v0 DSL로 표현 가능한 질의를 DSL → IR → InMemory 실행까지 통과시킨다.
// 표현 불가한 질의와 그 이유는 server/data-query/README.md의 표에 적는다.
// 질의 세트의 출처: docs/architecture.md §13.1.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.dsl.DslParseException;
import dev.clipsplatform.data.query.dsl.DslParser;
import dev.clipsplatform.data.query.fields.StaticFieldRegistry;
import dev.clipsplatform.data.query.ir.Aggregation;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.FilterNode;
import dev.clipsplatform.data.query.ir.Interval;
import dev.clipsplatform.data.query.ir.Metric;
import dev.clipsplatform.data.query.ir.MetricOp;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.ir.SortKey;
import dev.clipsplatform.data.query.ir.SortOrder;
import dev.clipsplatform.data.query.ir.TimeField;
import dev.clipsplatform.data.query.ir.TimeRange;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class QuerySetCoverageTest {

    private static final QueryCaller CALLER = new QueryCaller(SampleRecords.TENANT, Set.of(), "q-set");

    private final DslParser parser =
            new DslParser(StaticFieldRegistry.provisional(), QueryLimits.defaults());
    private final QueryExecutor executor = new QueryExecutor(
            new QueryEngineRegistry(List.of(new InMemoryQueryEngine(SampleRecords.all()))),
            StaticFieldRegistry.provisional(), QueryLimits.defaults());

    @Test
    @DisplayName("Q1 최근 로그 목록 — 최근 1시간, 최신순, 페이지 이동")
    void q01() throws QueryException {
        TimeRange hour = range("2026-11-30T23:00:00Z", "2026-12-01T00:00:00Z");
        SearchQuery first = new SearchQuery(Optional.empty(), hour, Optional.empty(),
                List.of(new SortKey("event_time", SortOrder.DESC)), Optional.empty(), Optional.of(2),
                List.of());
        List<Long> page1 = new ArrayList<>();
        SearchExecution execution =
                executor.search(first, CALLER, ExecutionOptions.defaults(), row -> page1.add(row.timeMicros()));
        assertEquals(2, page1.size());
        assertTrue(page1.get(0) > page1.get(1), "최신순이다");

        SearchQuery second = new SearchQuery(Optional.empty(), hour, Optional.empty(),
                List.of(new SortKey("event_time", SortOrder.DESC)),
                execution.outcome().nextCursor(), Optional.of(2), List.of());
        List<Long> page2 = new ArrayList<>();
        executor.search(second, CALLER, ExecutionOptions.defaults(), row -> page2.add(row.timeMicros()));
        assertEquals(1, page2.size(), "같은 테넌트의 세 번째 레코드");
        assertFalse(page1.contains(page2.get(0)), "페이지가 겹치지 않는다");
    }

    @Test
    @DisplayName("Q2 필드 일치 — 24시간, action = deny AND dst_port = 445. 총 건수는 건수 질의로")
    void q02() throws QueryException, DslParseException {
        SearchQuery query = dsl("action = deny AND dst_port = 445", day());
        assertEquals(2, run(query));
        CountExecution count = executor.count(query.toCountQuery(), CALLER, ExecutionOptions.defaults());
        assertEquals(2, count.outcome().count());
    }

    @Test
    @DisplayName("Q3 특정 IP 장기 이력 — 30일, 출발지 또는 목적지")
    void q03() throws QueryException, DslParseException {
        SearchQuery query = dsl("src_ip = 203.0.113.45 OR dst_ip = 203.0.113.45",
                range("2026-11-01T00:00:00Z", "2026-12-01T00:00:00Z"));
        assertEquals(3, run(query));
    }

    @Test
    @DisplayName("Q4 부분 일치 — 7일, URL에 login 포함")
    void q04() throws QueryException, DslParseException {
        SearchQuery query = dsl("url : *login*", range("2026-11-24T00:00:00Z", "2026-12-01T00:00:00Z"));
        assertEquals(2, run(query));
    }

    @Test
    @DisplayName("Q5 복합 조건 — 장비 + 정책 + 국가 + 심각도 + 필드 존재 + 부정")
    void q05() throws QueryException, DslParseException {
        SearchQuery query = dsl("device_id IN (11, 12, 13) AND policy = wan-to-dmz "
                + "AND src_country = CN AND severity >= 4 AND _exists_ : user AND NOT action = allow",
                range("2026-11-28T00:00:00Z", "2026-12-01T00:00:00Z"));
        assertEquals(1, run(query));
    }

    @Test
    @DisplayName("Q6 대량 내보내기 — 투영으로 전송량을 줄인다. 내보내기 포맷은 범위 밖")
    void q06() throws QueryException, DslParseException {
        SearchQuery filtered = dsl("category = traffic", day());
        SearchQuery query = new SearchQuery(Optional.empty(), filtered.timeRange(), filtered.filter(),
                List.of(new SortKey("event_time", SortOrder.ASC)), Optional.empty(),
                Optional.of(100_000), List.of("event_time", "action", "src_ip", "dst_port"));
        List<Integer> fieldCounts = new ArrayList<>();
        executor.search(query, CALLER, ExecutionOptions.defaults(), row -> {
            int count = 0;
            var cursor = row.fields();
            while (cursor.next()) {
                count++;
            }
            fieldCounts.add(count);
            return true;
        });
        assertEquals(3, fieldCounts.size());
        assertTrue(fieldCounts.stream().allMatch(count -> count <= 4), "투영한 필드만 온다");
    }

    @Test
    @DisplayName("Q7 Top-N — 출발지 IP Top 10, 공격명 Top 10")
    void q07() throws QueryException, DslParseException {
        AggregationOutcome byIp = aggregate(Optional.empty(), new Aggregation.TopN("src_ip",
                Optional.of(metric(MetricOp.COUNT, Optional.empty(), "events")),
                Optional.of(SortOrder.DESC), 10));
        // 203.0.113.45와 203.0.113.200이 동률이고, 동률은 차원 오름차순으로 깬다(결정적 순서).
        assertEquals("203.0.113.200", byIp.rows().get(0).get(0));
        assertEquals(2L, byIp.rows().get(0).get(1));

        AggregationOutcome bySignature = aggregate(
                Optional.of(parser.parse("category = threat").orElseThrow()),
                new Aggregation.TopN("signature", Optional.empty(), Optional.of(SortOrder.DESC), 10));
        assertEquals("SQL Injection", bySignature.rows().get(0).get(0));
        assertEquals(2L, bySignature.rows().get(0).get(1));
    }

    @Test
    @DisplayName("Q8 시계열 — 일별 차단 건수와 5분 단위 추이")
    void q08() throws QueryException, DslParseException {
        AggregationOutcome daily = aggregate(
                Optional.of(parser.parse("action = deny").orElseThrow()),
                new Aggregation.TimeSeries(Interval.parse("1d"),
                        List.of(metric(MetricOp.COUNT, Optional.empty(), "denied")), List.of(),
                        Optional.empty()),
                range("2026-11-01T00:00:00Z", "2026-12-01T00:00:00Z"));
        assertEquals(List.of("bucket_start", "denied"),
                daily.columns().stream().map(column -> column.name()).toList());
        assertTrue(daily.rows().size() >= 2, "11-05와 11-30에 차단이 있다");

        AggregationOutcome fiveMinutes = aggregate(Optional.empty(),
                new Aggregation.TimeSeries(Interval.parse("5m"),
                        List.of(metric(MetricOp.COUNT, Optional.empty(), "events"),
                                metric(MetricOp.SUM, Optional.of("bytes"), "bytes_total")),
                        List.of("device_id"), Optional.of(5)));
        assertEquals(List.of("bucket_start", "device_id", "events", "bytes_total"),
                fiveMinutes.columns().stream().map(column -> column.name()).toList());
    }

    @Test
    @DisplayName("Q9 다차원 통계 — 국가 × 공격 유형 × 장비")
    void q09() throws QueryException, DslParseException {
        AggregationOutcome outcome = aggregate(
                Optional.of(parser.parse("category = threat").orElseThrow()),
                new Aggregation.GroupBy(List.of("src_country", "signature", "device_id"),
                        List.of(metric(MetricOp.COUNT, Optional.empty(), "events"),
                                new Metric(MetricOp.DISTINCT_COUNT, Optional.of("src_ip"),
                                        Optional.of("unique_src"), Optional.of(Boolean.TRUE))),
                        List.of(), 100),
                range("2026-11-24T00:00:00Z", "2026-12-01T00:00:00Z"));
        assertEquals(List.of("src_country", "signature", "device_id", "events", "unique_src"),
                outcome.columns().stream().map(column -> column.name()).toList());
        assertEquals(List.of("CN", "SQL Injection", 11L, 2L, 1L), outcome.rows().get(0));
    }

    @Test
    @DisplayName("Q10 고유값 개수 — 1일 고유 출발지 IP 수")
    void q10() throws QueryException {
        AggregationOutcome outcome = aggregate(Optional.empty(),
                new Aggregation.DistinctCount("src_ip", Optional.of(Boolean.TRUE)));
        assertEquals("distinct_src_ip", outcome.columns().get(0).name());
        assertEquals(3L, outcome.rows().get(0).get(0));
    }

    @Test
    @DisplayName("Q11 대시보드 위젯 질의 — 동시 부하 자체는 bench(I)의 몫이다")
    void q11() throws QueryException {
        AggregationOutcome outcome = aggregate(Optional.empty(),
                new Aggregation.GroupBy(List.of("category", "action"),
                        List.of(metric(MetricOp.COUNT, Optional.empty(), "events")), List.of(), 50),
                new TimeRange(TimeField.RECV_TIME, Instant.parse("2026-11-30T22:00:00Z"),
                        Instant.parse("2026-12-01T00:00:00Z")));
        assertEquals(List.of("category", "action", "events"),
                outcome.columns().stream().map(column -> column.name()).toList());
        assertFalse(outcome.rows().isEmpty());
    }

    @Test
    @DisplayName("Q12 세션 추적 — session_id로 모아 시간순으로 본다 (결합은 하지 않는다)")
    void q12() throws QueryException, DslParseException {
        SearchQuery filtered = dsl("session_id = 0f3a9c21-7b64-4e88-9a0d-5c1e2f7b8a44",
                range("2026-11-30T12:00:00Z", "2026-12-01T00:00:00Z"));
        SearchQuery query = new SearchQuery(Optional.empty(), filtered.timeRange(), filtered.filter(),
                List.of(new SortKey("event_time", SortOrder.ASC)), Optional.empty(), Optional.of(500),
                List.of());
        List<Long> times = new ArrayList<>();
        executor.search(query, CALLER, ExecutionOptions.defaults(), row -> times.add(row.timeMicros()));
        assertEquals(2, times.size(), "다른 테넌트의 같은 session_id는 섞이지 않는다");
        assertTrue(times.get(0) < times.get(1), "시간순이다");
    }

    private static Metric metric(MetricOp op, Optional<String> field, String alias) {
        return new Metric(op, field, Optional.of(alias), Optional.empty());
    }

    private AggregationOutcome aggregate(Optional<FilterNode> filter, Aggregation aggregation)
            throws QueryException {
        return aggregate(filter, aggregation, day());
    }

    private AggregationOutcome aggregate(Optional<FilterNode> filter, Aggregation aggregation,
            TimeRange range) throws QueryException {
        return executor.aggregate(new AggregationQuery(Optional.empty(), range, filter, aggregation),
                CALLER, ExecutionOptions.defaults()).outcome();
    }

    private long run(SearchQuery query) throws QueryException {
        return executor.search(query, CALLER, ExecutionOptions.defaults(), row -> true)
                .outcome().returnedRows();
    }

    private SearchQuery dsl(String dsl, TimeRange range) throws DslParseException {
        return new SearchQuery(Optional.empty(), range, parser.parse(dsl), List.of(), Optional.empty(),
                Optional.of(100), List.of());
    }

    private static TimeRange day() {
        return range("2026-11-30T00:00:00Z", "2026-12-01T00:00:00Z");
    }

    private static TimeRange range(String from, String to) {
        return new TimeRange(TimeField.EVENT_TIME, Instant.parse(from), Instant.parse(to));
    }
}
