package dev.clipsplatform.bootstrap;

// 감사 본체를 조립한다 (ADR-0006 §결정 3·4, docs/spec/access.md §4.4, 작업 P4):
//   아웃박스(PostgreSQL) ──전달기(1초마다)──▶ ClickHouse audit_event(해시체인) ◀── 조회·CSV·무결성 검사(AuditApi, AuditJobs)
// 그리고 하루 몇 번 돌리는 정리: 잘린 지점(체크포인트)을 남기고, 오래된 CSV를 지운다. 보관 기간(TTL)을 보안 정책에 맞추는 일은 설치된
// 장비에서는 root(clips-audit-upkeep)가 한다 — server가 하는 것은 전용 계정이 없는 개발 구성뿐이다(FX5).

import dev.clipsplatform.data.store.clickhouse.http.ClickHouseConnection;
import dev.clipsplatform.data.store.clickhouse.writer.ClickHouseStoreSettings;
import dev.clipsplatform.platform.audit.AuditCheckpoints;
import dev.clipsplatform.platform.audit.AuditDeliverer;
import dev.clipsplatform.platform.audit.AuditLog;
import dev.clipsplatform.platform.audit.AuditStorageException;
import dev.clipsplatform.platform.audit.AuditStore;
import dev.clipsplatform.platform.audit.AuditVerifier;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import javax.sql.DataSource;

