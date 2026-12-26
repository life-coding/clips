package dev.clipsplatform.app.visibility.report;

// 보고서 통합 테스트(작업 H38 할 일 5): 공유 PostgreSQL(deploy/compose)의 clips_h38 — visibility(보고서)·platform(작업·감사)·
// data(알람) 스키마를 지우고 만든다. 실제 작업 실행기·실제 알람 모듈(시스템 알람 sys.report_failure)·가짜 질의(테스트 결과)·
// 가짜 채널 메일(보낸 것 기록)로 끝에서 끝을 본다:
//  ① 수시 생성 → PDF·xlsx 파일 → 받기(Content-Disposition) — 읽기 관리자는 만들기·받기 403(RP-D8). R2: 장비 유형 탭 보고서도
//  ② 예약 실행: 때가 되면 한 번만(멱등), 메일 첨부, 다음 실행 시각, 감사(RP-D8)
//  ③ 놓친 실행 24시간 넘김 → 건너뜀
//  ④ 실패 → 5분 뒤 한 번 다시 → 끝내 실패: 소유자 메일 + 시스템 알람(RP-R9), 다음 성공에 알람 해소
//  ⑤ 첨부 상한 → 링크만(RP-D5), 다시 보내기 감사

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.alerting.Alerting;
import dev.clipsplatform.data.alerting.BuiltinRules;
import dev.clipsplatform.data.alerting.ConsoleChannel;
import dev.clipsplatform.data.alerting.OperatorDirectory;
import dev.clipsplatform.data.alerting.SecretBox;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.platform.audit.AuditLog;
import dev.clipsplatform.platform.audit.AuditSchema;
import dev.clipsplatform.platform.job.JobAuditSink;
import dev.clipsplatform.platform.job.JobExecutor;
import dev.clipsplatform.platform.job.JobSchema;
import dev.clipsplatform.platform.job.JobService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ds.PGSimpleDataSource;

@Tag("postgres")
class ReportsIT {

    /**
     * 이 작업의 DB. 다른 이름이면 스키마를 지우지 않고 멈춘다(다른 흐름의 DB를 지우지 않는다 — AGENTS.md §6). 수정 작업마다
     * {@code REPORT_IT_DATABASE}로 자기 DB를 줄 수 있다.
     */
    static final String DATABASE = System.getenv().getOrDefault("REPORT_IT_DATABASE", "clips_h38");

    private static final String RULES = "{\"version\":\"v0\",\"id\":\"sys.report_failure\",\"rule_version\":1,"
            + "\"kind\":\"health\",\"title\":\"보고서 생성 실패\",\"applies_to\":\"*\",\"scope\":\"report\","
            + "\"health\":{\"check\":\"report.failure\"},\"suppress\":\"15m\",\"severity\":\"medium\","
            + "\"auto_resolve\":true,\"default_enabled\":true}";
    private static final String DELIVERY_RULE = "{\"version\":\"v0\",\"id\":\"sys.report_delivery_failure\","
            + "\"rule_version\":1,\"kind\":\"health\",\"title\":\"보고서 발송 실패\",\"applies_to\":\"*\","
            + "\"scope\":\"report\",\"health\":{\"check\":\"report.delivery_failure\"},\"suppress\":\"15m\","
            + "\"severity\":\"medium\",\"auto_resolve\":true,\"default_enabled\":true}";

    private static final ReportActor ADMIN = new ReportActor(0, "u-admin", Optional.of("관리자"),
            Optional.of("owner@example.test"), true);
    private static final ReportActor READER = new ReportActor(0, "u-reader", Optional.of("읽기"), Optional.empty(), false);

    @TempDir
    Path dir;

    private DataSource dataSource;
    private MutableClock clock;
    private Alerting alerting;
    private JobService jobService;
    private JobExecutor executor;
    private ReportMailerTest.FakeMail mail;
    private final AtomicBoolean failQueries = new AtomicBoolean();
    private Reports reports;

