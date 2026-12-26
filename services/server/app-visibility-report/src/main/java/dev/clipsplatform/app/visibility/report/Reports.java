package dev.clipsplatform.app.visibility.report;

// 보고서 모듈 조립 면 (report.md §4.10): 마이그레이션 → 저장소·파일·템플릿·메일·작업 핸들러·예약 깨우기·API.
// bootstrap이 열고, 작업 실행기에 핸들러를(종류마다 동시 1 — RP-N2), 스케줄러에 예약 깨우기를 꽂는다.
//
// 예약 깨우기(ScheduledWork, 1분마다 — §4.2 #1):
//  ① 때가 된 켜진 예약 → 직전 달력 기간으로 실행 한 줄 + 작업(멱등 키 report:<예약>:<기간 시작> — 여러 server여도 한 번, RP-N8).
//     놓친 실행은 가장 최근 시각 하나만 본다 — 24시간 넘게 늦었으면 "건너뜀" 줄만 남긴다(RP-R4).
//  ② 다시 할 때가 된 실패한 예약 실행(5분 뒤 한 번 — RP-R9) → 같은 실행에 새 작업.
//  ③ 끊긴 실행(작업이 끝났거나 사라졌는데 이력은 도는 중) → 실패로 적는다(같은 다시 하기 규칙).
//  ④ 하루 한 번 파일 정리(보관 1년·영역 5 GiB·고아 — RP-D7).

import dev.clipsplatform.data.alerting.ChannelMail;
import dev.clipsplatform.data.query.QueryExecutor;
import dev.clipsplatform.data.query.catalog.DisplayDictionaries;
import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.platform.audit.AuditLog;
import dev.clipsplatform.platform.job.Job;
import dev.clipsplatform.platform.job.JobActor;
import dev.clipsplatform.platform.job.JobHandler;
import dev.clipsplatform.platform.job.JobProgress;
import dev.clipsplatform.platform.job.JobService;
import dev.clipsplatform.platform.job.JobState;
import dev.clipsplatform.platform.scheduler.Cadence;
import dev.clipsplatform.platform.scheduler.ScheduledWork;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;

/** 열린 보고서 모듈. 스레드 안전하다. */
public final class Reports {

    /** 화면 펼치기(ContentBoards::board). 보고서 화면이 아니면 템플릿이 아니다. */
    @FunctionalInterface
    public interface BoardSource {
        Optional<dev.clipsplatform.data.query.json.JsonObject> board(String id, long tenantId);
    }

    /** 시스템 알람(Alerting.reportAlarm). */
    @FunctionalInterface
    public interface SystemAlarms {
        void set(long tenantId, String ruleId, String scopeId, boolean firing, String memo);
    }

    /** 깨우기 하나가 집는 예약·다시 하기 상한. */
    private static final int DUE_BATCH = 50;
    /** 끊긴 실행으로 볼 나이: 작업 상한(5분) + 여유. 살아 있는 작업은 상한 안에 끝난다. */
    private static final Duration STUCK_GRACE = Duration.ofMinutes(10);
    /** 파일 정리 주기(§4.7 하루 한 번). */
    private static final Duration PURGE_INTERVAL = Duration.ofDays(1);
    /** 예약이 만든 작업의 주체 이름(감사·작업 목록). */
    static final String SCHEDULER_ACTOR = "system:report-scheduler";

    private static final System.Logger LOG = System.getLogger(Reports.class.getName());

    private final ReportStore store;
    private final ReportFiles files;
    private final ReportTemplates templates;
    private final ReportJobs jobs;
    private final JobService jobService;
    private final ReportSettings settings;
    private final Clock clock;
    private final ReportApi api;
    private final AtomicReference<Instant> lastPurge = new AtomicReference<>(Instant.EPOCH);

