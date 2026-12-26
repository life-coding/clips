package dev.clipsplatform.app.visibility.report;

// 보고서 작업 두 종류 (report.md §4.2, RP-R3·R5·R7·R9, RP-N1·N8, ADR-0007):
// - report.generate: 실행 한 줄 → 질의(동시 4) → 문서 → PDF·xlsx(임시 이름 → 이름 바꾸기) → 메일(예약·시험·예약의 다시 시도) → 이력
// - report.deliver: 이미 만든 파일을 이번만 쓸 받는 사람에게(다시 계산하지 않는다)
//
// 재시도: 작업 실행기의 즉시 재시도를 쓰지 않는다(작업 시도 1회). 예약 실행의 "5분 뒤 한 번"(RP-R9)은 이력의 retry_at을 스케줄러가 보고
// 다시 작업을 만든다(ReportScheduling). server가 죽어 끊긴 실행은 스케줄러가 찾아 실패로 적는다(같은 다시 하기 규칙).
// 재실행 안전(RP-N8): 같은 실행이 다시 돌면 파일을 덮어쓰고, 메일은 넘긴 묶음이 있으면 다시 보내지 않는다.
// 보고서가 실패하면 작업도 실패로 끝난다(예외) — 진행률을 보던 화면이 성공으로 읽지 않게. 실패 이유는 사람이 읽는 문장뿐이다.

import dev.clipsplatform.data.alerting.Alerting;
import dev.clipsplatform.data.query.QueryExecutor;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.platform.job.JobContext;
import dev.clipsplatform.platform.job.JobHandler;
import dev.clipsplatform.platform.job.JobOutcome;
import dev.clipsplatform.platform.job.JobProgress;
import dev.clipsplatform.platform.report.PdfRenderer;
import dev.clipsplatform.platform.report.ReportDocument;
import dev.clipsplatform.platform.report.XlsxRenderer;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

/** 작업 핸들러 두 개. 스레드 안전하다. */
final class ReportJobs {

    /** 작업 종류(reports.yaml §1). */
    static final String GENERATE = "report.generate";
    static final String DELIVER = "report.deliver";

    /** 첫 발송 묶음 이름(다시 보내기는 작업 ID). */
    static final String INITIAL_BATCH = "initial";

    private static final System.Logger LOG = System.getLogger(ReportJobs.class.getName());

    /** 시스템 알람 자리(Alerting.reportAlarm). 테스트가 기록기로 바꾼다. */
    @FunctionalInterface
    interface Alarms {
        void set(long tenantId, String ruleId, String scopeId, boolean firing, String memo);
    }

    /** 보고서가 실패했다 — 작업을 실패로 끝내려는 신호. 메시지는 사람이 읽는 이유(비밀·장비 문자열 없음). */
    static final class ReportFailed extends Exception {
        private static final long serialVersionUID = 1L;

        ReportFailed(String reason) {
            super(reason, null, false, false);
        }
    }

    private final ReportStore store;
    private final ReportFiles files;
    private final ReportTemplates templates;
    private final Labels labels;
    private final ReportMailer mailer;
    private final Alarms alarms;
    private final WidgetStatsFactory stats;
    private final ReportSettings settings;
    private final Clock clock;

    /** 실행 하나의 질의 경로를 만든다(테넌트·실행 ID마다). */
    @FunctionalInterface
    interface WidgetStatsFactory {
        WidgetRunner.Stats forRun(long tenantId, String runId);
    }

    ReportJobs(ReportStore store, ReportFiles files, ReportTemplates templates, Labels labels, ReportMailer mailer,
            Alarms alarms, WidgetStatsFactory stats, ReportSettings settings, Clock clock) {
        this.store = store;
        this.files = files;
        this.templates = templates;
        this.labels = labels;
        this.mailer = mailer;
        this.alarms = alarms;
        this.stats = stats;
        this.settings = settings;
        this.clock = clock;
    }

