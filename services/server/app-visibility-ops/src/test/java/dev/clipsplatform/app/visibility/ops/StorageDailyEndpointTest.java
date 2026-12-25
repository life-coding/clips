package dev.clipsplatform.app.visibility.ops;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 일별 저장 사용량(H39, ST-K6): 빈 날은 0, 평균·최대는 끝난 날만(오늘 제외). */
class StorageDailyEndpointTest {

    @Test
    void fillsEmptyDaysAndExcludesTodayFromAverageAndMax() {
        LocalDate today = LocalDate.parse("2026-12-26");
        StorageUsage.Measured measured = new StorageUsage.Measured(List.of(
                new StorageUsage.Day(LocalDate.parse("2026-12-24"), 300, 3),
                new StorageUsage.Day(LocalDate.parse("2026-12-25"), 100, 1),
                new StorageUsage.Day(today, 999, 9)), 50);
        JsonObject body = StorageDailyEndpoint.body(measured, today.minusDays(3), today,
                Instant.parse("2026-12-26T05:00:00Z"));
        JsonArray days = (JsonArray) body.find("days").orElseThrow();
        assertEquals(4, days.size(), "창의 날마다 한 줄");
        assertEquals(0L, ((JsonNumber) ((JsonObject) days.get(0)).find("bytes").orElseThrow()).longValue(), "빈 날은 0");
        assertEquals(400.0 / 3, ((JsonNumber) body.find("average_bytes").orElseThrow()).doubleValue(), 1e-9,
                "끝난 날 3일(0·300·100)의 평균 — 오늘(999)은 뺀다");
        assertEquals(300L, ((JsonNumber) body.find("max_bytes").orElseThrow()).longValue());
        assertEquals("2026-12-24", ((JsonString) body.find("max_day").orElseThrow()).value());
        assertEquals(50L, ((JsonNumber) body.find("rollup_bytes").orElseThrow()).longValue());
    }

    @Test
    void onlyTodayHasNoAverage() {
        LocalDate today = LocalDate.parse("2026-12-26");
        JsonObject body = StorageDailyEndpoint.body(new StorageUsage.Measured(List.of(), 0), today, today,
                Instant.parse("2026-12-26T05:00:00Z"));
        assertTrue(body.toJson().contains("\"average_bytes\":null"), body.toJson());
    }
}