    Reports(DataSource dataSource, ReportTemplates.Boards boards, ReportJobs.WidgetStatsFactory stats, Labels labels,
            ChannelMail mail, ReportMailer.Sleeper sleeper, List<Duration> retryDelays, SystemAlarms alarms,
            JobService jobService, AuditLog audit, ReportSettings settings, Clock clock) {
        this.store = new ReportStore(dataSource);
        this.files = new ReportFiles(settings.dir());
        this.templates = new ReportTemplates(boards);
        this.jobService = jobService;
        this.settings = settings;
        this.clock = clock;
        ReportMailer mailer = new ReportMailer(mail, settings, sleeper, clock, retryDelays);
        this.jobs = new ReportJobs(store, files, templates, labels, mailer, alarms::set, stats, settings, clock);
        this.api = new ReportApi(this, store, files, templates, mail, audit, settings, clock);
    }

    /**
     * 마이그레이션하고 연다.
     *
     * @param boards 화면 펼치기(ContentBoards::board)
     * @param executor 질의 경로(화면과 같다 — RP-R12)
     * @param mail 알림 채널 메일
     * @param alarms 시스템 알람(Alerting::reportAlarm)
     * @param jobService 작업 저장소(platform 스키마는 이미 올렸다)
     * @throws ReportStorageException 마이그레이션 실패
     */
    public static Reports open(DataSource dataSource, BoardSource boards, QueryExecutor executor,
            FieldRegistry fields, DisplayDictionaries dictionaries, ChannelMail mail, SystemAlarms alarms,
            JobService jobService, AuditLog audit, ReportSettings settings, Clock clock) {
        ReportSchema.migrate(dataSource);
        return new Reports(dataSource, boards::board, ReportJobs.executorStats(executor, settings.queryTimeout()),
                new Labels(fields, dictionaries, settings.zone()), mail, Thread::sleep, ChannelMail.RETRY_DELAYS, alarms,
                jobService, audit, settings, clock);
    }

    /**
     * 자료 기준 시각 공급자를 꽂는다(H39, RP-R10 "롤업 숫자의 최대 지연"). 조립이 운영 수집기를 연 뒤 부른다. 꽂지 않으면 보고서
     * 머리에 "모른다"로 적는다.
     *
     * @param storeLag store 소비자 지연(OpsApi.storeLag). 생성 작업 스레드가 부른다 — 스레드 안전해야 한다
     */
    public void useDataFreshness(java.util.function.Supplier<Optional<Duration>> storeLag) {
        jobs.useDataFreshness(storeLag);
    }

    /**
     * 장비 끊김 기록을 꽂는다(H39, RP-R10). 조립이 설정 저장소(장비 대장)를 연 뒤 부른다.
     *
     * @param store 생성 작업 스레드가 부른다 — 스레드 안전하다(DeviceOutages)
     */
    public void useDeviceOutages(dev.clipsplatform.device.registry.DeviceOutages store) {
        jobs.useDeviceOutages(store);
    }

    /** 테넌트·기간 → 기간 알람 요약(FX12). 생성 작업 스레드가 부른다 — 스레드 안전해야 한다. */
    @FunctionalInterface
    public interface AlertSummarySource {
        dev.clipsplatform.data.alerting.AlertPeriodSummary summarize(long tenantId, Instant from, Instant to);
    }

    /**
     * 기간 알람 요약을 꽂는다(FX12, 콘텐츠 원천 alert_summary). 조립이 알람 모듈을 연 뒤 부른다. 꽂지 않으면 그 항목은 "쓸 수 없음"이다.
     */
    public void useAlertSummaries(AlertSummarySource source) {
        jobs.useAlertSummaries(source);
    }

    /** API(/api/v1/reports/*). HTTP 바인딩은 bootstrap이 한다. */
    @edu.umd.cs.findbugs.annotations.SuppressFBWarnings(value = "EI_EXPOSE_REP",
            justification = "API는 이 모듈이 만든 공유 서비스 객체다 — 바인딩이 같은 객체를 불러야 한다(상태 없음, 스레드 안전)")
    public ReportApi api() {
        return api;
    }

