package dev.clipsplatform.data.query.memory;

// 문자열 비교(eq·ne·in, 순서 비교, range)와 집계 차원·distinct_count가 필드의 collation을 따르는지 본다
// (H5, H7 — spec/ir/README.md §3.13~3.19, schema/README.md §8).
// 필드 규칙은 실제 생성물(:schema:model의 field-index.json)에서 온다. 테스트가 규칙을 따로 적지 않는다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.AggregationOutcome;
import dev.clipsplatform.data.query.ExecutionContext;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.QueryLimits;
import dev.clipsplatform.data.query.fields.Collation;
import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.data.query.fields.Normalization;
import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.query.fields.StringEquality;
import dev.clipsplatform.data.query.ir.AggSortKey;
import dev.clipsplatform.data.query.ir.Aggregation;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.CompareOp;
import dev.clipsplatform.data.query.ir.CountQuery;
import dev.clipsplatform.data.query.ir.FilterNode;
import dev.clipsplatform.data.query.ir.Interval;
import dev.clipsplatform.data.query.ir.Literal;
import dev.clipsplatform.data.query.ir.MatchOp;
import dev.clipsplatform.data.query.ir.Metric;
import dev.clipsplatform.data.query.ir.MetricOp;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.ir.SortKey;
import dev.clipsplatform.data.query.ir.SortOrder;
import dev.clipsplatform.data.query.ir.TimeRange;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class CollationTest {

    private static final int TENANT = 0;
    private static final Instant T0 = Instant.parse("2026-11-30T01:00:00Z");
    private static final TimeRange DAY =
            TimeRange.of(Instant.parse("2026-11-30T00:00:00Z"), Instant.parse("2026-12-01T00:00:00Z"));

    private static final FieldRegistry FIELDS = SchemaFieldRegistry.load();

    /** 같은 값의 대소문자만 다른 레코드 셋. 장비가 같은 값을 섞어 보내는 상황이다(schema/README.md §8). */
    private final InMemoryQueryEngine engine = new InMemoryQueryEngine("memory", List.of(
            record(0, "allow", "Sess-A", "cn", List.of("T1190", "t1059"), "Outbound", "UUID-X", "uuid-x"),
            record(1, "Allow", "sess-a", "CN", List.of("T1059"), "outbound", "uuid-x", "UUID-X"),
            record(2, "ALLOW", "SESS-A", "Kr", List.of("T1566"), "inbound", "UUID-Y", "uuid-y"),
            record(3, "deny", "other", "US", List.of("T9999"), "INBOUND", "other", "other")), FIELDS);

    private static MemoryRecord record(int second, String action, String sessionId, String country,
            List<String> techniques, String deviceDirection, String attackId, String deviceAttackId) {
        return MemoryRecord.builder(TENANT, 1, T0.plusSeconds(second))
                .string("action", action)
                .string("session_id", sessionId)
                .country("src_country", country)
                .put("mitre_attack", MemoryValue.ofStringList(techniques))
                .string("dev.direction", deviceDirection)
                .string("attack_id", attackId)
                .string("dev.attack_id", deviceAttackId)
                .string("not_in_registry", action)
                .build();
    }

    @Test
    @DisplayName("생성물의 collation·normalize가 필드 정의에 담긴다")
    void registryCarriesCollation() {
        assertEquals(Collation.CASE_INSENSITIVE, FIELDS.find("action").orElseThrow().collation());
        assertEquals(Collation.CASE_SENSITIVE, FIELDS.find("session_id").orElseThrow().collation());
        assertEquals(Collation.CASE_SENSITIVE, FIELDS.find("src_country").orElseThrow().collation());
        assertEquals(Optional.of(Normalization.UPPER_ASCII), FIELDS.find("src_country").orElseThrow().normalize());
        assertEquals(Collation.NOT_APPLICABLE, FIELDS.find("src_ip").orElseThrow().collation());
        assertEquals(Optional.empty(), FIELDS.find("action").orElseThrow().normalize());
        // 카테고리 attack_id는 식별자(cs).
        assertEquals(Collation.CASE_SENSITIVE, FIELDS.find("attack_id").orElseThrow().collation());
        // 같은 원래 이름이라도 질의 이름이 갈라지면 규칙도 따로다: 공통 device_id는 정수(n/a), 장비 칸 dev.device_id는
        // 문자열 ci. A12에서 dev.attack_id(dpxIps)가 threat_attack_id로 매핑되어 사라져서, cs 필드와 겹치는 ci 장비 칸이
        // 더는 없다 — 남은 겹침 칸 중 문자열인 dev.device_id로 같은 규칙을 본다.
        assertEquals(Collation.NOT_APPLICABLE, FIELDS.find("device_id").orElseThrow().collation());
        assertEquals(Collation.CASE_INSENSITIVE, FIELDS.find("dev.device_id").orElseThrow().collation());
    }

    @Test
    @DisplayName("ci 문자열: eq·in은 대소문자를 가리지 않고, ne는 그 부정이다")
    void caseInsensitiveString() throws QueryException {
        assertEquals(3, count(eq("action", Literal.ofString("allow"))));
        assertEquals(3, count(eq("action", Literal.ofString("ALLOW"))));
        assertEquals(4, count(new FilterNode.In("action",
                List.of(Literal.ofString("Allow"), Literal.ofString("DENY")))));
        assertEquals(1, count(compare(CompareOp.NE, "action", Literal.ofString("aLLoW"))));
    }

    @Test
    @DisplayName("cs 식별자: session_id·attack_id는 대소문자가 다르면 다른 값이다")
    void caseSensitiveIdentifier() throws QueryException {
        assertEquals(1, count(eq("session_id", Literal.ofString("Sess-A"))));
        assertEquals(0, count(eq("session_id", Literal.ofString("SESS-a"))));
        assertEquals(2, count(new FilterNode.In("session_id",
                List.of(Literal.ofString("sess-a"), Literal.ofString("SESS-A")))));
        assertEquals(3, count(compare(CompareOp.NE, "session_id", Literal.ofString("sess-a"))));
        assertEquals(1, count(eq("attack_id", Literal.ofString("UUID-X"))));
        // 장비 칸 dev.attack_id는 string 기본(ci)이라 둘 다 잡힌다.
        assertEquals(2, count(eq("dev.attack_id", Literal.ofString("UUID-X"))));
    }

    @Test
    @DisplayName("country: 양쪽을 대문자로 정규화한 뒤 구분해 비교한다")
    void countryNormalized() throws QueryException {
        // 저장 경로가 정규화를 빠뜨린 값(cn, Kr)도 대문자 리터럴로 찾힌다.
        assertEquals(2, count(eq("src_country", Literal.ofCountry("CN"))));
        assertEquals(1, count(eq("src_country", Literal.ofCountry("KR"))));
        assertEquals(3, count(new FilterNode.In("src_country",
                List.of(Literal.ofCountry("CN"), Literal.ofCountry("US")))));
        assertEquals(2, count(compare(CompareOp.NE, "src_country", Literal.ofCountry("CN"))));
    }

    @Test
    @DisplayName("목록 필드: 원소 중 하나가 필드 collation으로 같으면 참이다")
    void listElements() throws QueryException {
        assertEquals(2, count(eq("mitre_attack", Literal.ofString("T1059"))));
        assertEquals(1, count(eq("mitre_attack", Literal.ofString("t1190"))));
        assertEquals(2, count(new FilterNode.In("mitre_attack",
                List.of(Literal.ofString("t1566"), Literal.ofString("T1190")))));
        // ne는 "값이 있고 어느 원소도 같지 않다" (§3.2).
        assertEquals(2, count(compare(CompareOp.NE, "mitre_attack", Literal.ofString("t1059"))));
    }

    @Test
    @DisplayName("타입이 둘인 dev.* 칸(int64|string, ci)의 문자열 값도 ci로 비교한다")
    void multiTypedDeviceField() throws QueryException {
        assertEquals(2, count(eq("dev.direction", Literal.ofString("OUTBOUND"))));
        assertEquals(2, count(eq("dev.direction", Literal.ofString("inbound"))));
    }

    @Test
    @DisplayName("레지스트리에 없는 이름은 값 타입의 기본 규칙(string → ci)을 쓴다")
    void typeDefaultForUnknownName() throws QueryException {
        assertEquals(3, count(eq("not_in_registry", Literal.ofString("ALLOW"))));
    }

    @Test
    @DisplayName("부분 일치는 collation이 아니라 노드의 case_sensitive를 따른다")
    void matchIgnoresCollation() throws QueryException {
        // session_id는 cs지만 contains의 기본은 구분 없음이다 (§3.6).
        assertEquals(3, count(new FilterNode.Match(MatchOp.CONTAINS, "session_id", "sess-a", false)));
        assertEquals(1, count(new FilterNode.Match(MatchOp.CONTAINS, "session_id", "sess-a", true)));
        // action은 ci지만 case_sensitive: true면 구분한다.
        assertEquals(1, count(new FilterNode.Match(MatchOp.STARTS_WITH, "action", "All", true)));
    }

    @Test
    @DisplayName("순서 비교·range도 비교 키로 한다: ci 필드에서 v >= x AND v <= x는 v eq x와 같다 (§3.15)")
    void orderedComparisonFollowsCollation() throws QueryException {
        FilterNode between = new FilterNode.And(List.of(
                compare(CompareOp.GTE, "action", Literal.ofString("ALLOW")),
                compare(CompareOp.LTE, "action", Literal.ofString("allow"))));
        assertEquals(count(eq("action", Literal.ofString("allow"))), count(between));
        assertEquals(3, count(between));
        // 'a'(0x61)는 'B'(0x42)보다 크지만 키("b")로는 allow < b다. 원래 값 비교였다면 Allow·ALLOW 둘만 잡힌다.
        assertEquals(3, count(compare(CompareOp.LT, "action", Literal.ofString("B"))));
        assertEquals(1, count(compare(CompareOp.GT, "action", Literal.ofString("ALLOW"))));
        assertEquals(3, count(new FilterNode.Range("action", Optional.of(Literal.ofString("allow")),
                Optional.of(Literal.ofString("ALLOW")), true, true)));
        // 반열린 기본 경계: [allow, ALLOW)는 비어 있다.
        assertEquals(0, count(new FilterNode.Range("action", Optional.of(Literal.ofString("allow")),
                Optional.of(Literal.ofString("ALLOW")), true, false)));
    }

    @Test
    @DisplayName("순서 비교: cs 필드는 접지 않고, country는 양쪽을 정규화한 뒤 비교한다 (§3.15)")
    void orderedComparisonCaseSensitiveAndNormalized() throws QueryException {
        // session_id(cs): Sess-A·sess-a·SESS-A·other 중 "Sess-A" 이상은 Sess-A·sess-a·other.
        assertEquals(3, count(compare(CompareOp.GTE, "session_id", Literal.ofString("Sess-A"))));
        assertEquals(1, count(compare(CompareOp.LT, "session_id", Literal.ofString("Sess-A"))));
        // src_country: cn·CN·Kr·US → CN·CN·KR·US. 소문자 리터럴 co도 CO로 정규화된다.
        assertEquals(2, count(compare(CompareOp.LT, "src_country", Literal.ofCountry("co"))));
        assertEquals(3, count(new FilterNode.Range("src_country", Optional.of(Literal.ofCountry("cn")),
                Optional.of(Literal.ofCountry("kr")), true, true)));
    }

    @Test
    @DisplayName("순서는 코드 포인트 순서다 — UTF-16 순서(String.compareTo)가 아니다 (§3.15, §3.19)")
    void codePointOrder() throws QueryException {
        String fullwidthA = "Ａ";
        String emoji = "😀";
        // 코드 포인트: U+E000 < U+FF21 < U+1F600. UTF-16 코드 단위로는 0xD83D < 0xE000이라 이모지가 맨 앞이 된다.
        assertTrue(StringEquality.codePointCompare(fullwidthA, emoji) < 0);
        assertTrue(fullwidthA.compareTo(emoji) > 0, "이 테스트가 보려는 차이가 사라졌다");
        assertEquals(0, StringEquality.codePointCompare("ab", "ab"));
        assertTrue(StringEquality.codePointCompare("ab", "abc") < 0);

        InMemoryQueryEngine wide = new InMemoryQueryEngine("memory", List.of(
                record(0, "x", emoji, "US", List.of(), "in", "a", "a"),
                record(1, "x", fullwidthA, "US", List.of(), "in", "a", "a"),
                record(2, "x", "z", "US", List.of(), "in", "a", "a")), FIELDS);
        // session_id는 cs라 접지 않는다. U+E000보다 큰 것은 U+FF21과 U+1F600 둘이다.
        assertEquals(2, wide.count(new CountQuery(Optional.empty(), DAY,
                Optional.of(compare(CompareOp.GT, "session_id", Literal.ofString("")))), context()).count());
        // 검색 정렬도 원래 값의 코드 포인트 순서다.
        assertEquals(List.of("z", fullwidthA, emoji), sortedValues(wide, "session_id"));
    }

    @Test
    @DisplayName("검색 정렬은 collation을 따르지 않는다: 원래 값의 코드 포인트 순서 (§3.19)")
    void searchSortIgnoresCollation() throws QueryException {
        assertEquals(List.of("ALLOW", "Allow", "allow", "deny"), sortedValues(engine, "action"));
    }

    @Test
    @DisplayName("top_n: ci 필드의 철자 차이는 한 행이고, 대표값은 코드 포인트 최소, 묶은 뒤 limit을 적용한다 (§3.16~3.17)")
    void topNGroupsByKey() throws QueryException {
        // 묶지 않으면 allow·Allow·ALLOW·deny가 1건씩이라 limit 1에서 순위가 흔들린다.
        assertEquals(List.of(List.of("ALLOW", 3L)),
                aggregate(new Aggregation.TopN("action", Optional.empty(), Optional.empty(), 1)).rows());
        assertEquals(List.of(List.of("ALLOW", 3L), List.of("deny", 1L)),
                aggregate(new Aggregation.TopN("action", Optional.empty(), Optional.empty(), 10)).rows());
    }

    @Test
    @DisplayName("대표값: Allow·allow만 섞였으면 Allow다 — 처음 만난 값이 아니다 (§3.17)")
    void representativeIsSmallestSpelling() throws QueryException {
        InMemoryQueryEngine mixed = new InMemoryQueryEngine("memory", List.of(
                record(0, "allow", "s", "us", List.of(), "in", "a", "a"),
                record(1, "allow", "s", "us", List.of(), "in", "a", "a"),
                record(2, "Allow", "s", "us", List.of(), "in", "a", "a")), FIELDS);
        assertEquals(List.of(List.of("Allow", 3L)), mixed.aggregate(new AggregationQuery(Optional.empty(), DAY,
                Optional.empty(), new Aggregation.TopN("action", Optional.empty(), Optional.empty(), 10)),
                context()).rows());
        // 정규화 필드의 대표값은 정규화된 철자다. 데이터에는 us만 있었다.
        assertEquals(List.of(List.of("US", 3L)), mixed.aggregate(new AggregationQuery(Optional.empty(), DAY,
                Optional.empty(), new Aggregation.TopN("src_country", Optional.empty(), Optional.empty(), 10)),
                context()).rows());
    }

    @Test
    @DisplayName("group_by: ci는 묶고 cs는 나누며, country는 정규화된 철자가 대표다. 차원 정렬은 대표값 순서다 (§3.16~3.17)")
    void groupByGroupsByKey() throws QueryException {
        assertEquals(List.of(List.of("ALLOW", 3L), List.of("deny", 1L)),
                aggregate(new Aggregation.GroupBy(List.of("action"), List.of(Metric.count()),
                        List.of(new AggSortKey("action", SortOrder.ASC)), 10)).rows());
        assertEquals(4, aggregate(new Aggregation.GroupBy(List.of("session_id"), List.of(Metric.count()),
                List.of(), 10)).rows().size());
        assertEquals(List.of(List.of("CN", 2L), List.of("KR", 1L), List.of("US", 1L)),
                aggregate(new Aggregation.GroupBy(List.of("src_country"), List.of(Metric.count()),
                        List.of(new AggSortKey("src_country", SortOrder.ASC)), 10)).rows());
        // 두 차원: dev.direction도 ci라 Outbound·outbound가 한 행이고 대표는 Outbound다. 대표값은 행(그룹)마다
        // 정한다 — (allow, Outbound)·(Allow, outbound) 그룹의 action 대표는 Allow, (ALLOW, inbound) 그룹은 ALLOW.
        assertEquals(List.of(List.of("ALLOW", "inbound", 1L), List.of("Allow", "Outbound", 2L),
                        List.of("deny", "INBOUND", 1L)),
                aggregate(new Aggregation.GroupBy(List.of("action", "dev.direction"), List.of(Metric.count()),
                        List.of(new AggSortKey("action", SortOrder.ASC),
                                new AggSortKey("dev.direction", SortOrder.ASC)), 10)).rows());
    }

    @Test
    @DisplayName("time_series group_by도 키로 묶고, limit은 묶은 계열에 적용한다 (§3.16)")
    void timeSeriesGroupsByKey() throws QueryException {
        assertEquals(List.of(List.of("2026-11-30T01:00:00Z", "ALLOW", 3L), List.of("2026-11-30T01:00:00Z", "deny", 1L)),
                aggregate(new Aggregation.TimeSeries(Interval.parse("1h"), List.of(Metric.count()),
                        List.of("action"), Optional.empty())).rows());
        assertEquals(List.of(List.of("2026-11-30T01:00:00Z", "ALLOW", 3L)),
                aggregate(new Aggregation.TimeSeries(Interval.parse("1h"), List.of(Metric.count()),
                        List.of("action"), Optional.of(1))).rows());
    }

    @Test
    @DisplayName("time_series의 대표값은 계열 단위다: 버킷마다 철자가 달라도 모든 버킷에 계열 전체의 최소 철자 (spec/ir §3.1)")
    void timeSeriesRepresentativeIsPerSeries() throws QueryException {
        // 01시 버킷에는 allow만, 02시 버킷에는 Allow만 있다. 버킷 단위라면 계열이 둘로 보인다.
        InMemoryQueryEngine split = new InMemoryQueryEngine("memory", List.of(
                record(0, "allow", "s", "US", List.of(), "in", "a", "a"),
                record(1, "allow", "s", "US", List.of(), "in", "a", "a"),
                record(3600, "Allow", "s", "US", List.of(), "in", "a", "a"),
                record(3601, "deny", "s", "US", List.of(), "in", "a", "a")), FIELDS);
        AggregationOutcome series = split.aggregate(new AggregationQuery(Optional.empty(), DAY, Optional.empty(),
                new Aggregation.TimeSeries(Interval.parse("1h"), List.of(Metric.count()), List.of("action"),
                        Optional.empty())), context());
        assertEquals(List.of(
                        List.of("2026-11-30T01:00:00Z", "Allow", 2L),
                        List.of("2026-11-30T02:00:00Z", "Allow", 1L),
                        List.of("2026-11-30T02:00:00Z", "deny", 1L)),
                series.rows());
        // 표 결과(group_by)는 행 단위 그대로다 — 한 행이므로 같은 Allow.
        assertEquals(List.of(List.of("Allow", 3L), List.of("deny", 1L)),
                split.aggregate(new AggregationQuery(Optional.empty(), DAY, Optional.empty(),
                        new Aggregation.GroupBy(List.of("action"), List.of(Metric.count()),
                                List.of(new AggSortKey("action", SortOrder.ASC)), 10)), context()).rows());
    }

    @Test
    @DisplayName("distinct_count는 서로 다른 비교 키의 수다 — 집계로도 지표로도 (§3.18)")
    void distinctCountsKeys() throws QueryException {
        assertEquals(List.of(List.of(2L)),
                aggregate(new Aggregation.DistinctCount("action", Optional.empty())).rows());
        assertEquals(List.of(List.of(4L)),
                aggregate(new Aggregation.DistinctCount("session_id", Optional.empty())).rows());
        assertEquals(List.of(List.of(3L)),
                aggregate(new Aggregation.DistinctCount("src_country", Optional.empty())).rows());
        Metric distinctDirection = new Metric(MetricOp.DISTINCT_COUNT, Optional.of("dev.direction"),
                Optional.empty(), Optional.empty());
        // ALLOW 그룹의 dev.direction: Outbound·outbound·inbound → 키 둘.
        assertEquals(List.of(List.of("ALLOW", 2L), List.of("deny", 1L)),
                aggregate(new Aggregation.GroupBy(List.of("action"), List.of(distinctDirection),
                        List.of(new AggSortKey("action", SortOrder.ASC)), 10)).rows());
    }

    private AggregationOutcome aggregate(Aggregation aggregation) throws QueryException {
        return engine.aggregate(new AggregationQuery(Optional.empty(), DAY, Optional.empty(), aggregation), context());
    }

    /** 한 필드로 오름차순 정렬한 검색 결과의 그 필드 값들. */
    private static List<String> sortedValues(InMemoryQueryEngine target, String field) throws QueryException {
        List<String> values = new ArrayList<>();
        target.search(new SearchQuery(Optional.empty(), DAY, Optional.empty(),
                List.of(new SortKey(field, SortOrder.ASC)), Optional.empty(), Optional.of(10), List.of(field)),
                context(), row -> {
                    var cursor = row.fields();
                    while (cursor.next()) {
                        if (cursor.name().equals(field)) {
                            values.add(cursor.stringValue().toString());
                        }
                    }
                    return true;
                });
        return values;
    }

    private static ExecutionContext context() {
        return new ExecutionContext(TENANT, Set.of(), QueryLimits.DEFAULT_MAX_ROWS, 1_000, 0,
                Duration.ofSeconds(5), "test-request-id");
    }

    private long count(FilterNode filter) throws QueryException {
        return engine.count(new CountQuery(Optional.empty(), DAY, Optional.of(filter)), context()).count();
    }

    private static FilterNode eq(String field, Literal value) {
        return compare(CompareOp.EQ, field, value);
    }

    private static FilterNode compare(CompareOp op, String field, Literal value) {
        return new FilterNode.Compare(op, field, value);
    }
}