    @BeforeEach
    void open() throws SQLException {
        dataSource = fresh();
        // 월요일 09:00 KST 예약의 앞: 2026-12-27(일) 12:00 KST.
        clock = new MutableClock(Instant.parse("2026-12-27T03:00:00Z"));
        alerting = Alerting.start(dataSource, new AuditLog(dataSource), new Alerting.Settings(
                BuiltinRules.parse(List.of(RULES, DELIVERY_RULE)), SecretBox.ephemeral(), ConsoleChannel.NONE,
                OperatorDirectory.development(), Optional.empty()), clock);
        jobService = new JobService(dataSource, JobAuditSink.none());
        mail = new ReportMailerTest.FakeMail();
        reports = reports(ReportSettings.DEFAULT_MAX_ATTACHMENT_BYTES);
        executor = new JobExecutor(jobService, 2);
        for (var handler : reports.handlers()) {
            executor.register(handler, 1);
        }
        executor.start(Duration.ofMillis(50));
    }

    private Reports reports(long attachmentMax) {
        ReportSettings d = ReportSettings.defaults(dir, ZoneId.of("Asia/Seoul"), Optional.of("https://console.example.test"));
        ReportSettings settings = new ReportSettings(d.dir(), d.zone(), d.publicUrl(), d.keepFiles(), d.maxStoreBytes(),
                attachmentMax, d.queryTimeout(), d.maxParallelQueries(), d.jobTimeout(), d.retryDelay(),
                d.missedRunLimit(), d.renderLimits());
        WidgetRunner.Stats stats = ir -> {
            if (failQueries.get()) {
                throw new dev.clipsplatform.data.query.QueryException("urn:problem:data.query.query-timeout", "시험 실패");
            }
            return ReportFixture.sample(ir);
        };
        return new Reports(dataSource, ReportFixture.BOARDS::board, (tenant, run) -> stats, ReportFixture.labels(), mail,
                ignored -> { }, List.of(Duration.ZERO, Duration.ZERO, Duration.ZERO), alerting::reportAlarm, jobService,
                new AuditLog(dataSource), settings, clock);
    }

    @AfterEach
    void close() {
        executor.close();
        alerting.close();
    }

    static DataSource fresh() throws SQLException {
        String user = System.getenv("POSTGRES_USER");
        String password = System.getenv("POSTGRES_PASSWORD");
        if (user == null || password == null) {
            throw new IllegalStateException("POSTGRES_USER·POSTGRES_PASSWORD 환경 변수가 없다 (deploy/compose/README.md)");
        }
        PGSimpleDataSource source = new PGSimpleDataSource();
        source.setUrl("jdbc:postgresql://127.0.0.1:15432/" + DATABASE);
        source.setUser(user);
        source.setPassword(password);
        try (Connection connection = source.getConnection(); Statement statement = connection.createStatement()) {
            if (!DATABASE.equals(connection.getCatalog())) {
                throw new IllegalStateException("통합 테스트는 " + DATABASE + "에만 붙는다: " + connection.getCatalog());
            }
            statement.execute("DROP SCHEMA IF EXISTS visibility CASCADE");
            statement.execute("DROP SCHEMA IF EXISTS platform CASCADE");
            statement.execute("DROP SCHEMA IF EXISTS data CASCADE");
        }
        AuditSchema.migrate(source);
        JobSchema.migrate(source);
        ReportSchema.migrate(source);
        return source;
    }

    // ------------------------------------------------------------------ ①

