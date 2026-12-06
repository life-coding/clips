package dev.clipsplatform.data.store.clickhouse.query;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.clipsplatform.data.query.ir.Aggregation;
import dev.clipsplatform.data.query.ir.AggregationQuery;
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
}
