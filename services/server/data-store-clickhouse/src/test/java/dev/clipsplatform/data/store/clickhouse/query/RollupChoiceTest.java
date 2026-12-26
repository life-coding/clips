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

    @Test
    void localDaySeriesDoesNotUseTheUtcDailyRollup() {
        // FX12(spec/ir 3.8a): 서울 날 버킷(15:00Z 경계)은 UTC 일 롤업으로 답할 수 없다 — 1h 롤업으로 내려간다.
        Aggregation.TimeSeries local = new Aggregation.TimeSeries(dev.clipsplatform.data.query.ir.Interval.parse("1d"),
                List.of(Metric.count()), List.of("action"), Optional.empty(),
                Optional.of(java.time.ZoneId.of("Asia/Seoul")));
        Aggregation.TimeSeries utc = new Aggregation.TimeSeries(dev.clipsplatform.data.query.ir.Interval.parse("1d"),
                List.of(Metric.count()), List.of("action"), Optional.empty());
        assertEquals(Optional.of("rollup_stats_1h"), ENGINE.rollupTableFor(new AggregationQuery(Optional.empty(), DAYS,
                Optional.empty(), local)));
        assertEquals(Optional.of("rollup_stats_1d"), ENGINE.rollupTableFor(new AggregationQuery(Optional.empty(), DAYS,
                Optional.empty(), utc)), "시간대가 없는 옛 질의는 그대로 일 롤업");
    }

    private static Optional<String> chooseFiltered(Optional<FilterNode> filter, List<String> dimensions, Metric metric) {
        return ENGINE.rollupTableFor(new AggregationQuery(Optional.empty(), DAYS, filter,
                new Aggregation.GroupBy(dimensions, List.of(metric), List.of(), 1000)));
    }

    private static Metric metric(MetricOp op, String field) {
        return new Metric(op, Optional.of(field), Optional.of(op.wireName() + "_x"), Optional.empty());
    }

    @Test
    void minMaxAvgUseRollupStatesOnlyWhenPresent() {
        // H14 + F11: 카운터 롤업에 min_·max_·sum_·count_ 상태가 있는 자원 칸은 롤업으로(spec/ir 3.29).
        for (MetricOp op : List.of(MetricOp.MIN, MetricOp.MAX, MetricOp.AVG)) {
            assertEquals(Optional.of("rollup_counter_1d"),
                    chooseFiltered(category("metrics"), List.of("device_id"), metric(op, "cpu_usage")), op.wireName());
        }
        // 상태가 없는 필드(bytes의 min·max — 합만 있다)는 원본으로. avg(bytes)는 count_bytes가 없으면 원본.
        assertEquals(Optional.empty(), choose(DAYS, List.of("device_type"), metric(MetricOp.MAX, "bytes")));
        assertEquals(Optional.empty(), choose(DAYS, List.of("device_type"), metric(MetricOp.MIN, "severity")));
        // 시각 축의 min·max는 버킷 정밀도라 롤업으로 답하지 않는다.
        assertEquals(Optional.empty(), choose(DAYS, List.of("device_type"), metric(MetricOp.MIN, "event_time")));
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
        // 이벤트 롤업의 원천에는 metrics가 없다 — 카운터 롤업(F11)이 답한다.
        assertEquals(Optional.of("rollup_counter_1d"), ENGINE.rollupTableFor(new AggregationQuery(Optional.empty(), DAYS,
                category("metrics"), new Aggregation.GroupBy(List.of("device_id"), List.of(Metric.count()), List.of(), 1000))));
    }

    private static Metric sum(String field) {
        return new Metric(MetricOp.SUM, Optional.of(field), Optional.empty(), Optional.empty());
    }

    private static FilterNode eq(String field, Literal value) {
        return new FilterNode.Compare(CompareOp.EQ, field, value);
    }

    @Test
    void counterWidgetUsesTheCounterRollup() {
        // M-DD5(ddos.traffic_inout): 범위(category·device_type) + 합계 행 거르기 + 방향 × 프로토콜 1분 시계열(F11).
        TimeRange hour = TimeRange.of(Instant.parse("2026-12-05T01:00:00Z"), Instant.parse("2026-12-05T02:00:00Z"));
        Optional<FilterNode> filter = Optional.of(new FilterNode.And(List.of(
                eq("category", Literal.ofString("metrics")), eq("device_type", Literal.ofInt64(3)),
                eq("summary", Literal.ofBool(true)), eq("stat_ip_version", Literal.ofString("all")),
                eq("outcome", Literal.ofString("rx")))));
        assertEquals(Optional.of("rollup_counter_1m"), ENGINE.rollupTableFor(new AggregationQuery(Optional.empty(), hour,
                filter, new Aggregation.TimeSeries(dev.clipsplatform.data.query.ir.Interval.parse("1m"),
                        List.of(sum("bytes"), sum("pkts")), List.of("stat_direction", "proto"), Optional.of(16)))));
        // M-DD6: 존별(summary = false) 합. 모듈로 갈라도 롤업 차원이다.
        assertEquals(Optional.of("rollup_counter_1h"), ENGINE.rollupTableFor(new AggregationQuery(Optional.empty(), hour,
                Optional.of(new FilterNode.And(List.of(eq("category", Literal.ofString("metrics")),
                        eq("summary", Literal.ofBool(false))))),
                new Aggregation.GroupBy(List.of("stat_zone", "module_id"), List.of(sum("bytes")), List.of(), 100))));
    }

    @Test
    void counterRollupDoesNotAnswerWhatItDoesNotKeep() {
        // 인터페이스는 롤업 차원이 아니다(행 수, F11) — 원본에서 답한다.
        assertEquals(Optional.empty(), ENGINE.rollupTableFor(new AggregationQuery(Optional.empty(), DAYS,
                category("metrics"), new Aggregation.GroupBy(List.of("interface_name"), List.of(sum("bytes")),
                        List.of(), 100))));
        // 카운터 롤업은 metrics만 원천이다. 카테고리를 고르지 않은 질의는 이벤트 롤업으로 간다.
        assertEquals(Optional.of("rollup_stats_1d"), choose(DAYS, List.of("proto"), sum("bytes")));
    }

    @Test
    void categoryQueriesNeverUseARollupWithoutCategory() {
        // device_types(원천 넷, 카테고리 칸 없음)는 카테고리로 묶거나 거를 수 없다 — stats가 답한다.
        assertEquals(Optional.of("rollup_stats_1d"), choose(DAYS, List.of("category"), Metric.count()));
        // 카테고리 하나로 좁히면 그 카테고리만 원천인 작은 롤업(threat)이 답한다 — device_types는 원천이 넷이라 못 좁힌다.
        assertEquals(Optional.of("rollup_threat_1d"), ENGINE.rollupTableFor(new AggregationQuery(Optional.empty(), DAYS,
                category("threat"), new Aggregation.GroupBy(List.of("device_type"), List.of(Metric.count()), List.of(),
                        1000))));
    }

    @Test
    void threatZoneQueryUsesTheThreatRollup() {
        // M-DD4 탐지 쪽(ddos.zone_detections, A12): group_by(threat_zone, action), category = threat.
        assertEquals(Optional.of("rollup_threat_1d"), ENGINE.rollupTableFor(new AggregationQuery(Optional.empty(), DAYS,
                category("threat"), new Aggregation.GroupBy(List.of("threat_zone", "action"), List.of(Metric.count()),
                        List.of(), 100))));
    }
}