    /** store 소비자 지연(H39). 기본은 "모른다". 조립이 운영 수집기를 연 뒤 바꾼다 — 생성 작업 스레드가 읽는다. */
    private final java.util.concurrent.atomic.AtomicReference<java.util.function.Supplier<Optional<Duration>>> storeLag =
            new java.util.concurrent.atomic.AtomicReference<>(Optional::empty);

    void useDataFreshness(java.util.function.Supplier<Optional<Duration>> supplier) {
        storeLag.set(java.util.Objects.requireNonNull(supplier, "supplier"));
    }

    /** 장비 끊김 기록(H39). 기본은 없음 — 머리에 "읽지 못했다"로 적는다. */
    private final java.util.concurrent.atomic.AtomicReference<Optional<dev.clipsplatform.device.registry.DeviceOutages>>
            outages = new java.util.concurrent.atomic.AtomicReference<>(Optional.empty());

    void useDeviceOutages(dev.clipsplatform.device.registry.DeviceOutages store) {
        outages.set(Optional.of(java.util.Objects.requireNonNull(store, "store")));
    }

    /** 기간 알람 요약(FX12). 기본은 없음 — 그 항목은 "쓸 수 없음"이다. */
    private final java.util.concurrent.atomic.AtomicReference<Optional<Reports.AlertSummarySource>> alertSummaries =
            new java.util.concurrent.atomic.AtomicReference<>(Optional.empty());

    void useAlertSummaries(Reports.AlertSummarySource source) {
        alertSummaries.set(Optional.of(java.util.Objects.requireNonNull(source, "source")));
    }

    /** 실행 계층 질의(QueryStats)로 만든다. */
    static WidgetStatsFactory executorStats(QueryExecutor executor, Duration timeout) {
        return (tenantId, runId) -> new QueryStats(executor, tenantId, "report-" + runId, timeout);
    }

    JobHandler generateHandler() {
        return new JobHandler() {
            @Override
            public String kind() {
                return GENERATE;
            }

            @Override
            public JobOutcome run(JobContext context) throws Exception {
                return generate(context);
            }
        };
    }

    JobHandler deliverHandler() {
        return new JobHandler() {
            @Override
            public String kind() {
                return DELIVER;
            }

            @Override
            public JobOutcome run(JobContext context) throws Exception {
                return deliver(context);
            }
        };
    }

    /** 작업 입력(JSON): {@code {"run_id": ...}}, 다시 보내기면 + {@code channel_id}·{@code recipients}. */
    static String params(String runId, Optional<String> channelId, List<String> recipients) {
        JsonObject.Builder out = JsonObject.builder().put("run_id", runId);
        channelId.ifPresent(id -> out.put("channel_id", id));
        if (!recipients.isEmpty()) {
            out.put("recipients", Js.strings(recipients));
        }
        return out.build().toJson();
    }

    private static JsonObject parse(String params) throws ReportFailed {
        try {
            Json json = Json.parse(params);
            if (json instanceof JsonObject object && Js.text(object, "run_id").isPresent()) {
                return object;
            }
        } catch (JsonParseException e) {
            // 아래에서 같은 이유로 실패시킨다 — 입력은 server가 만든 것이라 여기 오면 프로그램 오류다.
            LOG.log(System.Logger.Level.WARNING, "보고서 작업 입력을 읽지 못했다");
        }
        throw new ReportFailed("작업 입력이 틀렸다");
    }

    // ------------------------------------------------------------------ 만들기

