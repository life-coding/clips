package dev.clipsplatform.data.store.clickhouse.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.ir.Aggregation;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.CompareOp;
import dev.clipsplatform.data.query.ir.FilterNode;
import dev.clipsplatform.data.query.ir.Literal;
import dev.clipsplatform.data.query.ir.Metric;
import dev.clipsplatform.data.query.ir.MetricOp;
import dev.clipsplatform.data.query.ir.TimeRange;
import dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout;
import dev.clipsplatform.data.store.clickhouse.http.ClickHouseConnection;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * 롤업 선택 (H8). 장비 유형 질의가 일 단위 요약(rollup_device_types_1d)으로 가고, 기존 통계 질의의 선택은 그대로인지 본다.
 * ClickHouse 없이 돈다(연결은 만들기만 하고 쓰지 않는다).
 */
class RollupChoiceTest {

    private static final ClickHouseEngine ENGINE = new ClickHouseEngine(
            new ClickHouseConnection("http://127.0.0.1:1", "clips_f", "u", "p", Duration.ofSeconds(1),
                    Duration.ofSeconds(1)),
            StorageLayout.load());

    private static final TimeRange DAYS = TimeRange.of(Instant.parse("2026-12-05T00:00:00Z"),
            Instant.parse("2026-12-07T00:00:00Z"));

    private static Optional<String> choose(TimeRange range, List<String> dimensions, Metric metric) {
        return ENGINE.rollupTableFor(new AggregationQuery(Optional.empty(), range, Optional.empty(),
                new Aggregation.GroupBy(dimensions, List.of(metric), List.of(), 1000)));
    }

    @Test
    void deviceTypeQueryUsesTheDailySummary() {
        assertEquals(Optional.of("rollup_device_types_1d"),
                choose(DAYS, List.of("device_type", "device_id"), Metric.count()));
        assertEquals(Optional.of("rollup_device_types_1d"), choose(DAYS, List.of("device_type"), Metric.count()));
    }

    @Test
    void otherStatsQueriesKeepTheirRollup() {
        // 요약 표에 없는 차원·지표는 stats 롤업으로 간다(A8: 기존 통계 질의의 롤업 선택은 그대로).
        assertEquals(Optional.of("rollup_stats_1d"), choose(DAYS, List.of("device_type", "action"), Metric.count()));
        assertEquals(Optional.of("rollup_stats_1d"), choose(DAYS, List.of("device_type"),
                new Metric(MetricOp.SUM, Optional.of("bytes"), Optional.empty(), Optional.empty())));
    }

    @Test
    void rangeOffTheDayBoundaryDoesNotUseTheDailySummary() {
        TimeRange hours = TimeRange.of(Instant.parse("2026-12-05T01:00:00Z"), Instant.parse("2026-12-05T05:00:00Z"));
        assertEquals(Optional.of("rollup_stats_1h"), choose(hours, List.of("device_type", "device_id"), Metric.count()));
    }

    private static Optional<FilterNode> category(String value) {
        return Optional.of(new FilterNode.Compare(CompareOp.EQ, "category", Literal.ofString(value)));
    }

    @Test
    void categoryLessQueriesSkipMetrics() {
        // A11: 카운터 레코드(log_metrics)는 이벤트가 아니다. 카테고리를 고르지 않은 질의는 읽지 않는다(expand.md §6, F11 ④).
        List<String> tables = ENGINE.tableNamesFor(Optional.empty());
        assertFalse(tables.contains("log_metrics"), tables.toString());
        assertTrue(tables.containsAll(List.of("log_traffic", "log_threat", "log_ddos", "log_raw")), tables.toString());
        assertEquals(tables, ENGINE.tableNamesFor(Optional.of(new FilterNode.Exists("src_ip"))));
    }

    @Test
    void explicitMetricsQueryReadsLogMetrics() {
        assertEquals(List.of("log_metrics"), ENGINE.tableNamesFor(category("metrics")));
        assertEquals(List.of("log_metrics"), ENGINE.tableNamesFor(Optional.of(new FilterNode.And(List.of(
                new FilterNode.Exists("bytes"),
                new FilterNode.Compare(CompareOp.EQ, "category", Literal.ofString("metrics")))))));
        // 이벤트 롤업의 원천에 metrics가 없다 — 원본(log_metrics)으로 답한다.
        assertEquals(Optional.empty(), ENGINE.rollupTableFor(new AggregationQuery(Optional.empty(), DAYS,
                category("metrics"), new Aggregation.GroupBy(List.of("device_id"), List.of(Metric.count()), List.of(), 1000))));
    }
}