/** 감사 조립 하나. 닫으면 전달·정리가 멈춘다. {@link #close}는 스레드 안전하다. */
final class AuditAssembly implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(AuditAssembly.class.getName());

    /** 전달 주기. 설정 변경은 사람이 하는 일이라 1초 늦어도 화면에서 티가 나지 않는다. */
    static final Duration DELIVERY_INTERVAL = Duration.ofSeconds(1);

    /** 본체가 아플 때 다시 해 보는 최대 간격. 1초마다 실패 로그를 쌓지 않게 늘린다. */
    static final Duration MAX_BACKOFF = Duration.ofSeconds(30);

    /** 정리 주기(TTL 맞추기·체크포인트·CSV 지우기). 체크포인트는 "하루 한 번"이면 되지만(§4.4.4) 놓치지 않게 자주 본다. */
    static final Duration UPKEEP_INTERVAL = Duration.ofHours(1);

    /** 체크포인트가 덮는 앞날: 지금부터 이 일수 안에 TTL로 지워질 것까지 잘린 지점으로 남긴다. 정리가 하루 넘게 멈춰도 덮도록 2일. */
    static final int CHECKPOINT_MARGIN_DAYS = 2;

    /** 한 주기에 전달을 몇 번까지 잇나(한 번 500건). 쌓인 것을 빨리 비우되 한 주기가 끝없이 돌지 않게. */
    private static final int MAX_BATCHES_PER_TICK = 20;

    /** 적체 경고 기준(access.md §4.4.3 "10,000건"). 기본 알람(AC-R21)은 후속이고 지금은 운영 로그다. */
    static final long BACKLOG_WARNING = 10_000;

    /** 보관 기간을 모를 때(계정 저장소 없음)의 기본값(AC-R20). */
    static final int DEFAULT_RETENTION_DAYS = 365;

    private final Optional<ClickHouseAuditStore> store;
    private final AuditApi api;
    private final Optional<ScheduledExecutorService> scheduler;
    /** 전달 주기가 마지막으로 본 적체. 상태 평가기(1초)가 매번 DB를 읽지 않게 전달 주기의 값을 넘긴다. 처음엔 비어 있다. */
    private final java.util.concurrent.atomic.AtomicReference<Optional<AuditLog.Backlog>> backlog;

    private AuditAssembly(Optional<ClickHouseAuditStore> store, AuditApi api,
            Optional<ScheduledExecutorService> scheduler,
            java.util.concurrent.atomic.AtomicReference<Optional<AuditLog.Backlog>> backlog) {
        this.store = store;
        this.api = api;
        this.scheduler = scheduler;
        this.backlog = backlog;
    }

    /**
     * 감사 적체(작업 P5, AC-R21 기본 알람의 입력). 본체가 없는 조립(ClickHouse 미구성)이면 빈 값 — 그 구성은 전달기가 없어 늘 쌓이므로
     * 알람이 의미가 없고, 기동 로그가 이미 알린다.
     */
    Optional<AuditLog.Backlog> backlog() {
        return backlog.get();
    }

    /** HTTP 바인딩. */
    AuditApi api() {
        return api;
    }

    /** 감사 본체. ClickHouse가 구성되지 않았으면 빈 값. */
    Optional<AuditStore> store() {
        return store.map(AuditStore.class::cast);
    }

    /**
     * 조립하고 전달을 시작한다.
     *
     * @param config 설정. ClickHouse 엔진({@code data.store.clickhouse.*})이 없으면 감사 본체가 없다 — API는 503, 아웃박스에 쌓인다
     * @param dataSource platform 스키마가 있는 PostgreSQL(아웃박스·체크포인트). 마이그레이션은 JobAssembly가 했다
     * @param jobs 작업 실행. 없으면 CSV·검사가 503
     * @param retentionDays 보안 정책의 감사 보관 일수
     * @throws IllegalStateException 전용 계정({@code platform.audit.clickhouse.user})에 지우기·고치기 권한이 있다 — 기동을 멈춘다(AC-N9)
     */
    static AuditAssembly start(ServerConfig config, DataSource dataSource, Optional<JobAssembly> jobs,
            Supplier<OptionalInt> retentionDays, Clock clock) {
        Path exportRoot = config.exportDir().resolve("audit");
        Optional<ClickHouseAuditStore> store = open(config);
        AuditApi api = new AuditApi(store.map(AuditStore.class::cast), jobs.map(JobAssembly::jobs), exportRoot);
        if (store.isEmpty()) {
            LOG.log(System.Logger.Level.WARNING, "감사 본체를 켜지 않았다 — ClickHouse 저장소({0}database)가 없다. 감사는 "
                    + "아웃박스에 쌓이고 감사 API는 503이다", ClickHouseStoreSettings.PREFIX);
            return new AuditAssembly(store, api, Optional.empty(),
                    new java.util.concurrent.atomic.AtomicReference<>(Optional.empty()));
        }
        ClickHouseAuditStore audit = store.get();
        boolean dedicated = config.audit().user().isPresent();
        prepare(audit, dedicated);

        AuditCheckpoints checkpoints = new AuditCheckpoints(dataSource);
        jobs.ifPresent(assembled -> {
            // 검사는 한 번에 하나(audit.yaml "테넌트에 동시에 1개"), CSV는 내보내기와 같이 둘.
            assembled.register(new AuditJobs.ExportHandler(audit, exportRoot, clock), 2);
            assembled.register(new AuditJobs.VerifyHandler(AuditVerifier.of(audit, checkpoints)), 1);
        });

        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name("audit-delivery").daemon(true).factory());
        java.util.concurrent.atomic.AtomicReference<Optional<AuditLog.Backlog>> backlog =
                new java.util.concurrent.atomic.AtomicReference<>(Optional.empty());
        Delivery delivery = new Delivery(new AuditDeliverer(dataSource, audit), new AuditLog(dataSource), scheduler,
                backlog);
        scheduler.schedule(delivery, 0, TimeUnit.MILLISECONDS);
        scheduler.scheduleWithFixedDelay(() -> upkeep(audit, dedicated, checkpoints, retentionDays, exportRoot, clock),
                0, UPKEEP_INTERVAL.toSeconds(), TimeUnit.SECONDS);
        LOG.log(System.Logger.Level.INFO, "감사 본체를 켰다: 전달 {0}초마다, 계정 {1}, 표·보관 기간 {2}",
                String.valueOf(DELIVERY_INTERVAL.toSeconds()), dedicated ? "전용(추가만)" : "저장소 계정",
                audit.hasAdmin() ? "server(개발 구성)" : "root(clips-audit-upkeep)");
        return new AuditAssembly(store, api, Optional.of(scheduler), backlog);
    }

    /** 설정 → 연결. 저장소 엔진이 ClickHouse가 아니면 빈 값. */
    private static Optional<ClickHouseAuditStore> open(ServerConfig config) {
        if (!config.engines().contains(EngineAssembly.CLICKHOUSE)
                || !config.storeProperties().containsKey(ClickHouseStoreSettings.PREFIX + "database")) {
            return Optional.empty();
        }
        ClickHouseStoreSettings base = ClickHouseStoreSettings.from(config.storeProperties());
        ServerConfig.AuditSettings audit = config.audit();
        String database = audit.database().orElse(base.database());
        boolean dedicated = audit.user().isPresent();
        ClickHouseConnection writer = new ClickHouseConnection(base.url(), database,
                audit.user().orElse(base.user()), dedicated ? audit.password().orElse("") : base.password(),
                base.connectTimeout(), base.requestTimeout());
        // 표 만들기·보관 기간은 전용 계정이 없는 개발 구성에서만 server가 한다(저장소 계정은 이미 모든 권한이 있다). 설치된 장비는 전용
        // 계정을 쓰고, 그 일은 root의 clips-audit-upkeep이 감사 관리 계정으로 한다 — server는 그 비밀번호를 갖지 않는다(FX5).
        Optional<ClickHouseConnection> admin = dedicated ? Optional.empty() : Optional.of(writer);
        return Optional.of(new ClickHouseAuditStore(writer, admin, base.requestTimeout()));
    }

    /**
     * 기동 때 한 번: 표를 만들고 계정 권한을 본다. ClickHouse에 닿지 못하면 멈추지 않는다 — 정리 주기가 다시 해 본다.
     *
     * @throws IllegalStateException 전용 계정에 지우기·고치기 권한이 있다
     */
    private static void prepare(ClickHouseAuditStore audit, boolean dedicated) {
        try {
            if (audit.hasAdmin()) {
                audit.ensureTable();
            } else if (!audit.tableExists()) {
                LOG.log(System.Logger.Level.WARNING, "감사 표({0})가 아직 없다 — root가 만든다(clips-install·clips-upgrade·"
                        + "clips-audit-upkeep, schema/ddl/clickhouse/audit). 그때까지 감사는 아웃박스에 쌓인다", ClickHouseAuditStore.TABLE);
            }
            List<String> violations = audit.appendOnlyViolations();
            if (dedicated && !violations.isEmpty()) {
                throw new IllegalStateException("감사 전용 계정이 추가만 하는 계정이 아니다(AC-N9): " + violations
                        + " — 그 계정에는 audit_event의 INSERT·SELECT만 준다");
            }
            if (!dedicated) {
                LOG.log(System.Logger.Level.WARNING, "감사 본체를 저장소 계정으로 쓴다 — 그 계정은 감사 표를 지울 수 있어 "
                        + "\"지울 수 없음\"(AC-N9)을 계정 권한으로 지키지 못한다. platform.audit.clickhouse.user에 INSERT·SELECT만 "
                        + "가진 계정을 준다");
            }
        } catch (IOException e) {
            LOG.log(System.Logger.Level.WARNING, "감사 본체(ClickHouse)에 닿지 못했다 — 표·권한 확인을 정리 주기에 다시 한다: {0}",
                    e.getClass().getName());
        }
    }

    /** 정리 한 번. 실패해도 다음 주기에 다시 한다 — 정리가 멈춰도 전달은 계속된다. */
    private static void upkeep(ClickHouseAuditStore audit, boolean dedicated, AuditCheckpoints checkpoints,
            Supplier<OptionalInt> retentionDays, Path exportRoot, Clock clock) {
        try {
            int days = retentionDays.get().orElse(DEFAULT_RETENTION_DAYS);
            if (audit.hasAdmin()) {
                audit.ensureTable();
                OptionalLong current = audit.retentionDays();
                if (current.isPresent() && current.getAsLong() != days) {
                    audit.applyRetention(days);
                    LOG.log(System.Logger.Level.INFO, "감사 보관 기간을 {0}일 → {1}일로 맞췄다",
                            String.valueOf(current.getAsLong()), String.valueOf(days));
                }
            }
            Optional<AuditDeliverer.Chained> cut = audit.lastExpiring(days, CHECKPOINT_MARGIN_DAYS);
            if (cut.isPresent()) {
                checkpoints.record(new AuditCheckpoints.Checkpoint(cut.get().seq(), cut.get().hash()),
                        cut.get().event().occurredAt());
            }
        } catch (IOException | AuditStorageException | IllegalStateException e) {
            LOG.log(System.Logger.Level.WARNING, "감사 정리(보관 기간·체크포인트)를 못 했다 — 다음 주기에 다시 한다: {0}",
                    e.getClass().getName());
        } catch (RuntimeException e) {
            // 예약 실행기는 예외가 나면 그 일을 다시 부르지 않는다. 정리가 조용히 멈추지 않게 여기서 잡고 남긴다.
            LOG.log(System.Logger.Level.ERROR, "감사 정리 중 예상하지 못한 오류: {0}", e.getClass().getName());
        }
        int purged = AuditJobs.purgeExpired(exportRoot, clock);
        if (purged > 0) {
            LOG.log(System.Logger.Level.INFO, "보관 기간이 지난 감사 CSV {0}개를 지웠다", String.valueOf(purged));
        }
        if (dedicated) {
            try {
                // 기동 때 닿지 못했으면 여기서 처음 본다. 권한이 넓어졌으면(누가 GRANT를 더했다) 크게 남긴다.
                List<String> violations = audit.appendOnlyViolations();
                if (!violations.isEmpty()) {
                    LOG.log(System.Logger.Level.ERROR, "감사 전용 계정이 추가만 하는 계정이 아니다(AC-N9): {0}", violations);
                }
            } catch (IOException e) {
                LOG.log(System.Logger.Level.DEBUG, "감사 계정 권한 확인을 못 했다: {0}", e.getClass().getName());
            }
        }
    }

    /**
     * 전달 한 주기. 쌓인 것이 있으면 이어서 보내고, 본체가 아프면 간격을 늘린다. 자기 자신을 다시 예약한다 — 고정 간격 예약은 늘릴 수 없다.
     */
    private static final class Delivery implements Runnable {

        private final AuditDeliverer deliverer;
        private final AuditLog outbox;
        private final ScheduledExecutorService scheduler;
        private final java.util.concurrent.atomic.AtomicReference<Optional<AuditLog.Backlog>> backlog;
        private Duration delay = DELIVERY_INTERVAL;
        private Instant lastBacklogWarning = Instant.EPOCH;

        Delivery(AuditDeliverer deliverer, AuditLog outbox, ScheduledExecutorService scheduler,
                java.util.concurrent.atomic.AtomicReference<Optional<AuditLog.Backlog>> backlog) {
            this.backlog = backlog;
            this.deliverer = deliverer;
            this.outbox = outbox;
            this.scheduler = scheduler;
        }

        @Override
        public void run() {
            try {
                int moved = 0;
                for (int i = 0; i < MAX_BATCHES_PER_TICK; i++) {
                    int batch = deliverer.deliverOnce();
                    moved += batch;
                    if (batch == 0) {
                        break;
                    }
                }
                AuditLog.Backlog status = outbox.backlogStatus();
                backlog.set(Optional.of(status));
                // 보낸 것이 없는데 남은 것이 있으면 본체 쓰기가 실패했다(AuditDeliverer가 경고를 남겼다). 간격을 늘린다.
                delay = moved == 0 && status.pending() > 0 ? min(delay.multipliedBy(2), MAX_BACKOFF) : DELIVERY_INTERVAL;
                warnIfBacklogged(status.pending());
            } catch (AuditStorageException e) {
                // 아웃박스(PostgreSQL)를 못 읽었다. 설정 변경도 못 하는 상태다 — 간격을 늘려 다시 본다.
                delay = min(delay.multipliedBy(2), MAX_BACKOFF);
                LOG.log(System.Logger.Level.WARNING, "감사 아웃박스를 읽지 못했다: {0}", e.getClass().getName());
            } catch (RuntimeException e) {
                delay = min(delay.multipliedBy(2), MAX_BACKOFF);
                LOG.log(System.Logger.Level.ERROR, "감사 전달 중 예상하지 못한 오류: {0}", e.getClass().getName());
            }
            if (!scheduler.isShutdown()) {
                try {
                    scheduler.schedule(this, delay.toMillis(), TimeUnit.MILLISECONDS);
                } catch (java.util.concurrent.RejectedExecutionException e) {
                    // 닫히는 중이다(close와 경쟁). 다시 예약하지 않는 것이 맞다.
                    LOG.log(System.Logger.Level.DEBUG, "감사 전달을 멈춘다(닫는 중)");
                }
            }
        }

        private void warnIfBacklogged(long backlog) {
            Instant now = Instant.now();
            if (backlog >= BACKLOG_WARNING && now.isAfter(lastBacklogWarning.plus(Duration.ofMinutes(10)))) {
                lastBacklogWarning = now;
                LOG.log(System.Logger.Level.WARNING, "감사 아웃박스 적체 {0}건 — 본체(ClickHouse) 전달이 밀린다(AC-R21)",
                        String.valueOf(backlog));
            }
        }

        private static Duration min(Duration a, Duration b) {
            return a.compareTo(b) <= 0 ? a : b;
        }
    }

    @Override
    public void close() {
        scheduler.ifPresent(running -> {
            running.shutdownNow();
            try {
                if (!running.awaitTermination(5, TimeUnit.SECONDS)) {
                    LOG.log(System.Logger.Level.WARNING, "감사 전달이 5초 안에 멈추지 않았다");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }
}