    private JobOutcome generate(JobContext context) throws Exception {
        long tenantId = context.tenantId();
        String runId = Js.text(parse(context.paramsJson()), "run_id").orElseThrow();
        ReportStore.Run run = store.findRun(tenantId, runId).orElseThrow(() -> new ReportFailed("이력 줄이 없다"));
        if (run.state().equals(ReportStore.SUCCEEDED) || run.state().equals(ReportStore.PARTIAL)) {
            // 이미 끝난 실행이다(작업이 두 번 불렸다 — RP-N8). 다시 만들지 않는다.
            return JobOutcome.done(result(run.id(), run.state()));
        }
        Instant started = clock.instant();
        int attempts = store.markRunning(tenantId, runId, started);
        Optional<ReportTemplates.Template> template = templates.find(run.templateId(), tenantId);
        if (template.isEmpty()) {
            fail(run, attempts, started, List.of(), "템플릿(" + run.templateId() + ")이 없다", true);
        }
        WidgetQuery.Range range = new WidgetQuery.Range(run.from(), run.to());
        Instant deadline = started.plus(settings.jobTimeout());
        int total = template.get().widgets().size();
        context.reportProgress(new JobProgress(0, OptionalLong.of(total + run.formats().size()),
                JobProgress.Unit.TARGETS));
        ReportGenerator generator = new ReportGenerator(labels.withZone(ZoneId.of(run.timeZone())),
                settings.maxParallelQueries(), clock, storeLag.get(), outages.get()
                        .<ReportGenerator.Outages>map(recorded -> outageRange -> Optional.of(recorded.totals(tenantId,
                                outageRange.from(), outageRange.to(), java.util.Set.of(), clock.instant())))
                        .orElse(ReportGenerator.NO_OUTAGES), alertSummaries.get()
                        .<ReportGenerator.AlertSummaries>map(source -> summaryRange -> source.summarize(tenantId,
                                summaryRange.from(), summaryRange.to()))
                        .orElse(ReportGenerator.NO_ALERT_SUMMARIES));
        ReportGenerator.Generated generated = generator.generate(template.get(), range,
                new HashSet<>(run.disabledItems()), stats.forRun(tenantId, runId),
                () -> context.cancelRequested() || clock.instant().isAfter(deadline));
        List<ReportStore.ItemError> itemErrors = generated.items().stream().filter(item -> item.view().isEmpty())
                .map(item -> new ReportStore.ItemError(item.widgetId(), item.title(), item.error().orElse("")))
                .toList();
        if (context.cancelRequested()) {
            fail(run, Integer.MAX_VALUE, started, itemErrors, "취소했다", false);
        }
        if (clock.instant().isAfter(deadline)) {
            fail(run, attempts, started, itemErrors,
                    "생성 시간 상한(" + settings.jobTimeout().toMinutes() + "분)을 넘었다", true);
        }
        if (generated.allFailed()) {
            ReportStore.ItemError first = itemErrors.get(0);
            fail(run, attempts, started, itemErrors,
                    "모든 항목을 만들지 못했다 — " + first.reason() + "(" + first.title() + ")", true);
        }
        context.reportProgress(new JobProgress(total, OptionalLong.of(total + run.formats().size()),
                JobProgress.Unit.TARGETS));
        List<ReportStore.FileRef> written = new ArrayList<>();
        Map<String, Path> paths = new LinkedHashMap<>();
        for (String format : run.formats()) {
            ReportDocument document = "pdf".equals(format) ? generated.built().pdf() : generated.built().xlsx();
            try {
                ReportFiles.Written file = files.write(tenantId, runId, format, out -> {
                    if ("pdf".equals(format)) {
                        new PdfRenderer(settings.renderLimits()).render(document, out);
                    } else {
                        new XlsxRenderer(settings.renderLimits()).render(document, out);
                    }
                });
                written.add(new ReportStore.FileRef(format, file.size(), file.sha256(), Optional.empty()));
                paths.put(format, files.path(tenantId, runId, format));
            } catch (IOException e) {
                // 그리기·쓰기 실패. 이유는 크기 상한이면 그 문장, 아니면 일반 문장(경로·내부 정보를 넣지 않는다).
                String reason = e instanceof dev.clipsplatform.platform.report.ReportTooLargeException ? e.getMessage()
                        : "파일을 만들지 못했다(" + format + ")";
                files.delete(tenantId, runId);
                fail(run, attempts, started, itemErrors, reason, true);
            }
        }
        String state = generated.failed() > 0 ? ReportStore.PARTIAL : ReportStore.SUCCEEDED;
        Instant finished = clock.instant();
        store.finish(tenantId, runId, state, Optional.empty(), itemErrors, written, finished,
                Duration.between(started, finished).toMillis(), Optional.empty());
        if (alarming(run)) {
            alarm(tenantId, Alerting.REPORT_FAILURE_RULE, run.scheduleId().orElseThrow(), false, "보고서 생성 성공");
        }
        if (run.sendsMail()) {
            state = initialDelivery(run, paths, generated.built().keyNumbers(), state);
        }
        context.reportProgress(new JobProgress(total + run.formats().size(), OptionalLong.of(total + run.formats().size()),
                JobProgress.Unit.TARGETS));
        return state.equals(ReportStore.SUCCEEDED) ? JobOutcome.done(result(runId, state))
                : JobOutcome.partial(result(runId, state));
    }