    @Test
    @DisplayName("수시 생성 → PDF·xlsx → 받기. 읽기 관리자는 보기만(RP-D8)")
    void manualRun() throws Exception {
        String body = "{\"template_id\":\"report.summary\",\"from\":\"2026-12-20T15:00:00Z\",\"to\":\"2026-12-27T15:00:00Z\","
                + "\"formats\":[\"pdf\",\"xlsx\"]}";
        assertEquals(403, call("POST", "/api/v1/reports/runs", body, READER).status(), "읽기 관리자는 만들지 못한다");
        reports.api().useUserNames((tenantId, userId) -> "u-admin".equals(userId) ? Optional.of("관리자 지금 이름")
                : Optional.empty());
        ReportApi.Response created = call("POST", "/api/v1/reports/runs", body, ADMIN);
        assertEquals(202, created.status(), created.body());
        String runId = Js.text(Js.object(json(created), "run"), "id").orElseThrow();
        JsonObject run = waitDone(runId);
        // 이력의 "만든 주체"는 계정 이름으로 보인다(reports.yaml trigger.user_name — R3 검토 수정 FX4).
        assertEquals("관리자 지금 이름", Js.text(Js.object(run, "trigger"), "user_name").orElseThrow(), run.toJson());
        assertEquals("succeeded", Js.text(run, "state").orElseThrow(), run.toJson());
        assertEquals("Asia/Seoul", Js.text(run, "time_zone").orElseThrow());
        assertEquals("2026-12-13T15:00:00Z", Js.text(run, "compare_from").orElseThrow(), "달력 주 비교(RP-D4)");
        assertEquals(2, Js.array(run, "files").size());

        assertEquals(200, call("GET", "/api/v1/reports/runs/" + runId + "/files/pdf", "", READER).status(),
                "읽기 관리자도 만들어진 보고서를 받는다(access.md §4.2 view)");
        assertEquals(200, call("GET", "/api/v1/reports/runs", "", READER).status(), "이력 보기는 된다");
        ReportApi.Response file = call("GET", "/api/v1/reports/runs/" + runId + "/files/pdf", "", ADMIN);
        assertEquals(200, file.status());
        assertTrue(file.headers().get("Content-Disposition").startsWith("attachment; filename=\"report.pdf\"; filename*=UTF-8''"));
        try (PDDocument pdf = Loader.loadPDF(Files.readAllBytes(file.file().orElseThrow()))) {
            String text = new PDFTextStripper().getText(pdf);
            assertTrue(text.contains("보안 요약") && text.contains("한글공격"), "한글이 글자로 들어 있다");
        }
        assertTrue(Files.size(file.file().get()) == file.fileLength());
        assertEquals(400, call("GET", "/api/v1/reports/runs/" + runId + "/files/doc", "", ADMIN).status(), "모르는 형식");
        ReportApi.Response bad = call("POST", "/api/v1/reports/runs", body.replace("2026-12-20", "2026-08-01"), ADMIN);
        assertEquals(422, bad.status(), "max_range(90d)를 넘는다");
        assertTrue(bad.body().contains("app.report.run-rejected"));
    }

    @Test
    @DisplayName("장비 유형 탭 보고서(R2: 방화벽·IPS·DDoS)도 수시 생성 → 모든 항목 성공 → PDF·xlsx 받기")
    void manualRunTypeTabs() throws Exception {
        for (String templateId : List.of("report.firewall", "report.ips", "report.ddos")) {
            String body = "{\"template_id\":\"" + templateId + "\",\"from\":\"2026-12-20T15:00:00Z\","
                    + "\"to\":\"2026-12-27T15:00:00Z\",\"formats\":[\"pdf\",\"xlsx\"]}";
            ReportApi.Response created = call("POST", "/api/v1/reports/runs", body, ADMIN);
            assertEquals(202, created.status(), templateId + ": " + created.body());
            String runId = Js.text(Js.object(json(created), "run"), "id").orElseThrow();
            JsonObject run = waitDone(runId);
            // partially_succeeded가 아니다 — 보고서 해석기가 탭의 모든 위젯을 그렸다.
            assertEquals("succeeded", Js.text(run, "state").orElseThrow(), templateId + ": " + run.toJson());
            ReportTemplates.Template template = ReportFixture.templates().find(templateId, ReportFixture.TENANT)
                    .orElseThrow();
            ReportApi.Response pdf = call("GET", "/api/v1/reports/runs/" + runId + "/files/pdf", "", ADMIN);
            assertEquals(200, pdf.status());
            try (PDDocument document = Loader.loadPDF(Files.readAllBytes(pdf.file().orElseThrow()))) {
                String text = new PDFTextStripper().getText(document);
                assertTrue(text.contains(template.title()), templateId + " 제목");
            }
            ReportApi.Response xlsx = call("GET", "/api/v1/reports/runs/" + runId + "/files/xlsx", "", ADMIN);
            assertEquals(200, xlsx.status());
            try (var zip = new java.util.zip.ZipFile(xlsx.file().orElseThrow().toFile())) {
                long sheets = java.util.Collections.list(zip.entries()).stream()
                        .filter(entry -> entry.getName().startsWith("xl/worksheets/sheet")).count();
                assertEquals(1 + template.widgets().size(), sheets, templateId + ": 조건 + 항목마다 시트");
            }
        }
    }