    /** 작업 핸들러(report.generate·report.deliver). 종류마다 동시 1개로 꽂는다(RP-N2). */
    public List<JobHandler> handlers() {
        return List.of(jobs.generateHandler(), jobs.deliverHandler());
    }

    /** 결과 파일 영역. */
    public java.nio.file.Path fileRoot() {
        return files.root();
    }

    // ------------------------------------------------------------------ 실행 만들기

    /** 만든 실행과 작업. */
    record Created(ReportStore.Run run, Job job) {
    }

    /**
     * 실행 한 줄 + 작업을 만든다(수시·시험·다시 시도). 작업 멱등 키는 실행 ID다 — 같은 실행에 작업이 둘 생기지 않는다.
     *
     * @param trigger {@link ReportStore#MANUAL}·{@link ReportStore#TEST}·{@link ReportStore#RETRY}
     */
    Created createRun(long tenantId, ReportTemplates.Template template, WidgetQuery.Range range, List<String> disabled,
            List<String> formats, String trigger, Optional<String> scheduleId, Optional<String> userId,
            Optional<String> retryOf, Optional<String> channelId, List<String> recipients, String createdBy) {
        ReportStore.Run run = newRun(tenantId, template, range, disabled, formats, trigger, scheduleId, userId, retryOf,
                channelId, recipients, Optional.empty(), ReportStore.PENDING, Optional.empty());
        store.insertRun(run);
        Job job = jobService.create(new JobService.NewJob(tenantId, ReportJobs.GENERATE,
                ReportJobs.params(run.id(), Optional.empty(), List.of()), createdBy, JobProgress.Unit.TARGETS,
                Optional.of("report:run:" + run.id()), 1));
        store.setJob(tenantId, run.id(), job.id());
        return new Created(withJob(run, job.id()), job);
    }

    /** 다시 보내기 작업(이미 만든 파일). 멱등 키 없음 — 누를 때마다 한 번 보낸다(같은 작업이 두 번 돌면 묶음 이름이 막는다). */
    Job createDelivery(ReportStore.Run run, String channelId, List<String> recipients, String createdBy) {
        return jobService.create(new JobService.NewJob(run.tenantId(), ReportJobs.DELIVER,
                ReportJobs.params(run.id(), Optional.of(channelId), recipients), createdBy, JobProgress.Unit.TARGETS,
                Optional.empty(), 1));
    }

    ReportStore.Run newRun(long tenantId, ReportTemplates.Template template, WidgetQuery.Range range,
            List<String> disabled, List<String> formats, String trigger, Optional<String> scheduleId,
            Optional<String> userId, Optional<String> retryOf, Optional<String> channelId, List<String> recipients,
            Optional<String> slotKey, String state, Optional<String> reason) {
        WidgetQuery.Range compare = ReportPeriods.compare(range, settings.zone());
        Instant now = clock.instant();
        boolean done = ReportStore.SKIPPED.equals(state);
        return new ReportStore.Run(store.newId(), tenantId, template.id(), template.title(), template.version(),
                range.from(), range.to(), compare.from(), compare.to(), settings.zone().getId(), disabled, formats,
                trigger, scheduleId, userId, retryOf, channelId, recipients, Optional.empty(), state, reason, List.of(),
                0, Optional.empty(), now, Optional.empty(), done ? Optional.of(now) : Optional.empty(),
                done ? Optional.of(0L) : Optional.empty(), List.of(), List.of(), slotKey);
    }

    private static ReportStore.Run withJob(ReportStore.Run run, String jobId) {
        return new ReportStore.Run(run.id(), run.tenantId(), run.templateId(), run.templateTitle(), run.templateVersion(),
                run.from(), run.to(), run.compareFrom(), run.compareTo(), run.timeZone(), run.disabledItems(),
                run.formats(), run.triggerKind(), run.scheduleId(), run.userId(), run.retryOf(), run.channelId(),
                run.recipients(), Optional.of(jobId), run.state(), run.reason(), run.itemErrors(), run.attempts(),
                run.retryAt(), run.createdAt(), run.startedAt(), run.finishedAt(), run.elapsedMs(), run.files(),
                run.deliveries(), run.slotKey());
    }

