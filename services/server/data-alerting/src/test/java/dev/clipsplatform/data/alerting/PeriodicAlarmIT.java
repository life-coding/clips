package dev.clipsplatform.data.alerting;

// 주기 룰·7일 미리보기·장비 로그 끊김 학습 통합 테스트 (작업 H33). 실제 PostgreSQL(공유 deploy/compose, DB clips_h33만 — AGENTS.md §6)에
// 알람 저장소와 작업 실행기(platform-job)를 올리고, 질의 경로는 메모리 엔진이다(ClickHouse 없이 IR 검증·테넌트 주입은 같은 길).
// 시간에 기대는 곳은 상한 있는 조건 대기다(CI는 Linux).

import static dev.clipsplatform.data.alerting.AlertingFixture.call;
import static dev.clipsplatform.data.alerting.AlertingFixture.json;
import static dev.clipsplatform.data.alerting.PeriodicFixture.deny;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.QueryExecutor;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNull;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.memory.MemoryRecord;
import dev.clipsplatform.platform.job.Job;
import dev.clipsplatform.platform.job.JobAuditSink;
import dev.clipsplatform.platform.job.JobExecutor;
import dev.clipsplatform.platform.job.JobHandler;
import dev.clipsplatform.platform.job.JobService;
import dev.clipsplatform.platform.job.JobState;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("postgres")
class PeriodicAlarmIT {

    static final String DATABASE = "clips_h33";

    /** 조건 대기 상한. 작업 실행기 폴링(100ms) + 평가 박자(1초)가 여러 번 돌 시간. */
    private static final Duration WAIT = Duration.ofSeconds(30);

    private DataSource dataSource;
    private Alerting alerting;
    private JobExecutor executor;

    @BeforeEach
    void open() throws Exception {
        dataSource = AlertingFixture.fresh(DATABASE);
        alerting = AlertingFixture.open(dataSource, Clock.systemUTC(), ConsoleChannel.NONE);
    }

    @AfterEach
    void close() {
        if (alerting != null) {
            alerting.stopPeriodic();
        }
        if (executor != null) {
            executor.close();
        }
        if (alerting != null) {
            alerting.close();
        }
    }

    /** 작업 실행기를 띄우고 주기 룰·미리보기를 잇는다(bootstrap AlertingAssembly.startJobs와 같은 순서). */
    private JobService startJobs(List<MemoryRecord> records) {
        JobService jobs = new JobService(dataSource, JobAuditSink.none());
        QueryExecutor queries = PeriodicFixture.executor(records);
        executor = new JobExecutor(jobs, 2);
        for (JobHandler handler : alerting.attachJobs(jobs, queries, Optional::empty)) {
            executor.register(handler, 1);
        }
        PeriodicJob.ensureScheduled(jobs);
        executor.start(Duration.ofMillis(100));
        return jobs;
    }

    private static String periodicRule(String evaluateEvery) {
        // 창 20분 → 실시간 룰 조건(≤ 15분) 밖이라 주기 룰이 된다(AL-D22).
        return "{\"title\":\"주기 대량 차단\",\"applies_to\":\"*\",\"scope\":\"tenant\",\"severity\":\"high\","
                + "\"filter\":{\"op\":\"eq\",\"field\":\"action\",\"value\":{\"type\":\"string\",\"value\":\"deny\"}},"
                + "\"threshold\":{\"window\":\"20m\",\"count_gte\":3},\"group_by\":[\"src_ip\"],"
                + "\"evaluate_every\":\"" + evaluateEvery + "\"}";
    }

    @Test
    void periodicRuleFiresThroughJobAndPreviewRunsAsJob() throws Exception {
        Instant now = Instant.now();
        List<MemoryRecord> records = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            records.add(deny("10.0.0.1", 7, now.minusSeconds(60)));
        }
        records.add(deny("10.0.0.2", 7, now.minusSeconds(60)));
        JobService jobs = startJobs(records);

        // 간격 하한 10초(alerting.md §4.2.4 #6).
        assertEquals(422, call(alerting, "POST", "/api/v1/alert-rules", periodicRule("5s")).status());
        AlertingApi.Response created = call(alerting, "POST", "/api/v1/alert-rules", periodicRule("10s"));
        assertEquals(201, created.status(), created.body());
        assertEquals("periodic", Fields.text(json(created), "kind").orElseThrow());
        String ruleId = Fields.text(json(created), "id").orElseThrow();