    // ------------------------------------------------------------------ ②③

    @Test
    @DisplayName("예약: 때가 되면 한 번만, 지난주 기간·첨부 메일·다음 실행, 감사에 받는 사람")
    void scheduleRunsOnce() throws Exception {
        String scheduleId = createSchedule();
        assertEquals(1, auditCount("reports:schedule:write"), "예약 만들기 감사(RP-D8)");
        JsonObject schedule = json(call("GET", "/api/v1/reports/schedules/" + scheduleId, "", READER));
        assertEquals("2026-12-28T00:00:00Z", Js.text(schedule, "next_run_at").orElseThrow(), "월 09:00 KST");

        clock.set(Instant.parse("2026-12-28T00:01:00Z"));
        reports.runSchedules(clock.instant());
        reports.runSchedules(clock.instant());
        List<ReportStore.Run> runs = new ReportStore(dataSource).listRuns(0, Optional.of(scheduleId), List.of(),
                Optional.empty(), 10);
        assertEquals(1, runs.size(), "같은 예약·같은 기간은 한 번(RP-N8)");
        assertEquals(Instant.parse("2026-12-20T15:00:00Z"), runs.get(0).from(), "지난주 월 0시 KST");
        JsonObject run = waitDone(runs.get(0).id());
        assertEquals("succeeded", Js.text(run, "state").orElseThrow(), run.toJson());
        assertEquals(1, mail.sent.size());
        assertEquals(List.of("lead@example.test", "cto@example.test"), mail.sent.get(0).recipients());
        assertEquals(2, mail.sent.get(0).attachments().size(), "PDF·xlsx 첨부");
        assertEquals("[보안 요약] 2026-12-21 ~ 2026-12-27", mail.sent.get(0).subject());
        assertEquals(2, Js.array(run, "deliveries").size(), "받는 사람별 결과");
        JsonObject after = json(call("GET", "/api/v1/reports/schedules/" + scheduleId, "", READER));
        assertEquals("2027-01-04T00:00:00Z", Js.text(after, "next_run_at").orElseThrow());
        assertEquals(runs.get(0).id(), Js.text(Js.object(after, "last_run"), "id").orElseThrow());
    }

    @Test
    @DisplayName("놓친 실행이 24시간 넘게 늦었으면 건너뜀 줄만 남긴다(RP-R4)")
    void missedRunSkipped() throws Exception {
        String scheduleId = createSchedule();
        clock.set(Instant.parse("2026-12-29T01:00:00Z"));
        reports.runSchedules(clock.instant());
        ReportStore.Run run = new ReportStore(dataSource).listRuns(0, Optional.of(scheduleId), List.of(), Optional.empty(),
                10).get(0);
        assertEquals("skipped", run.state());
        assertTrue(run.reason().orElseThrow().startsWith("건너뜀(서버 정지)"));
        assertTrue(mail.sent.isEmpty());
    }