    /** 템플릿을 모르면(콘텐츠에서 빠졌다) 이름만 든 빈 템플릿 — 실행 줄은 남기고 작업이 이유와 함께 실패한다. */
    ReportTemplates.Template templateOrPlaceholder(long tenantId, String templateId) {
        return templates.find(templateId, tenantId).orElse(new ReportTemplates.Template(templateId, templateId,
                "unknown", Optional.empty(), List.of()));
    }

    // ------------------------------------------------------------------ 예약 깨우기

    /** 스케줄러에 꽂을 예약 깨우기. */
    public ScheduledWork scheduledWork() {
        return new ScheduledWork() {
            @Override
            public String name() {
                return "report.schedule";
            }

            @Override
            public void runDue(Instant now) throws InterruptedException {
                runSchedules(now);
                runRetries(now);
                sweepStuck(now);
                if (Duration.between(lastPurge.get(), now).compareTo(PURGE_INTERVAL) >= 0) {
                    lastPurge.set(now);
                    purgeFiles();
                }
            }
        };
    }

    /** 만든 예약 실행(작업은 트랜잭션 뒤에 만든다 — 작업 저장소는 자기 트랜잭션을 쓴다). */
    private record Pending(ReportStore.Run run, String idempotencyKey) {
    }

    void runSchedules(Instant now) {
        List<Pending> created = store.inTransaction("보고서 예약 깨우기", tx -> {
            List<Pending> out = new ArrayList<>();
            for (ReportStore.Schedule schedule : store.lockDueSchedules(tx, now, DUE_BATCH)) {
                Cadence cadence = schedule.cadence();
                Instant slot = cadence.latestAtOrBefore(now, settings.zone());
                Cadence.Period period = cadence.previousPeriod(slot, settings.zone());
                String slotKey = Long.toString(period.from().getEpochSecond());
                boolean late = Duration.between(slot, now).compareTo(settings.missedRunLimit()) > 0;
                ReportTemplates.Template template = templateOrPlaceholder(schedule.tenantId(), schedule.templateId());
                ReportStore.Run run = newRun(schedule.tenantId(), template, new WidgetQuery.Range(period.from(),
                        period.to()), schedule.disabledItems(), schedule.formats(), ReportStore.SCHEDULE,
                        Optional.of(schedule.id()), Optional.empty(), Optional.empty(), Optional.of(schedule.channelId()),
                        schedule.recipients(), Optional.of(slotKey), late ? ReportStore.SKIPPED : ReportStore.PENDING,
                        late ? Optional.of("건너뜀(서버 정지) — 예약 시각 " + ReportPeriods.minute(slot, settings.zone())
                                + "보다 24시간 넘게 늦었다") : Optional.empty());
                boolean inserted = store.insertRun(tx, run);
                Optional<String> lastRun = inserted ? Optional.of(run.id())
                        : store.findSlot(tx, schedule.tenantId(), schedule.id(), slotKey).map(ReportStore.Run::id);
                store.advanceSchedule(tx, schedule, Optional.of(cadence.nextAfter(now, settings.zone())), lastRun);
                if (inserted && !late) {
                    out.add(new Pending(run, "report:" + schedule.id() + ":" + slotKey));
                }
            }
            return out;
        });
        for (Pending pending : created) {
            startJob(pending.run(), pending.idempotencyKey());
        }
    }

