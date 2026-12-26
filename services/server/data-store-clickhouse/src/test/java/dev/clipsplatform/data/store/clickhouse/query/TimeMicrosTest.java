package dev.clipsplatform.data.store.clickhouse.query;

// 시각 → 마이크로초: IR 시각에 연도 상한이 없어도 넘치지 않는다(DateTime64 범위 끝으로 당긴다). ClickHouse 없이 돈다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import org.junit.jupiter.api.Test;

class TimeMicrosTest {

    @Test
    void ordinaryTimeIsExact() {
        assertEquals(1_764_464_400_123_456L, ClickHouseEngine.micros(Instant.parse("2025-11-30T01:00:00.123456Z")));
    }

    @Test
    void farTimesClampInsteadOfOverflowing() {
        long far = ClickHouseEngine.micros(Instant.parse("+300000-01-01T00:00:00Z"));
        assertTrue(far > 0, "넘쳐 음수가 되지 않는다");
        assertEquals(ClickHouseEngine.micros(ClickHouseEngine.MAX_TIME), far);
        assertEquals(ClickHouseEngine.micros(ClickHouseEngine.MIN_TIME),
                ClickHouseEngine.micros(Instant.parse("-300000-01-01T00:00:00Z")));
        assertEquals(ClickHouseEngine.micros(Instant.MAX), far);
    }
}