    // ------------------------------------------------------------------ ④

    @Test
    @DisplayName("생성 실패 → 5분 뒤 한 번 다시 → 끝내 실패: 소유자 메일 + 시스템 알람, 다음 성공에 해소(RP-R9)")
    void failureNotifies() throws Exception {
        String scheduleId = createSchedule();
        failQueries.set(true);
        clock.set(Instant.parse("2026-12-28T00:01:00Z"));
        reports.runSchedules(clock.instant());
        String runId = new ReportStore(dataSource).listRuns(0, Optional.of(scheduleId), List.of(), Optional.empty(), 10)
                .get(0).id();
        JsonObject first = waitDone(runId);
        assertEquals("failed", Js.text(first, "state").orElseThrow());
        assertEquals("2026-12-28T00:06:00Z", Js.text(first, "retry_at").orElseThrow(), "5분 뒤 다시");
        assertTrue(Js.text(first, "reason").orElseThrow().contains("질의 시간 초과"), first.toJson());
        assertEquals(0, openAlarms(), "첫 실패에는 알람이 없다");
        assertTrue(mail.sent.isEmpty());

        clock.set(Instant.parse("2026-12-28T00:06:30Z"));
        reports.runRetries(clock.instant());
        JsonObject second = waitDone(runId);
        assertEquals("failed", Js.text(second, "state").orElseThrow());
        assertTrue(second.find("retry_at").orElseThrow() instanceof dev.clipsplatform.data.query.json.JsonNull);
        assertEquals(1, openAlarms(), "끝내 실패 → 시스템 알람 sys.report_failure");
        assertEquals(1, mail.sent.size());
        assertEquals(List.of("owner@example.test"), mail.sent.get(0).recipients(), "소유자에게만(RP-D10)");
        assertTrue(mail.sent.get(0).subject().startsWith("[보고서 생성 실패]"));

        // 다시 시도(사람) → 성공 → 알람 해소.
        failQueries.set(false);
        ReportApi.Response retried = call("POST", "/api/v1/reports/runs/" + runId + "/retry", "", ADMIN);
        assertEquals(202, retried.status(), retried.body());
        String retryId = Js.text(Js.object(json(retried), "run"), "id").orElseThrow();
        assertEquals("succeeded", Js.text(waitDone(retryId), "state").orElseThrow());
        assertEquals(0, openAlarms(), "같은 예약의 성공이 알람을 해소한다");
        assertEquals(409, call("POST", "/api/v1/reports/runs/" + retryId + "/retry", "", ADMIN).status());
    }

    // ------------------------------------------------------------------ ⑤

    @Test
    @DisplayName("첨부 합계가 상한을 넘으면 링크만, 다시 보내기는 감사에 받는 사람")
    void attachmentCapAndRedelivery() throws Exception {
        executor.close();
        reports = reports(1024);
        executor = new JobExecutor(jobService, 2);
        for (var handler : reports.handlers()) {
            executor.register(handler, 1);
        }
        executor.start(Duration.ofMillis(50));
        String scheduleId = createSchedule();
        ReportApi.Response test = call("POST", "/api/v1/reports/schedules/" + scheduleId + "/test", "", ADMIN);
        assertEquals(202, test.status(), test.body());
        String runId = Js.text(Js.object(json(test), "run"), "id").orElseThrow();
        JsonObject run = waitDone(runId);
        assertEquals("succeeded", Js.text(run, "state").orElseThrow(), run.toJson());
        assertTrue(mail.sent.get(0).attachments().isEmpty(), "상한 1 KiB를 넘어 첨부하지 않았다");
        assertTrue(mail.sent.get(0).text().contains("https://console.example.test/#/report/history?run=" + runId));
        assertFalse(((dev.clipsplatform.data.query.json.JsonBool) ((JsonObject) Js.array(run, "deliveries").get(0))
                .find("attached").orElseThrow()).value());

        ReportApi.Response again = call("POST", "/api/v1/reports/runs/" + runId + "/deliveries",
                "{\"channel_id\":\"mail1\",\"recipients\":[\"auditor@example.test\"]}", ADMIN);
        assertEquals(202, again.status(), again.body());
        assertEquals(1, auditCount("reports:delivery:send"));
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        // 첫 발송이 받는 사람 둘(2줄) — 다시 보내기 한 줄이 더해지기를 기다린다.
        while (Js.array(json(call("GET", "/api/v1/reports/runs/" + runId, "", READER)), "deliveries").size() < 3) {
            assertTrue(System.nanoTime() < deadline, "다시 보내기가 끝나지 않았다");
            Thread.sleep(50);
        }
        assertEquals(List.of("auditor@example.test"), mail.sent.get(1).recipients());
        assertEquals(422, call("POST", "/api/v1/reports/runs/" + runId + "/deliveries",
                "{\"channel_id\":\"mail1\",\"recipients\":[\"not-an-address\"]}", ADMIN).status());
    }

