package dev.clipsplatform.data.alerting;

// 7일 미리보기 작업(alerting.md §4.7, AL-D26 — 작업 H33): 억제 창을 적용한 알림 수, 60초 상한을 넘으면 24시간 × 7 환산.

import static dev.clipsplatform.data.alerting.PeriodicFixture.deny;
import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.clipsplatform.data.query.QueryTimeoutException;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.memory.MemoryRecord;
import dev.clipsplatform.platform.job.JobContext;
import dev.clipsplatform.platform.job.JobOutcome;
import dev.clipsplatform.platform.job.JobProgress;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class PreviewJobTest {

    private static final Instant NOW = Instant.parse("2026-12-22T12:00:00Z");

    /** 하루 전부터 3시간마다 한 번씩 5분 안에 3건 — 5분 창 · 임계 3이면 버킷 8개가 걸린다. */
    private static List<MemoryRecord> bursts(Instant to, int hours) {
        List<MemoryRecord> records = new ArrayList<>();
        for (int hour = 3; hour <= hours; hour += 3) {
            Instant at = to.minus(Duration.ofHours(hour)).plusSeconds(10);
            for (int i = 0; i < 3; i++) {
                records.add(deny("10.0.0.1", 7, at.plusSeconds(i)));
            }
        }
        return records;
    }

    private static JobOutcome run(PreviewJob job) throws Exception {
        return job.run(new JobContext() {
            @Override
            public String jobId() {
                return "j-1";
            }

            @Override
            public long tenantId() {
                return 0;
            }

            @Override
            public String paramsJson() {
                return "{}";
            }

            @Override
            public String createdBy() {
                return "dev";
            }

            @Override
            public int attempt() {
                return 1;
            }

            @Override
            public void reportProgress(JobProgress progress) {
                // 미리보기는 진행률을 쓰지 않는다.
            }

            @Override
            public boolean cancelRequested() {
                return false;
            }
        });
    }

    private static JsonObject result(JobOutcome outcome) throws Exception {
        return (JsonObject) Json.parse(outcome.resultJson().orElseThrow());
    }

    @Test
    void countsNotificationsWithSuppressWindow() throws Exception {
        // 억제 창 4시간: 3시간 간격으로 걸린 8개 버킷은 서로 이어져 알림 1번이다. 억제 창 1시간이면 8번.
        PeriodicEvaluator.Queries queries = PeriodicFixture.queries(PeriodicFixture.executor(bursts(NOW, 24)));
        AlertingFixture.MutableClock clock = new AlertingFixture.MutableClock(NOW);
        RuleDefinition long4h = PeriodicFixture.thresholdRule("draft", 1, "5m", 3, List.of("src_ip"), "tenant", "4h");
        JsonObject grouped = result(run(new PreviewJob((tenant, spec) -> long4h, queries, clock)));
        assertEquals(1L, Fields.integer(grouped, "notifications_total").orElseThrow());
        assertEquals(8L, Fields.integer(grouped, "firings_total").orElseThrow());
        assertEquals(false, Fields.bool(grouped, "extrapolated").orElseThrow());
        assertEquals(true, Fields.bool(grouped, "approximate").orElseThrow());
        assertEquals(7, Fields.array(grouped, "per_day").orElseThrow().size());

        RuleDefinition short1h = PeriodicFixture.thresholdRule("draft", 1, "5m", 3, List.of("src_ip"), "tenant", "1h");
        JsonObject each = result(run(new PreviewJob((tenant, spec) -> short1h, queries, clock)));
        assertEquals(8L, Fields.integer(each, "notifications_total").orElseThrow());
        JsonArray top = Fields.array(each, "top_keys").orElseThrow();
        assertEquals(1, top.size());
        assertEquals(8L, Fields.integer((JsonObject) top.get(0), "notifications").orElseThrow());
    }

    @Test
    void extrapolatesLastDayWhenSevenDaysTimeOut() throws Exception {
        // 7일 질의가 시간 상한에 걸린다(AL-D26) → 24시간을 세서 × 7.
        PeriodicEvaluator.Queries memory = PeriodicFixture.queries(PeriodicFixture.executor(bursts(NOW, 24)));
        AtomicInteger calls = new AtomicInteger();
        PeriodicEvaluator.Queries slowFirst = (tenantId, query, timeout) -> {
            if (calls.getAndIncrement() == 0) {
                throw new QueryTimeoutException("7일 집계가 상한을 넘었다");
            }
            return memory.aggregate(tenantId, query, timeout);
        };
        RuleDefinition rule = PeriodicFixture.thresholdRule("draft", 1, "5m", 3, List.of("src_ip"), "tenant", "1h");
        JsonObject result = result(run(new PreviewJob((tenant, spec) -> rule, slowFirst,
                new AlertingFixture.MutableClock(NOW))));
        assertEquals(true, Fields.bool(result, "extrapolated").orElseThrow());
        assertEquals(8L * 7, Fields.integer(result, "notifications_total").orElseThrow());
        JsonObject range = Fields.object(result, "evaluated_range").orElseThrow();
        assertEquals(NOW.minus(Duration.ofDays(1)).toString(), Fields.text(range, "from").orElseThrow());
        // 환산이면 하루 값을 7일에 같게 둔다.
        for (Json day : Fields.array(result, "per_day").orElseThrow().items()) {
            assertEquals(8L, Fields.integer((JsonObject) day, "notifications").orElseThrow());
        }
        assertEquals(2, calls.get());
    }
}