        // 작업 실행기가 주기 룰 작업을 집어 평가한다 → 10.0.0.1만 임계(3건)를 넘어 알람 하나.
        waitFor(() -> alerts(ruleId).size() == 1);
        JsonObject alert = alerts(ruleId).get(0);
        assertEquals("periodic", Fields.text(alert, "kind").orElseThrow());
        assertEquals(3L, Fields.integer(alert, "count").orElseThrow());
        assertEquals(1L, Fields.integer(alert, "fire_count").orElseThrow());
        assertEquals("10.0.0.1", Fields.text((JsonObject) Fields.array(alert, "group_values").orElseThrow().get(0),
                "value").orElseThrow());

        // 주기 룰 작업은 하나만 — 다시 불러도 새로 만들지 않는다.
        PeriodicJob.ensureScheduled(jobs);
        assertEquals(1, jobs.list(0, Optional.of(PeriodicJob.KIND), List.of(JobState.PENDING, JobState.RUNNING), 10)
                .size());

        // 7일 미리보기: 202 + 작업 → 결과(AlertRulePreviewResult).
        AlertingApi.Response preview = call(alerting, "POST", "/api/v1/alert-rules/preview",
                "{\"rule\":" + periodicRule("10s") + ",\"days\":7}");
        assertEquals(202, preview.status(), preview.body());
        String jobId = Fields.text(json(preview), "id").orElseThrow();
        assertEquals("/api/v1/jobs/" + jobId, preview.headers().get("Location"));
        waitFor(() -> jobs.get(0, jobId).map(Job::state).filter(JobState.SUCCEEDED::equals).isPresent());
        JsonObject result = (JsonObject) Json.parse(jobs.get(0, jobId).orElseThrow().resultJson().orElseThrow());
        assertEquals(1L, Fields.integer(result, "notifications_total").orElseThrow());
        assertEquals(false, Fields.bool(result, "extrapolated").orElseThrow());
        assertEquals("periodic", Fields.text(result, "kind").orElseThrow());