    /** 첫 발송. 넘긴 기록이 있으면(작업이 다시 돌았다) 보내지 않는다(RP-N8). */
    private String initialDelivery(ReportStore.Run run, Map<String, Path> paths, List<String> keyNumbers, String state)
            throws InterruptedException {
        ReportStore.Run fresh = store.findRun(run.tenantId(), run.id()).orElse(run);
        boolean sent = fresh.deliveries().stream().anyMatch(delivery -> INITIAL_BATCH.equals(delivery.batch())
                && "accepted".equals(delivery.result()));
        if (sent) {
            return state;
        }
        ReportMailer.Outcome outcome = mailer.sendReport(run, run.channelId().orElseThrow(), run.recipients(), paths,
                keyNumbers, INITIAL_BATCH);
        store.appendDeliveries(run.tenantId(), run.id(), outcome.records());
        String scope = run.scheduleId().orElse(run.id());
        if (outcome.accepted()) {
            if (alarming(run)) {
                alarm(run.tenantId(), Alerting.REPORT_DELIVERY_FAILURE_RULE, scope, false, "보고서 발송 성공");
            }
            return state;
        }
        if (alarming(run)) {
            alarm(run.tenantId(), Alerting.REPORT_DELIVERY_FAILURE_RULE, scope, true,
                    run.templateTitle() + " 발송 실패 — " + outcome.reason().orElse("메일을 보내지 못했다"));
        }
        store.setState(run.tenantId(), run.id(), ReportStore.PARTIAL,
                Optional.of("파일은 만들었지만 메일을 보내지 못했다 — " + outcome.reason().orElse("")));
        return ReportStore.PARTIAL;
    }

    /**
     * 실패로 적고 작업을 실패로 끝낸다. 예약 실행의 첫 실패면 5분 뒤 다시 하기를 건다(RP-R9). 끝내 실패한 예약 실행이면
     * 소유자 메일 + 시스템 알람.
     *
     * @param attempts 지금까지의 시도 수(이번 포함). {@code Integer.MAX_VALUE}면 다시 하지 않는다(취소)
     * @param notify 끝내 실패면 알람·소유자 메일을 낸다. 사람이 취소한 것은 알리지 않는다
     */
    private void fail(ReportStore.Run run, int attempts, Instant started, List<ReportStore.ItemError> itemErrors,
            String reason, boolean notify) throws ReportFailed, InterruptedException {
        boolean scheduled = ReportStore.SCHEDULE.equals(run.triggerKind());
        boolean retry = scheduled && attempts < 2;
        Instant finished = clock.instant();
        store.finish(run.tenantId(), run.id(), ReportStore.FAILED, Optional.of(reason), itemErrors, List.of(), finished,
                Duration.between(started, finished).toMillis(),
                retry ? Optional.of(finished.plus(settings.retryDelay())) : Optional.empty());
        if (!retry && notify) {
            finalFailure(run, reason);
        }
        throw new ReportFailed(reason);
    }

    /**
     * 시스템 알람을 다루는 실행인가: 예약이 만든 실행과 그 다시 시도. "지금 보내 보기"(시험)·수시 생성은 결과를 그 자리에서 보므로
     * 알람을 내거나 닫지 않는다(RP-R6 — 시험 실패가 운영 알람이 되면 소음이다).
     */
    static boolean alarming(ReportStore.Run run) {
        return run.scheduleId().isPresent()
                && (ReportStore.SCHEDULE.equals(run.triggerKind()) || ReportStore.RETRY.equals(run.triggerKind()));
    }

