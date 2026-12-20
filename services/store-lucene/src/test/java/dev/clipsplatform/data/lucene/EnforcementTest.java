package dev.clipsplatform.data.lucene;

// 완료 기준: query-engine.md §3 강제 사항 각각에 테스트. 특히 다른 테넌트 문서가 절대 나오지 않음, 스캔 상한 거절.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.AggregationOutcome;
import dev.clipsplatform.data.query.ExecutionContext;
import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.QueryTimeoutException;
import dev.clipsplatform.data.query.SearchOutcome;
import dev.clipsplatform.data.query.engine.remote.RemoteWire;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.json.Json;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EnforcementTest {

    private static final String RANGE =
            "\"time_range\":{\"from\":\"2026-11-01T00:00:00Z\",\"to\":\"2026-12-01T00:00:00Z\"}";

    @TempDir
    static Path dir;

    private LuceneFixture fixture;

    @BeforeAll
    void setUp() throws Exception {
        fixture = LuceneFixture.withDataset(dir);
    }

    @AfterAll
    void tearDown() throws Exception {
        fixture.close();
    }

    private static SearchQuery search(String body) throws Exception {
        return IrReader.readSearchQuery(Json.parse("{\"version\":\"v0\"," + RANGE + body + "}"), "/ir");
    }

    private static AggregationQuery aggregation(String aggregation) throws Exception {
        return IrReader.readAggregationQuery(
                Json.parse("{\"version\":\"v0\"," + RANGE + ",\"aggregation\":" + aggregation + "}"), "/ir");
    }

    private List<String> users(SearchQuery query, ExecutionContext ctx) throws QueryException {
        List<String> users = new ArrayList<>();
        fixture.engine.search(query, ctx, row -> {
            var fields = row.fields();
            while (fields.next()) {
                if (fields.name().equals("user")) {
                    users.add(fields.stringValue().toString());
                }
            }
            return true;
        });
        return users;
    }

    // --- 3.1·3.2 테넌트·사이트 ---------------------------------------------------

    @Test
    @DisplayName("3.1 다른 테넌트의 문서는 검색·건수·집계 어디에도 나오지 않는다")
    void tenantIsolation() throws Exception {
        // 다른 테넌트만 가진 값(user=intruder, bytes=999999)으로 정확히 겨눠도 나오지 않는다.
        SearchQuery targeted = search(",\"filter\":{\"op\":\"eq\",\"field\":\"user\","
                + "\"value\":{\"type\":\"string\",\"value\":\"intruder\"}}");
        assertEquals(List.of(), users(targeted, Results.context(Dataset.TENANT)));
        assertEquals(0, fixture.engine.count(targeted.toCountQuery(), Results.context(Dataset.TENANT)).count());
        AggregationOutcome sum = fixture.engine.aggregate(aggregation(
                "{\"kind\":\"group_by\",\"fields\":[\"category\"],\"metrics\":[{\"op\":\"sum\",\"field\":\"bytes\"}],"
                        + "\"limit\":10}"), Results.context(Dataset.TENANT));
        for (List<Object> row : sum.rows()) {
            assertTrue((Long) row.get(1) < 999_999L, "다른 테넌트의 bytes가 합에 섞였다");
        }
        // 그 테넌트로 물으면 그 문서만 나온다.
        assertEquals(List.of("intruder"), users(search(""), Results.context(Dataset.OTHER_TENANT)));
    }

    @Test
    @DisplayName("3.1 다른 테넌트 요청이 만든 커서를 넣어도 결과는 이 요청의 테넌트로 좁혀진다")
    void cursorDoesNotCarryTenant() throws Exception {
        SearchQuery first = search(",\"limit\":1");
        SearchOutcome page = fixture.engine.search(first, Results.context(Dataset.TENANT), row -> true);
        String cursor = page.nextCursor().orElseThrow();
        SearchQuery next = new SearchQuery(first.comment(), first.timeRange(), first.filter(), first.sort(),
                Optional.of(cursor), Optional.of(100), first.fields());
        List<String> users = users(next, Results.context(Dataset.OTHER_TENANT));
        assertTrue(users.isEmpty() || users.equals(List.of("intruder")), users.toString());
    }

    @Test
    @DisplayName("3.2 site_ids가 있으면 그 사이트로만 좁힌다")
    void siteFilter() throws Exception {
        long all = fixture.engine.count(search("").toCountQuery(), Results.context(Dataset.TENANT)).count();
        long branch = fixture.engine.count(search("").toCountQuery(),
                Results.context(Dataset.TENANT, Set.of(Dataset.SITE_BRANCH), 100, 0)).count();
        assertEquals(3, branch);
        assertTrue(all > branch);
    }

    // --- 3.3 시간 범위 ---------------------------------------------------------

    @Test
    @DisplayName("3.3 시간 범위 밖 문서는 나오지 않는다 (반열린 구간 [from, to))")
    void timeRangeHalfOpen() throws Exception {
        SearchQuery exact = IrReader.readSearchQuery(Json.parse("{\"version\":\"v0\",\"time_range\":"
                + "{\"from\":\"2026-11-30T23:10:00Z\",\"to\":\"2026-11-30T23:20:00Z\"}}"), "/ir");
        // 23:10:00 두 건은 들어오고 23:20:00 한 건은 빠진다.
        assertEquals(2, fixture.engine.count(exact.toCountQuery(), Results.context(Dataset.TENANT)).count());
    }

    // --- 3.4 행 수 상한 ---------------------------------------------------------

    @Test
    @DisplayName("3.4 max_rows를 넘겨 돌려주지 않고 truncated로 알린다")
    void maxRowsTruncates() throws Exception {
        List<String> seen = new ArrayList<>();
        SearchOutcome outcome = fixture.engine.search(search(""), Results.context(Dataset.TENANT, Set.of(), 2, 0),
                row -> seen.add("row"));
        assertEquals(2, seen.size());
        assertEquals(2, outcome.returnedRows());
        assertTrue(outcome.truncated());
    }

    @Test
    @DisplayName("4.8 집계 결과가 max_rows를 넘으면 부분 결과 없이 거절한다")
    void aggregationRowLimitRejects() throws Exception {
        LimitExceededException e = assertThrows(LimitExceededException.class, () -> fixture.engine.aggregate(
                aggregation("{\"kind\":\"group_by\",\"fields\":[\"src_ip\"],\"metrics\":[{\"op\":\"count\"}],"
                        + "\"limit\":100}"), Results.context(Dataset.TENANT, Set.of(), 2, 0)));
        assertEquals(RemoteWire.LIMIT_MAX_ROWS, e.limit());
    }

    // --- 3.5 스캔 상한 ---------------------------------------------------------

    @Test
    @DisplayName("3.5 스캔 상한을 넘으면 검색·건수·집계 모두 거절한다 (부분 결과 없음)")
    void scanLimitRejects() throws Exception {
        ExecutionContext tight = Results.context(Dataset.TENANT, Set.of(), 100, 3);
        List<String> rows = new ArrayList<>();
        LimitExceededException search = assertThrows(LimitExceededException.class,
                () -> fixture.engine.search(search(""), tight, row -> rows.add("row")));
        assertEquals(ProblemTypes.LIMIT_EXCEEDED, search.problemType());
        assertEquals(RemoteWire.LIMIT_MAX_SCANNED_ROWS, search.limit());
        assertTrue(rows.isEmpty(), "거절하기 전에 행을 내보내면 부분 결과다");
        assertThrows(LimitExceededException.class,
                () -> fixture.engine.count(search("").toCountQuery(), tight));
        assertThrows(LimitExceededException.class,
                () -> fixture.engine.aggregate(aggregation("{\"kind\":\"count\"}"), tight));
        // 상한 안이면 통과한다. 0은 제한 없음이다. user는 ci라 alice 2건과 Alice 1건이 모두 맞는다(H5, 3건 = 상한).
        assertEquals(3, fixture.engine.count(search(",\"filter\":{\"op\":\"eq\",\"field\":\"user\","
                + "\"value\":{\"type\":\"string\",\"value\":\"alice\"}}").toCountQuery(), tight).count());
    }

    // --- 3.6 시간 상한 ---------------------------------------------------------

    @Test
    @DisplayName("3.6 시간 상한을 넘기면 취소하고 시간 초과로 거절한다")
    void timeoutRejects() throws Exception {
        ExecutionContext expired = new ExecutionContext(Dataset.TENANT, Set.of(), 100, 0, 0, Duration.ZERO, "t");
        assertThrows(QueryTimeoutException.class, () -> fixture.engine.search(search(""), expired, row -> true));
        assertThrows(QueryTimeoutException.class, () -> fixture.engine.count(search("").toCountQuery(), expired));
        assertThrows(QueryTimeoutException.class,
                () -> fixture.engine.aggregate(aggregation("{\"kind\":\"count\"}"), expired));
    }

    // --- 3.8 미지원 ------------------------------------------------------------

    @Test
    @DisplayName("3.8 목록 필드·타입이 여럿인 이름의 정렬·집계는 비슷한 것으로 바꾸지 않고 거절한다 — 목록은 IR 4.15(field-type-mismatch), 다중 타입은 엔진 능력")
    void unsupportedRejects() throws Exception {
        for (String field : List.of("tags", "codes", "dual")) {
            // S13 검사 순서: 목록 칸(tags·codes)은 IR 규칙이라 엔진과 무관하게 field-type-mismatch.
            String expected = field.equals("dual") ? ProblemTypes.UNSUPPORTED_CAPABILITY : ProblemTypes.FIELD_TYPE_MISMATCH;
            QueryException sort = assertThrows(QueryException.class, () -> fixture.engine.search(
                    search(",\"sort\":[{\"field\":\"" + field + "\",\"order\":\"asc\"}]"),
                    Results.context(Dataset.TENANT), row -> true));
            assertEquals(expected, sort.problemType(), field);
            QueryException group = assertThrows(QueryException.class, () -> fixture.engine.aggregate(
                    aggregation("{\"kind\":\"top_n\",\"field\":\"" + field + "\",\"limit\":5}"),
                    Results.context(Dataset.TENANT)));
            assertEquals(expected, group.problemType(), field);
        }
        assertFalse(fixture.engine.capabilities().hasRollups());
        assertTrue(fixture.engine.capabilities().exactDistinctCount());
    }

    @Test
    @DisplayName("5.3 exact distinct_count를 근사로 바꾸지 않는다: 메모리 상한을 넘으면 거절한다")
    void exactDistinctOverMemoryRejects() throws Exception {
        // 그룹 하나 = 256바이트로 본다. 상한 256바이트면 고유값 1개까지만 셀 수 있다.
        ExecutionContext small = new ExecutionContext(Dataset.TENANT, Set.of(), 100, 0, 256,
                Duration.ofSeconds(30), "t");
        LimitExceededException e = assertThrows(LimitExceededException.class, () -> fixture.engine.aggregate(
                aggregation("{\"kind\":\"distinct_count\",\"field\":\"src_ip\",\"approximate\":false}"), small));
        assertEquals(RemoteWire.LIMIT_MAX_BYTES, e.limit());
    }

    // --- 3.9 측정값 -------------------------------------------------------------

    @Test
    @DisplayName("3.9 측정값을 채우고 롤업 여부는 비워 둔다 (false가 아니다)")
    void measurements() throws Exception {
        SearchOutcome search = fixture.engine.search(search(""), Results.context(Dataset.TENANT), row -> true);
        assertTrue(search.scannedRows().isPresent());
        assertEquals(search.returnedRows(), search.scannedRows().getAsLong());
        AggregationOutcome aggregate = fixture.engine.aggregate(aggregation("{\"kind\":\"count\"}"),
                Results.context(Dataset.TENANT));
        assertTrue(aggregate.fromRollup().isEmpty());
        assertTrue(aggregate.rollupInterval().isEmpty());
        assertTrue(aggregate.storeTookMillis().isEmpty(), "프로세스 안 엔진은 저장소 안 시간을 따로 내지 않는다");
    }

    // --- §4 스트리밍·커서 ---------------------------------------------------------

    @Test
    @DisplayName("4.2 sink가 false를 돌려주면 즉시 멈추고 truncated, 커서 없음")
    void sinkStops() throws Exception {
        int[] calls = {0};
        SearchOutcome outcome = fixture.engine.search(search(""), Results.context(Dataset.TENANT), row -> {
            calls[0]++;
            return false;
        });
        assertEquals(1, calls[0]);
        assertEquals(1, outcome.returnedRows());
        assertTrue(outcome.truncated());
        assertTrue(outcome.nextCursor().isEmpty());
    }

    @Test
    @DisplayName("4.3 행 객체를 재사용한다 (보관하면 같은 객체다)")
    void rowReused() throws Exception {
        List<Object> rows = new ArrayList<>();
        fixture.engine.search(search(""), Results.context(Dataset.TENANT), rows::add);
        assertTrue(rows.size() > 1);
        assertTrue(rows.stream().allMatch(row -> row == rows.get(0)));
    }

    @Test
    @DisplayName("4.5 sink의 예외는 그대로 올라간다")
    void sinkExceptionPropagates() throws Exception {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> fixture.engine.search(
                search(""), Results.context(Dataset.TENANT), row -> {
                    throw new IllegalStateException("sink 실패");
                }));
        assertEquals("sink 실패", e.getMessage());
    }

    @Test
    @DisplayName("4.7 커서를 만든 질의와 filter·sort·time_range가 다르면 거절한다. 손상된 커서도 거절한다")
    void cursorFingerprint() throws Exception {
        SearchOutcome page = fixture.engine.search(search(",\"limit\":1"), Results.context(Dataset.TENANT),
                row -> true);
        String cursor = page.nextCursor().orElseThrow();
        for (String changed : List.of(
                ",\"sort\":[{\"field\":\"event_time\",\"order\":\"asc\"}]",
                ",\"filter\":{\"op\":\"exists\",\"field\":\"user\"}")) {
            SearchQuery other = search(changed);
            SearchQuery withCursor = new SearchQuery(other.comment(), other.timeRange(), other.filter(),
                    other.sort(), Optional.of(cursor), Optional.of(1), other.fields());
            QueryException e = assertThrows(QueryException.class,
                    () -> fixture.engine.search(withCursor, Results.context(Dataset.TENANT), row -> true));
            assertEquals(ProblemTypes.INVALID_CURSOR, e.problemType());
        }
        SearchQuery base = search("");
        for (String broken : List.of("!!!", "AAAA", cursor.substring(0, cursor.length() - 2))) {
            SearchQuery withCursor = new SearchQuery(base.comment(), base.timeRange(), base.filter(), base.sort(),
                    Optional.of(broken), Optional.of(1), base.fields());
            QueryException e = assertThrows(QueryException.class,
                    () -> fixture.engine.search(withCursor, Results.context(Dataset.TENANT), row -> true));
            assertEquals(ProblemTypes.INVALID_CURSOR, e.problemType());
        }
    }

    @Test
    @DisplayName("저장소가 질의를 받을 수 없으면 engine-unavailable")
    void unavailableRejects() throws Exception {
        LuceneEngine closed = new LuceneEngine(fixture.index, fixture.catalog, () -> false);
        QueryException e = assertThrows(QueryException.class,
                () -> closed.search(search(""), Results.context(Dataset.TENANT), row -> true));
        assertEquals(ProblemTypes.ENGINE_UNAVAILABLE, e.problemType());
        assertInstanceOf(QueryException.class, e);
    }
}