    // ------------------------------------------------------------------ 도우미

    private String createSchedule() throws Exception {
        String body = "{\"name\":\"주간 보안 요약\",\"template_id\":\"report.summary\",\"cadence\":{\"kind\":\"weekly\","
                + "\"weekday\":1,\"time\":\"09:00\"},\"formats\":[\"pdf\",\"xlsx\"],\"channel_id\":\"mail1\","
                + "\"recipients\":[\"lead@example.test\",\"cto@example.test\"],\"enabled\":true}";
        assertEquals(403, call("POST", "/api/v1/reports/schedules", body, READER).status());
        ReportApi.Response response = call("POST", "/api/v1/reports/schedules", body, ADMIN);
        assertEquals(201, response.status(), response.body());
        return Js.text(json(response), "id").orElseThrow();
    }

    private ReportApi.Response call(String method, String path, String body, ReportActor actor) {
        return reports.api().handle(method, path, Map.of(), Optional.empty(), body, actor);
    }

    private static JsonObject json(ReportApi.Response response) throws Exception {
        return (JsonObject) Json.parse(response.body());
    }

    private JsonObject waitDone(String runId) throws Exception {
        Set<String> terminal = Set.of("succeeded", "partially_succeeded", "failed", "skipped");
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        AtomicReference<JsonObject> last = new AtomicReference<>();
        while (System.nanoTime() < deadline) {
            JsonObject run = json(call("GET", "/api/v1/reports/runs/" + runId, "", READER));
            last.set(run);
            String state = Js.text(run, "state").orElseThrow();
            Optional<String> jobId = Js.text(run, "job_id");
            boolean jobDone = jobId.isEmpty() || jobService.get(0, jobId.get()).map(job -> job.state().finished())
                    .orElse(true);
            if (terminal.contains(state) && jobDone) {
                return run;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("실행이 끝나지 않았다: " + last.get());
    }

    private int auditCount(String action) throws SQLException {
        try (Connection connection = dataSource.getConnection(); PreparedStatement statement = connection.prepareStatement(
                "SELECT count(*) FROM platform.audit_outbox WHERE action = ?")) {
            statement.setString(1, action);
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        }
    }

    private int openAlarms() throws SQLException {
        try (Connection connection = dataSource.getConnection(); PreparedStatement statement = connection.prepareStatement(
                "SELECT count(*) FROM data.alert WHERE rule_id = 'sys.report_failure' AND scope_type = 'report'"
                        + " AND condition_state = 'active'")) {
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        }
    }

    /** 손으로 돌리는 시계. */
    static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now;

        MutableClock(Instant start) {
            this.now = new AtomicReference<>(start);
        }

        void set(Instant instant) {
            now.set(instant);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    }
}
