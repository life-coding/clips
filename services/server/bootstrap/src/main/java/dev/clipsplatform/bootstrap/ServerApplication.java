package dev.clipsplatform.bootstrap;

// 조립 순서 한 곳: 설정 → 엔진 생성·등록(결과 로그) → QueryExecutor·QueryApi → HTTP 기동.
// ServerMain(운영)과 통합 테스트가 같은 길을 쓴다.

import dev.clipsplatform.app.visibility.ops.OpsApi;
import dev.clipsplatform.platform.internalauth.InternalToken;
import dev.clipsplatform.data.alerting.HealthReading;
import dev.clipsplatform.app.visibility.search.QueryApi;
import dev.clipsplatform.app.visibility.search.StreamAbortCounter;
import dev.clipsplatform.device.registry.Device;
import dev.clipsplatform.data.query.QueryEngine;
import dev.clipsplatform.data.query.QueryEngineRegistry;
import dev.clipsplatform.data.query.QueryExecutor;
import dev.clipsplatform.data.query.StoredCategories;
import dev.clipsplatform.data.query.catalog.DisplayDictionaries;
import dev.clipsplatform.data.query.catalog.SearchPresets;
import dev.clipsplatform.data.query.content.ContentBoards;
import dev.clipsplatform.data.query.content.ContentPack;
import dev.clipsplatform.data.query.content.RegisteredDeviceTypes;
import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.data.query.fields.LayeredFieldRegistry;
import dev.clipsplatform.data.query.fields.RuntimeFieldSource;
import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.query.memory.MemoryRecord;
import dev.clipsplatform.data.query.saved.JdbcSavedSearchStore;
import dev.clipsplatform.platform.backup.Backups;
import java.io.IOException;
import java.net.InetAddress;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * 실행 중인 server 프로세스 하나.
 *
 * <p>{@link #close()}는 HTTP를 먼저 멈추고(진행 중인 요청을 유예 시간까지 기다린다) 그 뒤 엔진 자원을 닫는다.
 * 순서가 거꾸로면 마지막 요청들이 닫힌 엔진을 만난다.
 */
final class ServerApplication implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(ServerApplication.class.getName());

    private final QueryServer server;
    private final List<AutoCloseable> engineResources;

    private ServerApplication(QueryServer server, List<AutoCloseable> engineResources) {
        this.server = server;
        this.engineResources = List.copyOf(engineResources);
    }

    /**
     * 설정대로 조립하고 기동한다.
     *
     * @param config 검증을 마친 설정
     * @param memoryRecords {@code memory} 엔진의 레코드. 운영 진입점은 빈 목록이다
     * @param startedNanos 프로세스 시작 시각({@code System.nanoTime()}). 기동에 걸린 시간을 지표로 낸다
     * @return 요청을 받고 있는 프로세스
     * @throws IllegalStateException 등록할 수 있는 엔진이 하나도 없다
     * @throws IOException 바인딩할 수 없다
     */
    static ServerApplication start(ServerConfig config, List<MemoryRecord> memoryRecords, long startedNanos)
            throws IOException {
        LOG.log(System.Logger.Level.INFO, "설정: {0}", config);
        EngineAssembly.Assembled assembled = EngineAssembly.assemble(config, memoryRecords);
        for (EngineAssembly.EngineReport report : assembled.reports()) {
            LOG.log(report.registered() ? System.Logger.Level.INFO : System.Logger.Level.WARNING, report.describe());
        }
        if (assembled.engines().isEmpty()) {
            closeAll(assembled.closeables());
            throw new IllegalStateException("등록할 수 있는 엔진이 하나도 없다. 위의 엔진별 로그를 본다");
        }
        try {
            QueryServer server = serve(config, assembled.engines(), startedNanos);
            return new ServerApplication(server, assembled.closeables());
        } catch (IOException | RuntimeException e) {
            closeAll(assembled.closeables());
            throw e;
        }
    }

    /**
     * 이미 만든 엔진으로 HTTP를 띄운다. 엔진을 직접 만들어 넘기는 테스트가 쓴다.
     *
     * @param engines 등록할 엔진. 첫 번째가 기본 엔진이다. 닫는 책임은 호출자에게 남는다
     */
    static QueryServer serve(ServerConfig config, List<? extends QueryEngine> engines, long startedNanos)
            throws IOException {
        QueryEngineRegistry registry = new QueryEngineRegistry(engines);
        warnIfExposed(config.http());
        Clock clock = Clock.systemUTC();
        // 첫 바이트 뒤에 끊은 응답 수. 바인딩(ApiHandler)이 세고 server 지표의 query 묶음이 읽는다.
        StreamAbortCounter aborts = new StreamAbortCounter(registry.names());
        ServerMetrics metrics = new ServerMetrics(clock, Duration.ofNanos(System.nanoTime() - startedNanos), aborts);
        // 설정 저장소(S5·H9): 구성됐으면 마이그레이션·리비전 초기화·씨앗·LISTEN·내부 포트까지 연다. 실패하면 기동을 멈춘다 —
        // 운영자가 PostgreSQL을 구성했는데 수신 설정 없이 뜨면 장비·리스너 변경이 조용히 503이 된다.
        Optional<ConfigStore> store = config.database().isPresent()
                ? Optional.of(ConfigStore.open(config.database().get(), engines.stream()
                        .filter(engine -> "clickhouse".equals(engine.name())).map(QueryEngine.class::cast).findFirst(),
                        config.internalToken(), clock)) : Optional.empty();
        if (config.internalToken().development()) {
            // 설치물은 systemd 단위가 토큰을 필수로 둬 여기까지 오지 않는다(ServerConfig가 거절한다). 개발 실행만 이 길이다.
            LOG.log(System.Logger.Level.WARNING, "내부 API 토큰(" + InternalToken.ENV_TOKEN
                    + ")이 없어 개발 기본값을 쓴다 — 개발 실행 전용이다");
        }
        store.ifPresent(opened -> LOG.log(System.Logger.Level.INFO,
                "설정 저장소를 열었다. 내부 포트(루프백) {0}", String.valueOf(opened.internalPort())));
        // 검색 필드 목록 = 빌드 목록 + 적용된 사용자 로그 유형의 장비 고유 칸(H13). 저장소 엔진의 칸 위치표도 같은 공급원을 본다.
        FieldRegistry model = SchemaFieldRegistry.load();
        RuntimeFieldSource runtimeFields = store.map(opened -> opened.config().fieldSource(model))
                .orElse(RuntimeFieldSource.NONE);
        for (QueryEngine engine : engines) {
            if (engine instanceof RuntimeFieldSource.Aware aware) {
                aware.useRuntimeFields(runtimeFields);
            }
        }
        FieldRegistry fields = store.isPresent() ? new LayeredFieldRegistry(model, runtimeFields) : model;
        QueryExecutor executor = new QueryExecutor(registry, fields, config.limits());
        // 보안 콘텐츠 화면(H14): 화면의 enabled는 장비 대장(삭제되지 않은 장비의 유형)에서, store.category.*는 기본 엔진의
        // 저장 카테고리에서 판단한다. 설정 저장소가 없으면 대장을 모른다 — 화면을 흐리지 않는다(RegisteredDeviceTypes.UNKNOWN).
        RegisteredDeviceTypes registeredTypes = store.map(ServerApplication::registeredTypes)
                .orElse(RegisteredDeviceTypes.UNKNOWN);
        Optional<Set<String>> storedCategories = engines.get(0) instanceof StoredCategories stored
                ? Optional.of(stored.storedCategories()) : Optional.empty();
        DisplayDictionaries dictionaries = DisplayDictionaries.load();
        ContentBoards contentBoards = new ContentBoards(ContentPack.load(), dictionaries, fields,
                registry.capabilities(registry.defaultEngineName()).orElseThrow(), storedCategories, registeredTypes);
        // 계정·세션·판정(작업 P3). 계정 저장소는 설정 저장소와 같은 DB다(platform 스키마). 실패하면 기동을 멈춘다 —
        // 인증 없이 뜨면 기본 거부(503)로 아무것도 못 한다. 테넌트는 세션의 주체에서만 온다(RequestIdentity).
        AccessAssembly access;
        try {
            access = AccessAssembly.start(config.iam(), store.map(ConfigStore::dataSource), config.alerting().publicUrl(),
                    clock);
        } catch (RuntimeException e) {
            store.ifPresent(ConfigStore::close);
            throw e;
        }
        QueryApi api = new QueryApi(executor, fields, access.identity(), dictionaries,
                SearchPresets.load(dictionaries, fields), contentBoards);
        // 저장된 검색(J42): 설정 저장소와 같은 DB의 data.saved_search. 없으면 꽂지 않고 그 API가 503이다. 마이그레이션이 실패하면 기동을
        // 멈춘다 — 운영자가 PostgreSQL을 구성했는데 저장 검색만 조용히 503이 되면 원인을 찾기 어렵다.
        try {
            store.ifPresent(opened -> api.useSavedSearches(JdbcSavedSearchStore.open(opened.dataSource()), clock));
        } catch (RuntimeException e) {
            store.ifPresent(ConfigStore::close);
            throw e;
        }
        // 작업 실행·감사·내보내기(ADR-0007·0006, SS-D17). PostgreSQL이 있어야 작업 저장소를 만들 수 있다 —
        // 없으면 꽂지 않고, 내보내기 API가 503을 준다(QueryApi.route).
        Optional<JobAssembly> jobs = store.map(opened -> JobAssembly.start(
                opened.dataSource(), executor, fields, api, config.exportDir()));
        if (jobs.isEmpty()) {
            LOG.log(System.Logger.Level.INFO,
                    "작업 실행을 켜지 않았다 — 메타데이터 저장소(PostgreSQL)가 설정되지 않았다. 내보내기는 503이다");
        }

        // 알람(H30): 저장소·처리·통지. PostgreSQL이 있어야 연다 — 없으면 알람 API가 503이다. 내부 포트(/internal/alerting/*)에
        // realtime 발동 경로를 꽂는다.
        Optional<AlertingAssembly> alerting;
        try {
            // 담당자는 계정 저장소에서 찾는다(없는 계정·읽기 관리자·비활성 계정은 담당 지정 422).
            alerting = store.map(opened -> AlertingAssembly.start(opened.dataSource(), config.alerting(),
                    opened.config().deviceTypeCodes(), access.operators(clock), clock));
        } catch (RuntimeException e) {
            jobs.ifPresent(JobAssembly::close);
            store.ifPresent(ConfigStore::close);
            throw e;
        }
        if (store.isPresent() && alerting.isPresent()) {
            store.get().useAlerting(alerting.get().api());
        }

        // 전송(H32): 규칙·전송 리비전·스냅샷, forwarder 지표. 알람과 같은 DB·같은 비밀 값 키(FW-D9). 내부 포트에
        // forwarder의 스냅샷 long-poll·적용 보고 경로를 꽂는다.
        Optional<ForwardingAssembly> forwarding;
        try {
            forwarding = store.flatMap(opened -> alerting.map(assembly -> ForwardingAssembly.start(
                    opened.dataSource(), opened.config(), config.forwarding(), assembly.secrets(), fields,
                    config.internalToken(), clock)));
        } catch (RuntimeException e) {
            alerting.ifPresent(AlertingAssembly::close);
            jobs.ifPresent(JobAssembly::close);
            store.ifPresent(ConfigStore::close);
            throw e;
        }
        if (store.isPresent() && forwarding.isPresent()) {
            store.get().useForwarding(forwarding.get().forwarding().internalApi());
        }

        // 운영 API: 수집 대상의 /internal/metrics를 1초마다 모은다. server 자신은 HTTP 없이 같은 JSON을 쓴다.
        OpsApi ops;
        try {
            ops = OpsApi.start(config.ops(), metrics::json, clock, store.map(opened -> new OpsApi.ConfigWiring(
                    opened.config(), Optional.of(executor), config.database().orElseThrow().deviceStaleAfter(),
                    opened.health()::rows,
                    // 수신 설정·장비 변경의 감사를 변경과 같은 트랜잭션에 넣는다(작업 P5). platform 스키마는 작업 조립이 이미 올렸다.
                    Optional.of(new dev.clipsplatform.platform.audit.AuditLog(opened.dataSource())),
                    // 화면 수신 상태·끊김 기록이 알람과 같은 장비별 끊김 기준을 쓴다(device-registry.yaml "끊김 기준").
                    alerting.map(AlertingAssembly::deviceStaleThreshold)
                            .orElseGet(dev.clipsplatform.app.visibility.ops.DeviceStaleThreshold::fixed),
                    // 후보 격리 원본 조회·재처리는 ingest 내부 API다 — 같은 공유 토큰을 보낸다(FX10).
                    config.internalToken())));
        } catch (RuntimeException e) {
            forwarding.ifPresent(ForwardingAssembly::close);
            alerting.ifPresent(AlertingAssembly::close);
            jobs.ifPresent(JobAssembly::close);
            store.ifPresent(ConfigStore::close);
            throw e;
        }
        // 일별 저장 사용량(H39 ST-K6): 저장소가 ClickHouse면 system.parts에서 잰다. 아니면 그 경로가 503이다.
        storageUsage(config).ifPresent(ops::useStorageUsage);
        // 자료 기준 시각(H39 PA-5): 통계 응답 meta.data_as_of = 지금 − store 소비자 지연. 롤업도 원본 INSERT 때 MV가 채우므로 같은 값이다.
        api.useDataFreshness(() -> ops.storeLag().map(lag -> clock.instant().minus(lag)));
        // 상태 평가기(H32, alerting.md §5.2 #5): 운영 수집기(프로세스·장비)와 전송 상태를 1초마다 읽어 장애 알람을 판정한다.
        // 감사 적체(작업 P5, AC-R21)는 감사 조립이 뒤에 서므로 자리를 먼저 만들고 나중에 채운다. 채우기 전 회차는 "모른다"다.
        java.util.concurrent.atomic.AtomicReference<Optional<AuditAssembly>> auditHolder =
                new java.util.concurrent.atomic.AtomicReference<>(Optional.empty());
        alerting.ifPresent(assembly -> assembly.startHealth(() -> {
            HealthReading reading = ops.healthReading();
            return new HealthReading(reading.processes(), reading.devices(),
                    forwarding.flatMap(assembled -> assembled.forwarding().healthReading()),
                    auditHolder.get().flatMap(AuditAssembly::backlog).map(status ->
                            new HealthReading.AuditReading(status.pending(), status.oldestPendingAt())));
        }));
        // 주기 룰·7일 미리보기(H33, alerting.md §5.2 #9·§4.7): 작업 실행 위에서 ClickHouse에 묻는다. 구간 끝은 store 소비자 지연만큼 당긴다.
        alerting.ifPresent(assembly -> jobs.ifPresent(assembled -> assembly.startJobs(assembled, executor,
                ops::storeLag)));
        // 보고서(H38): 예약·이력·생성 작업·메일. 작업 실행·알람(메일 채널·시스템 알람)·설정 저장소가 다 있어야 연다 — 없으면 보고서 API가 503이다.
        Optional<ReportAssembly> reports;
        try {
            reports = store.flatMap(opened -> alerting.flatMap(assembly -> jobs.map(assembled -> ReportAssembly.start(
                    opened.dataSource(), config, contentBoards, executor, fields, dictionaries, assembly, assembled,
                    clock))));
            // 보고서 이력의 "만든 주체"를 계정 이름으로(reports.yaml trigger.user_name). 담당자 찾기와 같은 계정 조회를 쓴다.
            dev.clipsplatform.data.alerting.OperatorDirectory people = access.operators(clock);
            reports.ifPresent(assembled -> assembled.api().useUserNames((tenantId, userId) -> people.find(tenantId, userId)
                    .flatMap(dev.clipsplatform.data.alerting.Operator::displayName)));
        } catch (RuntimeException e) {
            ops.close();
            forwarding.ifPresent(ForwardingAssembly::close);
            alerting.ifPresent(AlertingAssembly::close);
            jobs.ifPresent(JobAssembly::close);
            store.ifPresent(ConfigStore::close);
            throw e;
        }
        reports.ifPresent(assembly -> assembly.useDataFreshness(ops::storeLag));
        reports.ifPresent(assembly -> store.ifPresent(opened -> assembly.useDeviceOutages(
                opened.config().registry().outages())));
        // 설정 백업(OP2): 모든 모듈의 이관이 끝난 뒤(표가 있어야 한다)에 연다. 비밀 값 상자는 알람 모듈의 것(채널·전송이 같은 키).
        Optional<Backups> backups;
        try {
            AccessAssembly bound = access;
            backups = store.flatMap(opened -> alerting.map(assembly -> BackupAssembly.open(opened.dataSource(), config,
                    assembly.secrets(), clock, bound::reloadSecuritySettings)));
        } catch (RuntimeException e) {
            reports.ifPresent(ReportAssembly::close);
            ops.close();
            forwarding.ifPresent(ForwardingAssembly::close);
            alerting.ifPresent(AlertingAssembly::close);
            jobs.ifPresent(JobAssembly::close);
            store.ifPresent(ConfigStore::close);
            throw e;
        }
        // 감사 본체(작업 P4): 아웃박스 → ClickHouse audit_event 전달, 조회·CSV·무결성 검사. 설정 저장소(아웃박스)가 있어야 연다 —
        // 없으면 감사 API가 503이다. 전용 계정에 지우기 권한이 있으면 기동을 멈춘다(AC-N9).
        Optional<AuditAssembly> audit;
        try {
            audit = store.map(opened -> AuditAssembly.start(config, opened.dataSource(), jobs,
                    access::auditRetentionDays, clock));
            auditHolder.set(audit);
        } catch (RuntimeException e) {
            reports.ifPresent(ReportAssembly::close);
            ops.close();
            forwarding.ifPresent(ForwardingAssembly::close);
            alerting.ifPresent(AlertingAssembly::close);
            jobs.ifPresent(JobAssembly::close);
            store.ifPresent(ConfigStore::close);
            throw e;
        }
        // 원본 보관 기간(FX11, system.yaml §7): 저장소 표의 TTL을 저장소 계정으로 읽고 바꾼다. 바꾸기는 감사(아웃박스)를 먼저 쓴다.
        RetentionApi retention = new RetentionApi(logRetention(config, clock),
                store.map(opened -> RetentionApi.AuditSink.of(new dev.clipsplatform.platform.audit.AuditLog(
                        opened.dataSource()))), clock);
        SystemApi system = new SystemApi(new SystemInfoReader(config.system(), config.report().zone(),
                () -> backups.flatMap(Backups::lastCreated)), backups, retention, clock);
        QueryServer server = QueryServer.start(config.http(), api, ops, metrics, aborts, store, jobs, alerting,
                forwarding, reports, access, config.staticDir(), system, audit);
        LOG.log(System.Logger.Level.INFO, "요청을 받는다: {0}:{1}, 기본 엔진 {2}, 등록 엔진 {3}",
                config.http().host(), String.valueOf(server.port()), registry.defaultEngineName(), registry.names());
        return server;
    }

    /**
     * 장비 대장 → 등록 장비 유형. 요청마다 대장을 읽는다(장비를 처음 등록하면 바로 enabled가 바뀌어야 한다, SC-D4).
     * 장비 수 상한(기본 1만)이 작아 목록 한 번이 싸다.
     */
    private static RegisteredDeviceTypes registeredTypes(ConfigStore opened) {
        return tenantId -> {
            Set<Long> codes = new TreeSet<>();
            for (Device device : opened.config().registry().liveDevices(tenantId)) {
                codes.add(device.deviceTypeCode());
            }
            return Optional.of(codes);
        };
    }

    /**
     * 원본 보관 기간(FX11). 저장소 계정(이미 로그 DB 전체 권한)으로 표 TTL을 바꾼다 — 권한을 넓히지 않는다. ClickHouse 저장소가 아니면 빈 값.
     */
    private static java.util.Optional<dev.clipsplatform.data.store.clickhouse.retention.LogRetention> logRetention(
            ServerConfig config, Clock clock) {
        if (!config.engines().contains(EngineAssembly.CLICKHOUSE) || !config.storeProperties()
                .containsKey(dev.clipsplatform.data.store.clickhouse.writer.ClickHouseStoreSettings.PREFIX + "database")) {
            return java.util.Optional.empty();
        }
        var base = dev.clipsplatform.data.store.clickhouse.writer.ClickHouseStoreSettings.from(config.storeProperties());
        var connection = new dev.clipsplatform.data.store.clickhouse.http.ClickHouseConnection(base.url(), base.database(),
                base.user(), base.password(), base.connectTimeout(), base.requestTimeout());
        return java.util.Optional.of(new dev.clipsplatform.data.store.clickhouse.retention.LogRetention(
                dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout.load(),
                new dev.clipsplatform.data.store.clickhouse.retention.ClickHouseRetentionStore(connection), clock));
    }

    /** 저장소 계정으로 system.parts를 읽는 일별 사용량. ClickHouse 저장소가 아니면 빈 값(감사 본체 조립과 같은 판단). */
    private static java.util.Optional<dev.clipsplatform.app.visibility.ops.StorageUsage> storageUsage(ServerConfig config) {
        if (!config.engines().contains(EngineAssembly.CLICKHOUSE) || !config.storeProperties()
                .containsKey(dev.clipsplatform.data.store.clickhouse.writer.ClickHouseStoreSettings.PREFIX + "database")) {
            return java.util.Optional.empty();
        }
        var base = dev.clipsplatform.data.store.clickhouse.writer.ClickHouseStoreSettings.from(config.storeProperties());
        return java.util.Optional.of(new ClickHouseStorageUsage(new dev.clipsplatform.data.store.clickhouse.http
                .ClickHouseConnection(base.url(), base.database(), base.user(), base.password(), base.connectTimeout(),
                        base.requestTimeout()),
                // 상태 표 목록은 저장 콘텐츠(storage.properties)에서 — 새 장비 유형의 상태 표도 일별 사용량에 든다.
                ClickHouseStorageUsage.stateTables(dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout.load())));
    }

    /** 실제로 바인딩한 포트. */
    int port() {
        return server.port();
    }

    /** 설정 저장소의 내부 포트. PostgreSQL을 구성하지 않았으면 빈 값. */
    Optional<Integer> internalPort() {
        return server.internalPort();
    }

    @Override
    public void close() {
        server.close();
        closeAll(engineResources);
    }

    /**
     * MVP 콘솔은 HTTP다(AC-D11) — 루프백 밖으로 바인딩하면 비밀번호·세션 쿠키가 망에서 평문으로 흐른다. 막지는 않지만
     * (어플라이언스는 관리망에 연다) 시작 로그에 분명히 남긴다(docs/spec/access.md §4.7 "MVP 동안의 위험").
     */
    private static void warnIfExposed(ServerConfig.HttpSettings http) {
        boolean loopback;
        try {
            loopback = InetAddress.getByName(http.host()).isLoopbackAddress();
        } catch (IOException e) {
            // 이름을 풀 수 없으면 바인딩도 실패한다. 경고는 안전한 쪽(외부로 본다)으로 남긴다.
            loopback = false;
        }
        if (!loopback) {
            LOG.log(System.Logger.Level.WARNING, "루프백이 아닌 주소({0})로 바인딩한다. 콘솔은 HTTP라 "
                    + "비밀번호·세션 쿠키가 평문으로 흐른다 — 관리망에서만 열거나 앞에 HTTPS 프록시를 둔다", http.host());
        }
    }

    private static void closeAll(List<AutoCloseable> resources) {
        for (AutoCloseable resource : resources) {
            try {
                resource.close();
            } catch (Exception e) {
                // 종료 중이다. 나머지 자원도 닫아야 하므로 기록만 하고 계속한다.
                LOG.log(System.Logger.Level.WARNING, "엔진 자원을 닫지 못했다: {0}", e.getClass().getName());
            }
        }
    }
}
