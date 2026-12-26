package dev.clipsplatform.bootstrap;

// 보고서 조립 (작업 H38, report.md §4.10 bootstrap 줄): visibility 표 마이그레이션 → 보고서 모듈(콘텐츠 펼치기·질의 경로·알림 채널 메일·
// 시스템 알람·작업 저장소·감사) → 작업 종류 report.generate·report.deliver(종류마다 동시 1 — RP-N2) → 예약 깨우기(1분마다).
//
// 왜 여기인가: 보고서 모듈(app)은 HTTP·세션·알람 조립을 모른다. 이들을 잇는 곳은 조립뿐이다.

import dev.clipsplatform.app.visibility.report.ReportActor;
import dev.clipsplatform.app.visibility.report.ReportApi;
import dev.clipsplatform.app.visibility.report.ReportSettings;
import dev.clipsplatform.app.visibility.report.Reports;
import dev.clipsplatform.data.query.QueryExecutor;
import dev.clipsplatform.data.query.catalog.DisplayDictionaries;
import dev.clipsplatform.data.query.content.ContentBoards;
import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.platform.audit.AuditLog;
import dev.clipsplatform.platform.authz.AccountKind;
import dev.clipsplatform.platform.iam.Principal;
import dev.clipsplatform.platform.job.JobHandler;
import dev.clipsplatform.platform.scheduler.Scheduler;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import javax.sql.DataSource;

/** 열린 보고서 모듈. {@link #close()}로 예약 깨우기를 멈춘다(돌던 작업은 작업 실행기가 멈춘다). */
final class ReportAssembly implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(ReportAssembly.class.getName());

    private final Reports reports;
    private final Scheduler scheduler;

    private ReportAssembly(Reports reports, Scheduler scheduler) {
        this.reports = reports;
        this.scheduler = scheduler;
    }

    /**
     * @param dataSource 설정 저장소와 같은 DB(visibility 스키마)
     * @param jobs 작업 실행(이미 돌고 있다 — 종류를 꽂으면 다음 폴링부터 집는다)
     * @param alerting 알림 채널 메일·시스템 알람
     * @throws dev.clipsplatform.app.visibility.report.ReportStorageException 마이그레이션 실패(기동을 멈춘다)
     */
    static ReportAssembly start(DataSource dataSource, ServerConfig config, ContentBoards boards,
            QueryExecutor executor, FieldRegistry fields, DisplayDictionaries dictionaries, AlertingAssembly alerting,
            JobAssembly jobs, Clock clock) {
        ServerConfig.ReportConfig report = config.report();
        ReportSettings defaults = ReportSettings.defaults(report.dir(), report.zone(), config.alerting().publicUrl());
        ReportSettings settings = new ReportSettings(defaults.dir(), defaults.zone(), defaults.publicUrl(),
                Duration.ofDays(report.keepDays()), report.maxStoreBytes(), report.attachmentMaxBytes(),
                defaults.queryTimeout(), defaults.maxParallelQueries(), defaults.jobTimeout(), defaults.retryDelay(),
                defaults.missedRunLimit(), defaults.renderLimits());
        Reports reports = Reports.open(dataSource, boards::board, executor, fields, dictionaries, alerting.mail(),
                alerting::reportAlarm, jobs.jobs(), new AuditLog(dataSource), settings, clock);
        reports.useAlertSummaries(alerting::summarizeAlerts);
        for (JobHandler handler : reports.handlers()) {
            jobs.register(handler, 1);
        }
        Scheduler scheduler = new Scheduler(clock);
        scheduler.register(reports.scheduledWork());
        // 첫 깨우기는 바로 한다 — 기동 때 놓친 예약(RP-R4)과 파일 정리(§4.7 "기동 때")를 곧바로 본다.
        scheduler.start(Scheduler.DEFAULT_INTERVAL);
        LOG.log(System.Logger.Level.INFO, "보고서를 켰다. 결과 영역 {0}, 시간대 {1}", reports.fileRoot(),
                settings.zone().getId());
        return new ReportAssembly(reports, scheduler);
    }

    ReportApi api() {
        return reports.api();
    }

    /** 보고서 머리의 수신 끊김·device_outages 항목(H39, RP-R10) — 장비 대장의 끊김 기록. */
    void useDeviceOutages(dev.clipsplatform.device.registry.DeviceOutages outages) {
        reports.useDeviceOutages(outages);
    }

    /** 보고서 머리의 자료 기준 시각(H39) — store 소비자 지연. 운영 수집기(OpsApi.storeLag)를 넘긴다. */
    void useDataFreshness(java.util.function.Supplier<java.util.Optional<Duration>> storeLag) {
        reports.useDataFreshness(storeLag);
    }

    /**
     * 보고서 API의 사용자. 로그인한 주체가 있으면 그 사람, 없으면(개발 우회) 기본 테넌트의 관리자(알람 Operator.development와 같다).
     * 읽기 관리자는 바꾸지 못한다(RP-D8 — 필터가 이미 막았다, 모듈이 한 번 더 본다).
     */
    static ReportActor actor(Optional<Principal> principal) {
        if (principal.isEmpty()) {
            return new ReportActor(0, dev.clipsplatform.data.alerting.Operator.DEVELOPMENT_ID, Optional.empty(), Optional.empty(),
                    true);
        }
        Principal who = principal.get();
        return new ReportActor(who.tenantId(), who.userId(), Optional.of(who.displayName()), who.email(),
                who.kind() != AccountKind.READONLY);
    }

    @Override
    public void close() {
        scheduler.close();
    }
}