    void runRetries(Instant now) {
        List<Pending> due = store.inTransaction("보고서 다시 하기", tx -> {
            List<Pending> out = new ArrayList<>();
            for (ReportStore.Run run : store.lockRetryDue(tx, now, DUE_BATCH)) {
                // 다시 하기 시각을 지우고 대기로 — 작업은 트랜잭션 뒤. 작업을 못 만들면 끊긴 실행 정리가 실패로 적는다.
                store.requeue(tx, run, "");
                out.add(new Pending(run, "report:" + run.id() + ":attempt" + (run.attempts() + 1)));
            }
            return out;
        });
        for (Pending pending : due) {
            startJob(pending.run(), pending.idempotencyKey());
        }
    }

    private void startJob(ReportStore.Run run, String idempotencyKey) {
        try {
            Job job = jobService.create(new JobService.NewJob(run.tenantId(), ReportJobs.GENERATE,
                    ReportJobs.params(run.id(), Optional.empty(), List.of()), SCHEDULER_ACTOR, JobProgress.Unit.TARGETS,
                    Optional.of(idempotencyKey), 1));
            store.setJob(run.tenantId(), run.id(), job.id());
        } catch (RuntimeException e) {
            // 작업을 못 만들었다 — 실행 줄은 대기로 남고, 끊긴 실행 정리가 실패로 적어 다시 하기 규칙을 탄다.
            LOG.log(System.Logger.Level.WARNING, "보고서 작업을 만들지 못했다: run_id={0} ({1})", run.id(),
                    e.getClass().getName());
        }
    }

    /** 이력은 도는 중인데 작업이 끝났거나 없거나 집히지 못할 실행(server가 죽었다) → 실패(RP-R9 다시 하기 규칙). */
    void sweepStuck(Instant now) throws InterruptedException {
        List<ReportStore.Run> candidates = store.unfinishedBefore(now.minus(settings.jobTimeout()).minus(STUCK_GRACE),
                DUE_BATCH);
        for (ReportStore.Run run : candidates) {
            Optional<Job> job = run.jobId().filter(id -> !id.isEmpty()).flatMap(id -> jobService.get(run.tenantId(), id));
            boolean alive = job.isPresent() && !job.get().state().finished()
                    && !(job.get().state() == JobState.PENDING && job.get().attempt() >= 1)
                    && !(job.get().state() == JobState.RUNNING && job.get().startedAt().filter(started -> Duration
                            .between(started, now).compareTo(settings.jobTimeout().plus(STUCK_GRACE)) > 0).isPresent());
            if (alive) {
                continue;
            }
            job.filter(found -> !found.state().finished()).ifPresent(found -> jobService.cancel(run.tenantId(),
                    found.id(), JobActor.system(SCHEDULER_ACTOR)));
            boolean retry = ReportStore.SCHEDULE.equals(run.triggerKind()) && run.attempts() < 2;
            String reason = "작업이 끊겼다(서버가 다시 켜졌거나 작업을 만들지 못했다)";
            store.finish(run.tenantId(), run.id(), ReportStore.FAILED, Optional.of(reason), run.itemErrors(), List.of(),
                    now, run.startedAt().map(started -> Duration.between(started, now).toMillis()).orElse(0L),
                    retry ? Optional.of(now.plus(settings.retryDelay())) : Optional.empty());
            if (!retry) {
                jobs.finalFailure(run, reason);
            }
        }
    }

    /**
     * 파일 정리(보관 기간·영역 상한·고아 — RP-D7). 하루 한 번 예약 깨우기가 부르고, 기동 때 조립이 한 번 부른다.
     *
     * @return 지운 실행·고아 파일 수
     */
    public int purgeFiles() {
        Instant keepAfter = clock.instant().minus(settings.keepFiles());
        return files.purge(store.runsWithFiles(), store::runExists, keepAfter, settings.maxStoreBytes(),
                (run, at) -> store.markFilesDeleted(run.tenantId(), run.id(), at), clock);
    }

    ReportJobs jobs() {
        return jobs;
    }

    JobService jobService() {
        return jobService;
    }

    ReportSettings settings() {
        return settings;
    }
}