    /** 끝내 실패: 예약 실행·그 다시 시도면 시스템 알람, 예약이 만든 실행이면 소유자 메일(RP-R9 ①②). */
    void finalFailure(ReportStore.Run run, String reason) throws InterruptedException {
        if (!alarming(run)) {
            return;
        }
        alarm(run.tenantId(), Alerting.REPORT_FAILURE_RULE, run.scheduleId().get(), true,
                run.templateTitle() + " 생성 실패 — " + reason);
        if (!ReportStore.SCHEDULE.equals(run.triggerKind())) {
            return;
        }
        Optional<ReportStore.Schedule> schedule = store.findSchedule(run.tenantId(), run.scheduleId().get());
        Optional<String> owner = schedule.flatMap(ReportStore.Schedule::ownerEmail);
        if (schedule.isEmpty() || owner.isEmpty()) {
            LOG.log(System.Logger.Level.INFO, "보고서 생성 실패 메일을 보낼 소유자 주소가 없다: run_id={0}", run.id());
            return;
        }
        ReportMailer.Outcome outcome = mailer.sendFailure(run, schedule.get().channelId(), owner.get(), reason);
        if (!outcome.accepted()) {
            LOG.log(System.Logger.Level.WARNING, "보고서 생성 실패 메일을 보내지 못했다: run_id={0}", run.id());
        }
    }

    private void alarm(long tenantId, String ruleId, String scopeId, boolean firing, String memo) {
        try {
            alarms.set(tenantId, ruleId, scopeId, firing, memo);
        } catch (RuntimeException e) {
            // 알람 저장 실패가 보고서 결과를 바꾸지 않는다(이력에는 이미 적었다). 다음 실행이 다시 알람을 낸다.
            LOG.log(System.Logger.Level.WARNING, "보고서 시스템 알람을 남기지 못했다: {0}", e.getClass().getName());
        }
    }

    // ------------------------------------------------------------------ 다시 보내기

    private JobOutcome deliver(JobContext context) throws Exception {
        JsonObject params = parse(context.paramsJson());
        long tenantId = context.tenantId();
        String runId = Js.text(params, "run_id").orElseThrow();
        String channelId = Js.text(params, "channel_id").orElseThrow(() -> new ReportFailed("채널이 없다"));
        List<String> recipients = Js.texts(params, "recipients");
        ReportStore.Run run = store.findRun(tenantId, runId).orElseThrow(() -> new ReportFailed("이력 줄이 없다"));
        String batch = context.jobId();
        if (run.deliveries().stream().anyMatch(delivery -> batch.equals(delivery.batch()))) {
            // 같은 다시 보내기 작업이 두 번 불렸다 — 이미 기록한 묶음은 다시 보내지 않는다(RP-N8).
            return JobOutcome.done(result(runId, run.state()));
        }
        Map<String, Path> paths = new LinkedHashMap<>();
        for (String format : run.formats()) {
            boolean kept = run.file(format).filter(file -> file.deletedAt().isEmpty()).isPresent();
            Optional<Path> path = files.existing(tenantId, runId, format);
            if (!kept || path.isEmpty()) {
                throw new ReportFailed("파일을 지웠다 — 같은 조건으로 다시 만든 뒤 보낸다");
            }
            paths.put(format, path.get());
        }
        ReportMailer.Outcome outcome = mailer.sendReport(run, channelId, recipients, paths, List.of(), batch);
        store.appendDeliveries(tenantId, runId, outcome.records());
        if (!outcome.accepted()) {
            throw new ReportFailed("메일을 보내지 못했다 — " + outcome.reason().orElse(""));
        }
        return JobOutcome.done(result(runId, run.state()));
    }

    private static String result(String runId, String state) {
        return JsonObject.builder().put("run_id", runId).put("state", state).build().toJson();
    }
}
