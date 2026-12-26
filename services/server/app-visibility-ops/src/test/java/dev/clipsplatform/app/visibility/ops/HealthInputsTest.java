package dev.clipsplatform.app.visibility.ops;

// 수집 결과 → 상태 평가기 입력(H32). 누적 수 칸(롤업 오류 H39, 보관 기간보다 일찍 지운 날 FX11)이 평가기에 닿는지, 없으면 "모른다"인지 본다.

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.clipsplatform.data.alerting.HealthReading;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

class HealthInputsTest {

    private static final Instant NOW = Instant.parse("2026-12-26T00:00:00Z");

    @Test
    void earlyDeletedDaysReachTheEvaluator() throws Exception {
        HealthReading.ProcessReading with = only(io("{\"store_rollup_errors_total\":2,"
                + "\"store_retention_early_deleted_days_total\":3}"));
        assertEquals(OptionalLong.of(3), with.retentionEarlyDeletedDaysTotal());
        assertEquals(OptionalLong.of(2), with.rollupErrorsTotal());
        // 디스크 상한이 없는 ingest는 null을 낸다 — 0으로 채우지 않는다(모른다).
        HealthReading.ProcessReading unknown = only(io("{\"store_retention_early_deleted_days_total\":null}"));
        assertEquals(OptionalLong.empty(), unknown.retentionEarlyDeletedDaysTotal());
    }

    private static JsonObject io(String io) throws Exception {
        return (JsonObject) Json.parse("{\"io\":" + io + "}");
    }

    private static HealthReading.ProcessReading only(JsonObject metrics) {
        Scrape scrape = new Scrape(new ScrapeTarget("ingest", Optional.empty(), Optional.empty()), Scrape.Status.OK,
                Optional.of(metrics), Optional.of(NOW), Optional.of(0L), Optional.empty());
        HealthReading.ProcessRound round = new HealthInputs(Clock.fixed(NOW, ZoneOffset.UTC))
                .processes(new CollectedSnapshot(1, NOW, JsonObject.builder().build(), "{}", List.of(scrape)));
        assertEquals(1, round.processes().size());
        return round.processes().get(0);
    }
}
