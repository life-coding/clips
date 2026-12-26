package dev.clipsplatform.data.query.memory;

// 기준 구현이 spec/ir/README.md §3(의미 규칙)과
// spec/interfaces/query-engine.md §3(강제 사항)·§4(스트리밍)를 지키는지 본다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.AggregationOutcome;
import dev.clipsplatform.data.query.ColumnRole;
import dev.clipsplatform.data.query.CountOutcome;
import dev.clipsplatform.data.query.ExecutionContext;
import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.QueryLimits;
import dev.clipsplatform.data.query.ResultRow;
import dev.clipsplatform.data.query.SampleRecords;
import dev.clipsplatform.data.query.SearchOutcome;
import dev.clipsplatform.data.query.ir.Aggregation;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.CompareOp;
import dev.clipsplatform.data.query.ir.CountQuery;
import dev.clipsplatform.data.query.ir.FilterNode;
import dev.clipsplatform.data.query.ir.Interval;
import dev.clipsplatform.data.query.ir.IpAddress;
import dev.clipsplatform.data.query.ir.Literal;
import dev.clipsplatform.data.query.ir.MatchOp;
import dev.clipsplatform.data.query.ir.Metric;
import dev.clipsplatform.data.query.ir.MetricOp;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.ir.SortKey;
import dev.clipsplatform.data.query.ir.SortOrder;
import dev.clipsplatform.data.query.ir.TimeField;
import dev.clipsplatform.data.query.ir.TimeRange;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class InMemoryQueryEngineTest {

    private static final Instant DAY_START = Instant.parse("2026-11-30T00:00:00Z");
    private static final Instant DAY_END = Instant.parse("2026-12-01T00:00:00Z");
    private static final String REQUEST_ID = "test-request-id";

    private final InMemoryQueryEngine engine = new InMemoryQueryEngine(SampleRecords.all());

    @Test
    @DisplayName("다른 테넌트의 레코드는 어떤 질의에도 나오지 않는다 (ADR-0002)")
    void tenantIsolation() throws QueryException {
        List<Map<String, Object>> mine =
                collect(query(dayRange(), Optional.empty()), context(SampleRecords.TENANT));
        for (Map<String, Object> row : mine) {
            assertFalse("intruder".equals(row.get("user")), "다른 테넌트의 레코드가 섞였다: " + row);
        }
        List<Map<String, Object>> theirs =
                collect(query(dayRange(), Optional.empty()), context(SampleRecords.OTHER_TENANT));
        assertEquals(1, theirs.size());
        assertEquals("intruder", theirs.get(0).get("user"));
    }

    @Test
    @DisplayName("siteIds가 있으면 그 사이트로 좁힌다 (§3.2)")
    void siteFilter() throws QueryException {
        ExecutionContext onlyBranch = new ExecutionContext(SampleRecords.TENANT,
                Set.of(SampleRecords.SITE_BRANCH), 100, 1_000, 0, Duration.ofSeconds(5), REQUEST_ID);
        List<Map<String, Object>> rows = collect(query(dayRange(), Optional.empty()), onlyBranch);
        assertEquals(1, rows.size(), "지점 사이트의 11-30 레코드는 하나다");
    }

    @Test
    @DisplayName("시간 범위는 반열린 구간이다 (§3.4)")
    void halfOpenTimeRange() throws QueryException {
        Instant exact = Instant.parse("2026-11-30T23:10:00Z");
        long includedFrom = search(query(new TimeRange(TimeField.EVENT_TIME, exact, DAY_END),
                Optional.empty()), context(SampleRecords.TENANT)).returnedRows();
        long excludedTo = search(query(new TimeRange(TimeField.EVENT_TIME, DAY_START, exact),
                Optional.empty()), context(SampleRecords.TENANT)).returnedRows();
        assertEquals(3, includedFrom, "from은 포함한다");
        assertEquals(2, excludedTo, "to는 제외한다");
    }

    @Test
    @DisplayName("recv_time 축으로도 질의할 수 있다")
    void recvTimeAxis() throws QueryException {
        TimeRange range = new TimeRange(TimeField.RECV_TIME,
                Instant.parse("2026-11-30T22:00:00Z"), DAY_END);
        assertTrue(search(query(range, Optional.empty()), context(SampleRecords.TENANT))
                .returnedRows() > 0);
    }

    @Test
    @DisplayName("값이 없는 필드에 대한 비교는 모두 거짓이다 (§3.1)")
    void missingFieldComparisonsAreFalse() throws QueryException {
        FilterNode ne = new FilterNode.Compare(CompareOp.NE, "user", Literal.ofString("alice"));
        List<Map<String, Object>> neRows =
                collect(query(dayRange(), Optional.of(ne)), context(SampleRecords.TENANT));
        assertEquals(0, neRows.size(), "user가 없는 레코드는 ne로 잡히지 않는다");

        FilterNode notEq = new FilterNode.Not(
                new FilterNode.Compare(CompareOp.EQ, "user", Literal.ofString("alice")));
        List<Map<String, Object>> notRows =
                collect(query(dayRange(), Optional.of(notEq)), context(SampleRecords.TENANT));
        assertEquals(3, notRows.size(), "not + eq는 '없거나 다르다'다: user가 없는 레코드도 들어온다 (§3.2)");
    }

    @Test
    @DisplayName("exists는 필드가 담겼는지를 본다 (§3.3)")
    void existsChecksPresence() throws QueryException {
        SearchOutcome outcome = search(query(dayRange(), Optional.of(new FilterNode.Exists("user"))),
                context(SampleRecords.TENANT));
        assertEquals(2, outcome.returnedRows());
    }

    @Test
    @DisplayName("부분 일치는 기본이 대소문자 구분 없음이고 와일드카드를 해석하지 않는다 (§3.5, §3.6)")
    void matchSemantics() throws QueryException {
        TimeRange week = new TimeRange(TimeField.EVENT_TIME,
                Instant.parse("2026-11-24T00:00:00Z"), DAY_END);
        FilterNode insensitive = new FilterNode.Match(MatchOp.CONTAINS, "url", "login", false);
        assertEquals(2, search(query(week, Optional.of(insensitive)), context(SampleRecords.TENANT))
                .returnedRows(), "Login과 login을 모두 찾는다");
        FilterNode sensitive = new FilterNode.Match(MatchOp.CONTAINS, "url", "login", true);
        assertEquals(1, search(query(week, Optional.of(sensitive)), context(SampleRecords.TENANT))
                .returnedRows());
        FilterNode literalStar = new FilterNode.Match(MatchOp.CONTAINS, "url", "*login*", false);
        assertEquals(0, search(query(week, Optional.of(literalStar)), context(SampleRecords.TENANT))
                .returnedRows(), "값을 그대로 찾는다");
    }

    @Test
    @DisplayName("부분 일치를 쓰면 전체 스캔으로 풀었다고 알린다 (§5.2)")
    void matchWarns() throws QueryException {
        SearchOutcome outcome = search(query(dayRange(),
                Optional.of(new FilterNode.Match(MatchOp.CONTAINS, "url", "login", false))),
                context(SampleRecords.TENANT));
        assertEquals(List.of("부분 일치를 전체 스캔으로 풀었다"), outcome.warnings());
    }

    @Test
    @DisplayName("ip eq는 주소 완전 일치다. IPv4와 IPv6는 서로 같지 않다 (§3.7)")
    void ipEquality() throws QueryException {
        FilterNode v4 = new FilterNode.Compare(CompareOp.EQ, "src_ip",
                Literal.ofIp(IpAddress.parse("203.0.113.45")));
        assertEquals(2, search(query(dayRange(), Optional.of(v4)), context(SampleRecords.TENANT))
                .returnedRows());
        FilterNode mapped = new FilterNode.Compare(CompareOp.EQ, "src_ip",
                Literal.ofIp(IpAddress.parse("::ffff:203.0.113.45")));
        assertEquals(0, search(query(dayRange(), Optional.of(mapped)), context(SampleRecords.TENANT))
                .returnedRows(), "IPv4-mapped IPv6를 같다고 보지 않는다");
    }

    @Test
    @DisplayName("정렬을 생략하면 event_time 내림차순이다 (§3.9)")
    void defaultSortIsNewestFirst() throws QueryException {
        List<Map<String, Object>> rows =
                collect(query(dayRange(), Optional.empty()), context(SampleRecords.TENANT));
        List<Object> times = rows.stream().map(row -> row.get("event_time")).toList();
        List<Object> sorted = new ArrayList<>(times);
        sorted.sort((left, right) -> ((Long) right).compareTo((Long) left));
        assertEquals(sorted, times);
    }

    @Test
    @DisplayName("maxRows를 넘겨 돌려주지 않고 truncated로 알린다 (§3.4)")
    void maxRowsEnforced() throws QueryException {
        ExecutionContext tight = new ExecutionContext(SampleRecords.TENANT, Set.of(), 2, 1_000, 0,
                Duration.ofSeconds(5), REQUEST_ID);
        SearchOutcome outcome = search(query(dayRange(), Optional.empty()), tight);
        assertEquals(2, outcome.returnedRows());
        assertTrue(outcome.truncated(), "실행 계층의 상한에 걸려 잘렸다");
        assertTrue(outcome.nextCursor().isPresent(), "더 있으면 커서를 준다");
    }

    @Test
    @DisplayName("sink가 false를 돌려주면 즉시 멈추고 truncated가 된다 (§4.2)")
    void sinkCanStop() throws QueryException {
        List<Long> seen = new ArrayList<>();
        SearchOutcome outcome = engine.search(query(dayRange(), Optional.empty()),
                context(SampleRecords.TENANT), row -> {
                    seen.add(row.timeMicros());
                    return false;
                });
        assertEquals(1, seen.size());
        assertTrue(outcome.truncated());
    }

    @Test
    @DisplayName("maxScannedRows를 넘으면 거절한다. 부분 결과를 성공으로 돌려주지 않는다 (§3.5)")
    void maxScannedRowsRejects() {
        ExecutionContext tight = new ExecutionContext(SampleRecords.TENANT, Set.of(), 100, 2, 0,
                Duration.ofSeconds(5), REQUEST_ID);
        QueryException e = assertThrows(QueryException.class,
                () -> search(query(dayRange(), Optional.empty()), tight));
        assertEquals(ProblemTypes.LIMIT_EXCEEDED, e.problemType());
    }

    @Test
    @DisplayName("커서로 이어 읽으면 겹치거나 빠지는 행이 없다 (§4.6)")
    void cursorPaging() throws QueryException {
        ExecutionContext pageContext = new ExecutionContext(SampleRecords.TENANT, Set.of(), 2, 1_000, 0,
                Duration.ofSeconds(5), REQUEST_ID);
        List<Object> paged = new ArrayList<>();
        Optional<String> cursor = Optional.empty();
        for (int page = 0; page < 10; page++) {
            SearchQuery query = new SearchQuery(Optional.empty(), dayRange(), Optional.empty(),
                    List.of(), cursor, Optional.of(2), List.of());
            List<Map<String, Object>> rows = new ArrayList<>();
            SearchOutcome outcome = engine.search(query, pageContext, row -> rows.add(fields(row)));
            rows.forEach(row -> paged.add(row.get("event_time")));
            cursor = outcome.nextCursor();
            if (cursor.isEmpty()) {
                break;
            }
        }
        List<Object> all = collect(query(dayRange(), Optional.empty()), context(SampleRecords.TENANT))
                .stream().map(row -> row.get("event_time")).toList();
        assertEquals(all, paged);
    }

    @Test
    @DisplayName("다른 질의의 커서를 거절한다 (§4.7)")
    void cursorFingerprintChecked() throws QueryException {
        ExecutionContext pageContext = new ExecutionContext(SampleRecords.TENANT, Set.of(), 1, 1_000, 0,
                Duration.ofSeconds(5), REQUEST_ID);
        SearchQuery first = new SearchQuery(Optional.empty(), dayRange(), Optional.empty(), List.of(),
                Optional.empty(), Optional.of(1), List.of());
        String cursor = engine.search(first, pageContext, row -> true).nextCursor().orElseThrow();

        SearchQuery changed = new SearchQuery(Optional.empty(), dayRange(),
                Optional.of(new FilterNode.Exists("user")), List.of(), Optional.of(cursor),
                Optional.of(1), List.of());
        QueryException e = assertThrows(QueryException.class,
                () -> engine.search(changed, pageContext, row -> true));
        assertEquals(ProblemTypes.INVALID_CURSOR, e.problemType());
    }

    @Test
    @DisplayName("손상된 커서를 거절한다")
    void brokenCursorRejected() {
        SearchQuery query = new SearchQuery(Optional.empty(), dayRange(), Optional.empty(), List.of(),
                Optional.of("not-a-cursor!!"), Optional.of(1), List.of());
        QueryException e = assertThrows(QueryException.class,
                () -> engine.search(query, context(SampleRecords.TENANT), row -> true));
        assertEquals(ProblemTypes.INVALID_CURSOR, e.problemType());
    }

    @Test
    @DisplayName("투영을 주면 그 필드와 시간 축만 돌려준다")
    void projection() throws QueryException {
        SearchQuery query = new SearchQuery(Optional.empty(), dayRange(), Optional.empty(), List.of(),
                Optional.empty(), Optional.of(1), List.of("action"));
        List<Map<String, Object>> rows = new ArrayList<>();
        engine.search(query, context(SampleRecords.TENANT), row -> rows.add(fields(row)));
        assertEquals(Set.of("action", "event_time"), rows.get(0).keySet());
    }

    @Test
    @DisplayName("원본 바이트를 보관한 레코드는 raw를 돌려준다")
    void rawPassedThrough() throws QueryException {
        SearchQuery query = new SearchQuery(Optional.empty(), dayRange(),
                Optional.of(new FilterNode.Compare(CompareOp.EQ, "dst_port", Literal.ofInt64(445))),
                List.of(new SortKey("event_time", SortOrder.ASC)), Optional.empty(), Optional.of(10),
                List.of());
        List<Boolean> hasRaw = new ArrayList<>();
        engine.search(query, context(SampleRecords.TENANT), row -> hasRaw.add(row.raw().isPresent()));
        assertTrue(hasRaw.contains(true));
    }

    @Test
    @DisplayName("건수는 세는 값이므로 근사가 아니다")
    void countIsExact() throws QueryException {
        CountOutcome outcome = engine.count(new CountQuery(Optional.empty(), dayRange(),
                Optional.of(new FilterNode.Compare(CompareOp.EQ, "action", Literal.ofString("deny")))),
                context(SampleRecords.TENANT));
        assertEquals(4, outcome.count());
        assertFalse(outcome.approximate());
    }

    @Test
    @DisplayName("카테고리를 고르지 않은 질의는 metrics(카운터 레코드)를 세지 않고, category = metrics면 센다 (A11)")
    void categoryLessQueriesSkipMetrics() throws QueryException {
        List<MemoryRecord> records = new java.util.ArrayList<>(SampleRecords.all());
        records.add(MemoryRecord.builder(SampleRecords.TENANT, 1, DAY_START.plusSeconds(60))
                .string("category", "metrics").int64("bytes", 100).build());
        InMemoryQueryEngine withMetrics = new InMemoryQueryEngine(records);
        long events = engine.count(new CountQuery(Optional.empty(), dayRange(), Optional.empty()),
                context(SampleRecords.TENANT)).count();
        assertEquals(events, withMetrics.count(new CountQuery(Optional.empty(), dayRange(), Optional.empty()),
                context(SampleRecords.TENANT)).count());
        assertEquals(1, withMetrics.count(new CountQuery(Optional.empty(), dayRange(),
                Optional.of(new FilterNode.Compare(CompareOp.EQ, "category", Literal.ofString("metrics")))),
                context(SampleRecords.TENANT)).count());
    }

    @Test
    @DisplayName("count 집계는 1행 1열이고 컬럼 이름이 count다 (spec/ir/README.md §5)")
    void countAggregation() throws QueryException {
        AggregationOutcome outcome = aggregate(new Aggregation.Count());
        assertEquals(1, outcome.columns().size());
        assertEquals("count", outcome.columns().get(0).name());
        assertEquals(ColumnRole.METRIC, outcome.columns().get(0).role());
        assertEquals(1, outcome.rows().size());
    }

    @Test
    @DisplayName("distinct_count의 컬럼 이름은 distinct_<field>다")
    void distinctCountAggregation() throws QueryException {
        AggregationOutcome outcome = aggregate(
                new Aggregation.DistinctCount("src_ip", Optional.of(Boolean.TRUE)));
        assertEquals("distinct_src_ip", outcome.columns().get(0).name());
        assertEquals(3L, outcome.rows().get(0).get(0), "11-30의 고유 출발지 IP 수");
        assertFalse(outcome.columns().get(0).approximate(), "기준 구현은 정확히 센다");
    }

    @Test
    @DisplayName("Top-N은 차원과 지표 두 컬럼이고 지표 기준으로 정렬된다")
    void topNAggregation() throws QueryException {
        AggregationOutcome outcome = aggregate(new Aggregation.TopN("src_ip",
                Optional.of(new Metric(MetricOp.COUNT, Optional.empty(), Optional.of("events"),
                        Optional.empty())),
                Optional.of(SortOrder.DESC), 3));
        assertEquals(List.of("src_ip", "events"),
                outcome.columns().stream().map(column -> column.name()).toList());
        // 203.0.113.45와 203.0.113.200이 2건으로 동률이다. 동률은 차원 오름차순으로 깬다.
        // 순서를 결정적으로 두는 이유: 두 저장소의 결과를 비교하려면 같은 순서가 나와야 한다.
        assertEquals("203.0.113.200", outcome.rows().get(0).get(0));
        assertEquals(2L, outcome.rows().get(0).get(1));
    }

    @Test
    @DisplayName("시계열 버킷은 UTC 기준으로 내림하고 빈 버킷은 돌려주지 않는다 (§3.8)")
    void timeSeriesAggregation() throws QueryException {
        AggregationOutcome outcome = aggregate(new Aggregation.TimeSeries(Interval.parse("1h"),
                List.of(new Metric(MetricOp.COUNT, Optional.empty(), Optional.of("events"),
                        Optional.empty())),
                List.of(), Optional.empty()));
        assertEquals(List.of("bucket_start", "events"),
                outcome.columns().stream().map(column -> column.name()).toList());
        assertEquals(ColumnRole.BUCKET, outcome.columns().get(0).role());
        assertEquals(2, outcome.rows().size(), "11-30에 레코드가 있는 시간대는 22시와 23시뿐이다");
        assertEquals("2026-11-30T22:00:00Z", outcome.rows().get(0).get(0));
        assertEquals("2026-11-30T23:00:00Z", outcome.rows().get(1).get(0));
    }

    @Test
    @DisplayName("FX12: time_zone이 있으면 1일 버킷이 그 시간대 자정에서 시작한다(Asia/Seoul → 15:00Z), 없으면 UTC 날 그대로")
    void timeSeriesLocalDays() throws QueryException {
        // 11-30 22시·23시(UTC) 레코드는 서울로 12-01 07·08시다 — 서울 날 버킷 하나(11-30T15:00Z).
        AggregationOutcome local = aggregate(new Aggregation.TimeSeries(Interval.parse("1d"), List.of(Metric.count()),
                List.of(), Optional.empty(), Optional.of(java.time.ZoneId.of("Asia/Seoul"))));
        assertEquals(1, local.rows().size(), local.rows().toString());
        assertEquals("2026-11-30T15:00:00Z", local.rows().get(0).get(0));
        AggregationOutcome utc = aggregate(new Aggregation.TimeSeries(Interval.parse("1d"), List.of(Metric.count()),
                List.of(), Optional.empty()));
        assertEquals("2026-11-30T00:00:00Z", utc.rows().get(0).get(0), "시간대가 없는 옛 질의는 그대로다");
        assertEquals(utc.rows().get(0).get(1), local.rows().get(0).get(1));
    }

    @Test
    @DisplayName("sum 지표의 기본 컬럼 이름은 sum_<field>다")
    void sumMetricName() throws QueryException {
        AggregationOutcome outcome = aggregate(new Aggregation.GroupBy(List.of("action"),
                List.of(new Metric(MetricOp.SUM, Optional.of("bytes"), Optional.empty(),
                        Optional.empty())),
                List.of(), 10));
        assertEquals(List.of("action", "sum_bytes"),
                outcome.columns().stream().map(column -> column.name()).toList());
    }

    @Test
    @DisplayName("group_by는 차원 × 지표 표를 돌려주고 정렬을 생략하면 첫 지표 내림차순이다")
    void groupByAggregation() throws QueryException {
        AggregationOutcome outcome = aggregate(new Aggregation.GroupBy(List.of("action", "proto"),
                List.of(new Metric(MetricOp.COUNT, Optional.empty(), Optional.of("events"),
                        Optional.empty())),
                List.of(), 10));
        assertEquals(List.of("action", "proto", "events"),
                outcome.columns().stream().map(column -> column.name()).toList());
        assertEquals("deny", outcome.rows().get(0).get(0));
        assertEquals(4L, outcome.rows().get(0).get(2));
    }

    @Test
    @DisplayName("값이 없는 차원은 null 칸으로 남는다 (집계 세 종류 모두)")
    void missingDimensionStaysNull() throws QueryException {
        // SampleRecords에는 user 필드가 없는 레코드가 있다. 그 레코드도 한 그룹이 되어야 하고,
        // 차원 값은 null 칸이 된다. 응답 스키마가 null을 허용한다
        // (spec/openapi/data-query.yaml StatsResult.rows).
        AggregationOutcome topN =
                aggregate(new Aggregation.TopN("user", Optional.empty(), Optional.empty(), 10));
        assertTrue(topN.rows().stream().anyMatch(row -> row.get(0) == null),
                "top_n에 null 차원이 없다: " + topN.rows());

        AggregationOutcome grouped = aggregate(new Aggregation.GroupBy(List.of("user"),
                List.of(Metric.count()), List.of(), 10));
        assertTrue(grouped.rows().stream().anyMatch(row -> row.get(0) == null),
                "group_by에 null 차원이 없다: " + grouped.rows());

        AggregationOutcome series = aggregate(new Aggregation.TimeSeries(Interval.parse("1h"),
                List.of(Metric.count()), List.of("user"), Optional.empty()));
        assertTrue(series.rows().stream().anyMatch(row -> row.get(1) == null),
                "time_series에 null 차원이 없다: " + series.rows());
    }

    @Test
    @DisplayName("롤업 개념이 없으므로 from_rollup은 비어 있다 (§3.9: 모르는 값을 채우지 않는다)")
    void rollupUnknown() throws QueryException {
        AggregationOutcome outcome = aggregate(new Aggregation.Count());
        assertTrue(outcome.fromRollup().isEmpty());
        assertTrue(outcome.rollupInterval().isEmpty());
        assertFalse(engine.capabilities().hasRollups());
    }

    @Test
    @DisplayName("v0의 모든 연산을 지원한다고 알린다 (§6.4)")
    void capabilitiesCoverV0() {
        // S15부터 ends_with·wildcard·regex를 더해 17개(spec/ir/filter.schema.json FilterNode.op 열거 전부).
        assertEquals(17, engine.capabilities().filterOps().size());
        assertTrue(engine.capabilities().aggregationKinds().containsAll(
                Set.of("count", "distinct_count", "top_n", "time_series", "group_by")));
        assertTrue(engine.capabilities().exactDistinctCount());
        assertTrue(engine.capabilities().cursorPaging());
        assertTrue(engine.capabilities().reportsScannedRows());
    }

    @Test
    @DisplayName("측정값을 채운다 (§3.9)")
    void outcomeCarriesMeasurements() throws QueryException {
        SearchOutcome outcome = search(query(dayRange(), Optional.empty()), context(SampleRecords.TENANT));
        assertTrue(outcome.scannedRows().isPresent());
        assertEquals(SampleRecords.all().size(), outcome.scannedRows().getAsLong());
        assertTrue(outcome.tookMillis() >= 0);
    }

    private AggregationOutcome aggregate(Aggregation aggregation) throws QueryException {
        return engine.aggregate(
                new AggregationQuery(Optional.empty(), dayRange(), Optional.empty(), aggregation),
                context(SampleRecords.TENANT));
    }

    private SearchOutcome search(SearchQuery query, ExecutionContext context) throws QueryException {
        return engine.search(query, context, row -> true);
    }

    /** 행을 모은다. {@code ResultRow}는 호출 중에만 유효하므로 그 안에서 복사한다 (§4.3). */
    private List<Map<String, Object>> collect(SearchQuery query, ExecutionContext context)
            throws QueryException {
        List<Map<String, Object>> rows = new ArrayList<>();
        engine.search(query, context, row -> rows.add(fields(row)));
        return rows;
    }

    private static Map<String, Object> fields(ResultRow row) {
        Map<String, Object> copy = new LinkedHashMap<>();
        var cursor = row.fields();
        while (cursor.next()) {
            copy.put(cursor.name(), switch (cursor.type()) {
                case STRING, COUNTRY -> cursor.stringValue().toString();
                case INT32, INT64, TIMESTAMP -> cursor.longValue();
                case DOUBLE -> cursor.doubleValue();
                case BOOL -> cursor.boolValue();
                case IP -> java.util.Arrays.toString(cursor.ipValue());
                case STRING_LIST -> cursor.stringListValue().toString();
                case INT64_LIST -> java.util.Arrays.toString(cursor.longListValue());
            });
        }
        return copy;
    }

    private static SearchQuery query(TimeRange range, Optional<FilterNode> filter) {
        return new SearchQuery(Optional.empty(), range, filter, List.of(), Optional.empty(),
                Optional.of(100), List.of());
    }

    private static TimeRange dayRange() {
        return new TimeRange(TimeField.EVENT_TIME, DAY_START, DAY_END);
    }

    private static ExecutionContext context(int tenantId) {
        return new ExecutionContext(tenantId, Set.of(), QueryLimits.DEFAULT_MAX_ROWS, 1_000, 0,
                Duration.ofSeconds(5), REQUEST_ID);
    }
}