        // 미리보기 거절: 모르는 칸 400, days는 7만, 시계열 차원 3개 이상 422.
        assertEquals(400, call(alerting, "POST", "/api/v1/alert-rules/preview", "{\"rule\":"
                + periodicRule("10s") + ",\"extra\":1}").status());
        assertEquals(400, call(alerting, "POST", "/api/v1/alert-rules/preview", "{\"rule\":"
                + periodicRule("10s") + ",\"days\":30}").status());
        AlertingApi.Response wide = call(alerting, "POST", "/api/v1/alert-rules/preview", "{\"rule\":"
                + periodicRule("10s").replace("\"scope\":\"tenant\"", "\"scope\":\"device\"")
                        .replace("[\"src_ip\"]", "[\"src_ip\",\"dst_port\"]") + "}");
        assertEquals(422, wide.status(), wide.body());
    }

    @Test
    void deviceGapLearnsUsualIntervalAfterOneWeek() {
        // 장비 7: 8일 동안 한 시간에 2건 → 평소 간격 30분 → 학습 뒤 임계 max(2 × 30분, 5분) = 1시간.
        // 장비 8: 이틀 전부터만 → 학습 전(1주 미만) → 고정 5분(MO-N4 v2).
        Instant now = Instant.now();
        Instant hour = now.truncatedTo(ChronoUnit.HOURS);
        List<MemoryRecord> records = new ArrayList<>();
        for (int h = 1; h <= 8 * 24; h++) {
            Instant start = hour.minus(Duration.ofHours(h));
            records.add(deny("10.0.0.7", 7, start.plusSeconds(60)));
            records.add(deny("10.0.0.7", 7, start.plusSeconds(1860)));
            if (h <= 48) {
                records.add(deny("10.0.0.8", 8, start.plusSeconds(60)));
            }
        }
        DeviceGapBaselines baselines = new DeviceGapBaselines(dataSource, Clock.systemUTC());
        assertEquals(Duration.ofMinutes(5), baselines.threshold(0, 7, true, Duration.ofMinutes(5), now),
                "학습 전에는 고정 임계");
        assertEquals(2, baselines.learnIfDue(PeriodicFixture.queries(PeriodicFixture.executor(records))));
        // 새 조회 객체는 표를 바로 읽는다(학습은 주기 룰 작업 server, 판정은 server마다 — 표가 잇는다).
        DeviceGapBaselines reader = new DeviceGapBaselines(dataSource, Clock.systemUTC());
        assertEquals(Duration.ofHours(1), reader.threshold(0, 7, true, Duration.ofMinutes(5), now));
        assertEquals(Duration.ofMinutes(5), reader.threshold(0, 8, true, Duration.ofMinutes(5), now));
        assertEquals(Duration.ofMinutes(5), reader.threshold(0, 7, false, Duration.ofMinutes(5), now),
                "learned: false면 고정 임계");
        // 한 시간 안에는 다시 배우지 않는다.
        assertEquals(0, baselines.learnIfDue(PeriodicFixture.queries(PeriodicFixture.executor(records))));
    }

    @Test
    void alertDetailCarriesCautionCountedInEvidenceRange() throws Exception {
        // 근거 구간 = [발동 시각, +1초). 같은 출발지의 허용 2건은 세고, 다른 출발지·구간 밖 허용은 세지 않는다(alerting.yaml AlertCaution).
        Instant at = Instant.now().truncatedTo(ChronoUnit.MILLIS).minusSeconds(60);
        List<MemoryRecord> records = new ArrayList<>();
        records.add(deny("10.0.0.9", 7, at));
        records.add(allow("10.0.0.9", at));
        records.add(allow("10.0.0.9", at.plusMillis(500)));
        records.add(allow("10.0.0.8", at));
        records.add(allow("10.0.0.9", at.minusSeconds(30)));
        startJobs(records);

        AlertingApi.Response fired = AlertingFixture.fire(alerting,
                AlertingFixture.firing("f-caution-1", "fire", "fw.mass_block_same_src", "0", "10.0.0.9", 1000, at),
                AlertingFixture.firing("f-caution-2", "fire", "fw.mass_block_same_src", "0", "10.0.0.7", 1000, at));
        assertEquals(200, fired.status(), fired.body());

        JsonObject detail = json(call(alerting, "GET",
                "/api/v1/alerts/" + AlertingFixture.alertId(fired, 0).orElseThrow(), ""));
        JsonObject caution = Fields.object(detail, "caution").orElseThrow(() -> new AssertionError(detail.toJson()));
        assertEquals("차단 알람인데 같은 출발지에서 허용된 로그 2건이 섞여 있다", Fields.text(caution, "text").orElseThrow());
        assertEquals(2L, Fields.integer(caution, "count").orElseThrow());
        // 묶음 키 값은 필드 타입(ip) 리터럴로 되돌려 센다 — 검색에 그대로 넣을 수 있는 조건이다.
        assertTrue(caution.toJson().contains("{\"type\":\"ip\",\"value\":\"10.0.0.9\"}"), caution.toJson());

        // 허용이 없는 출발지는 보일 조건(≥ 1) 미만이라 빈 칸.
        JsonObject quiet = json(call(alerting, "GET",
                "/api/v1/alerts/" + AlertingFixture.alertId(fired, 1).orElseThrow(), ""));
        assertTrue(quiet.members().get("caution") instanceof JsonNull, quiet.toJson());
    }

    private static MemoryRecord allow(String srcIp, Instant receivedAt) {
        return MemoryRecord.builder(0, 1, receivedAt).recvTime(receivedAt).string("action", "allow")
                .ip("src_ip", srcIp).int64("device_id", 7).build();
    }

    private List<JsonObject> alerts(String ruleId) {
        JsonArray items = Fields.array(json(call(alerting, "GET", "/api/v1/alerts", "")), "alerts").orElseThrow();
        List<JsonObject> found = new ArrayList<>();
        for (Json item : items.items()) {
            JsonObject alert = (JsonObject) item;
            if (Fields.text(alert, "rule_id").filter(ruleId::equals).isPresent()) {
                found.add(alert);
            }
        }
        return found;
    }

    private static void waitFor(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "조건을 " + WAIT + " 안에 만족하지 못했다");
            Thread.sleep(100);
        }
    }
}
