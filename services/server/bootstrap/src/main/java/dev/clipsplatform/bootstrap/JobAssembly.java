package dev.clipsplatform.bootstrap;

// 작업 실행·감사·내보내기를 조립한다 (ADR-0007, ADR-0006, SS-D17).
//
// 왜 여기인가: platform-job과 platform-audit은 서로를 모르고(같은 계층), 내보내기 핸들러는 data-query에,
// 엔드포인트는 app-visibility-search에 있다. 넷을 아는 곳은 조립뿐이다.

import dev.clipsplatform.app.visibility.search.ExportEndpoints;
import dev.clipsplatform.app.visibility.search.QueryApi;
import dev.clipsplatform.data.query.QueryExecutor;
import dev.clipsplatform.data.query.dsl.DslParser;
import dev.clipsplatform.data.query.export.ExportJobHandler;
import dev.clipsplatform.data.query.export.ExportLimits;
import dev.clipsplatform.data.query.export.ExportSizeEstimator;
import dev.clipsplatform.data.query.export.ExportStore;
import dev.clipsplatform.data.query.export.OldestEventProbe;
import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.platform.audit.AuditLog;
import dev.clipsplatform.platform.audit.AuditSchema;
import dev.clipsplatform.platform.job.JobExecutor;
import dev.clipsplatform.platform.job.JobSchema;
import dev.clipsplatform.platform.job.JobService;
import java.nio.file.Path;
import java.time.Duration;
import javax.sql.DataSource;

/** 작업 실행기 하나와 거기 꽂힌 핸들러들. 닫으면 실행기가 멈춘다. */
final class JobAssembly implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(JobAssembly.class.getName());

    /** 큐를 보는 간격. 제어성 작업은 하루 수십~수백 건이라 1초면 넉넉하다(JobExecutor 주석). */
    private static final Duration POLL_INTERVAL = Duration.ofSeconds(1);

    /** 작업 스레드 수. 종류별 상한이 따로 있으므로 총합만 넉넉히 잡는다. */
    private static final int WORKER_THREADS = 4;

    private final JobExecutor executor;
    private final JobService jobs;
    private final ExportStore exportStore;
    private final ExportLimits limits;

    private JobAssembly(JobExecutor executor, JobService jobs, ExportStore exportStore, ExportLimits limits) {
        this.executor = executor;
        this.jobs = jobs;
        this.exportStore = exportStore;
        this.limits = limits;
    }

    /**
     * 작업 실행을 세우고 내보내기를 꽂는다.
     *
     * <p>마이그레이션을 먼저 한다 — {@code platform} 스키마에 표가 없으면 실행기가 뜨자마자 죽는다.
     * {@link JobSchema}와 {@link AuditSchema}는 <b>같은 스키마를 올린다</b>(ADR-0005 §1: platform-* 전부가
     * 스키마 하나). 둘 중 하나만 불러도 V1·V2가 다 적용되지만, 어느 모듈이 있든 돌게 두 번 부른다 —
     * Flyway가 멱등이라 두 번째는 아무것도 하지 않는다.
     *
     * @param dataSource 설정 저장소와 같은 DB (연결 수 상한을 함께 쓴다)
     * @param queries 내보내기가 쓸 질의 경로
     * @param fields DSL 파서가 쓸 필드 목록
     * @param api 내보내기 엔드포인트를 꽂을 대상
     * @param exportRoot 결과 파일을 둘 디렉터리
     */
    static JobAssembly start(DataSource dataSource, QueryExecutor queries, FieldRegistry fields,
            QueryApi api, Path exportRoot) {
        JobSchema.migrate(dataSource);
        AuditSchema.migrate(dataSource);

        AuditLog audit = new AuditLog(dataSource);
        JobService jobs = new JobService(dataSource, new JobAuditBridge(audit));
        ExportLimits limits = ExportLimits.defaults();
        ExportStore exportStore = new ExportStore(exportRoot);

        // 뜰 때 한 번: 죽은 실행기가 들고 있던 작업을 큐로 되돌린다(ADR-0007 §결정 4).
        // 안 하면 그 작업이 임대 만료까지 "실행 중"으로 보인다.
        int recovered = jobs.recoverAfterRestart();

        // 지난 기동에서 남은 오래된 결과 파일을 치운다(SS-D18). 작업 기록과 파일은 따로 지워지므로
        // 기록이 먼저 사라진 고아 파일이 있을 수 있다.
        int purged = exportStore.purgeOlderThan(limits.keep());

        DslParser dslParser = new DslParser(fields, queries.limits());
        // 보관 시작 시각은 요청(사전 거절)과 작업(범위 자르기)이 같은 값을 봐야 한다 — 하나를 함께 쓴다.
        // 모르면 Long.MIN_VALUE라 자르지 않는다(SS-D15, OldestEventProbe 주석).
        OldestEventProbe retention = new OldestEventProbe(queries);
        // 어림하지 못하면 -1이라 사전 검사가 통과하고, 실행 중 상한에 닿으면 partially_succeeded로 끊긴다(SS-D16).
        ExportSizeEstimator estimator = new ExportSizeEstimator(queries, dslParser);

        JobExecutor executor = new JobExecutor(jobs, WORKER_THREADS);
        executor.register(new ExportJobHandler(queries, dslParser, exportStore, limits, retention),
                limits.maxConcurrent());
        executor.start(POLL_INTERVAL);

        // 만들 때 DSL을 해석해 본다 — 실행기와 같은 해석기라 여기서 통과하면 실행도 해석한다.
        api.useExport(new ExportEndpoints(jobs, exportStore, limits, estimator::estimate, retention,
                dsl -> dslParser.parse(dsl)));

        LOG.log(System.Logger.Level.INFO,
                "작업 실행을 켰다. 종류 {0}(동시 {1}), 복구 {2}건, 오래된 내보내기 {3}건 정리, 결과 영역 {4}",
                ExportJobHandler.KIND, String.valueOf(limits.maxConcurrent()), String.valueOf(recovered),
                String.valueOf(purged), exportStore.root());
        return new JobAssembly(executor, jobs, exportStore, limits);
    }

    /** 작업 저장소. 다른 조립(알람 미리보기 — H33)이 작업을 만든다. */
    JobService jobs() {
        return jobs;
    }

    /**
     * 뒤늦게 뜨는 모듈(알람 — 작업 조립보다 뒤에 연다)의 작업 종류를 꽂는다. 실행기가 이미 돌고 있어도 된다 — 다음 폴링부터 그 종류를 집는다.
     *
     * @param concurrency 이 종류의 동시 실행 상한
     */
    void register(dev.clipsplatform.platform.job.JobHandler handler, int concurrency) {
        executor.register(handler, concurrency);
    }

    /** 보관 기간이 지난 결과 파일을 치운다. 주기 청소가 생기면 그쪽이 부른다. */
    int purgeExpiredExports() {
        return exportStore.purgeOlderThan(limits.keep());
    }

    @Override
    public void close() {
        executor.close();
    }
}
