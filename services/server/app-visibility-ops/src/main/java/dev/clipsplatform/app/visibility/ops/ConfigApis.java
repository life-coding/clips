package dev.clipsplatform.app.visibility.ops;

// 수신 설정 API 묶음(S5·H9): 리스너 저장·테스트 로그, 장비 대장, 장비 유형, 설정 리비전, 후보·격리분.
// PostgreSQL이 구성된 server에만 있다. 없으면 OpsApi가 이 경로들에 503을 준다.

import dev.clipsplatform.app.visibility.search.ApiRequest;
import dev.clipsplatform.app.visibility.search.ApiResponse;
import dev.clipsplatform.data.ingestconfig.IngestConfig;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** 엔드포인트 묶음과 그 수명(표 수집기·테스트 로그·재처리 대기). 스레드 안전하다. */
final class ConfigApis implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(ConfigApis.class.getName());

    /** ingest-config.yaml getConfigRevision. */
    static final String CONFIG_REVISION_PATH = "/api/v1/ingest/config/revision";

    private final IngestConfig config;
    private final IngestTables tables;
    private final TestLogSender testLogs;
    private final ListenerEndpoints listeners;
    private final DeviceEndpoints devices;
    private final DeviceTypeEndpoints deviceTypes;
    private final CandidateEndpoints candidates;
    private final LogTypeEndpoints logTypes;
    private final UnmatchedStream unmatched;
    /** 장비 끊김 기록(H39). settler 스레드 하나에서만 돈다. */
    private final OutageRecorder outages;
    private final Supplier<Optional<CollectedSnapshot>> latest;
    /** 로그 유형 적용 결과 반영(settle) 주기 실행. 화면이 묻지 않아도 실패한 묶음을 되돌리게 한다. */
    private final ScheduledExecutorService settler = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("log-type-settle").daemon(true).factory());

    /**
     * @param targets 수집 대상(ingest만 쓴다)
     * @param latest 1초 수집의 최신 스냅샷
     * @param history 장비별 마지막 수신 날짜(ClickHouse 일 요약). 없으면 날짜를 모른다
     * @param deviceStaleAfter 기본 끊김 기준(device-registry.yaml 응답 stale_after_seconds)
     * @param staleThreshold 장비별 끊김 기준 — 수신 상태와 끊김 기록이 같은 것을 쓴다(알람과 같은 학습 문턱)
     * @param changes 수신 설정·장비 변경의 감사(변경과 같은 트랜잭션, 작업 P5)
     * @param streamWriteTimeout SSE 쓰기 하나가 막혀도 되는 시간(실시간 원본 스트림)
     * @param internalToken ingest 내부 API(/internal/quarantine*)에 보낼 공유 토큰(FX10)
     */
    ConfigApis(IngestConfig config, List<ScrapeTarget> targets, Supplier<Optional<CollectedSnapshot>> latest,
            Optional<DeviceHistory> history, Duration deviceStaleAfter, DeviceStaleThreshold staleThreshold, AuditLog audit,
            ChangeAudit changes, Clock clock, Duration streamWriteTimeout,
            dev.clipsplatform.platform.internalauth.InternalToken internalToken) {
        this.config = config;
        this.latest = latest;
        this.tables = new IngestTables(targets, clock);
        this.testLogs = new TestLogSender(config, latest, audit, clock);
        this.listeners = new ListenerEndpoints(config, latest, changes, testLogs);
        this.devices = new DeviceEndpoints(config, tables, history, deviceStaleAfter, staleThreshold, changes, clock);
        this.outages = new OutageRecorder(OutageRecorder.Store.of(config.registry()), tables::latest, deviceStaleAfter,
                staleThreshold, clock);
        this.deviceTypes = new DeviceTypeEndpoints(config, changes);
        this.candidates = new CandidateEndpoints(config, tables, audit, clock, internalToken);
        this.logTypes = new LogTypeEndpoints(config, changes, clock);
        this.unmatched = new UnmatchedStream(candidates, audit, clock, streamWriteTimeout);
    }

    /** 적용 결과 반영 주기. ingest 지표 수집(1초)과 적용 보고보다 느려도 되고, 반영 목표(5초, IC-N8)와 같은 크기다. */
    static final Duration SETTLE_INTERVAL = Duration.ofSeconds(5);

    /** 표 수집을 시작한다. */
    void start() {
        tables.start();
        unmatched.start();
        settler.scheduleWithFixedDelay(this::settleQuietly, SETTLE_INTERVAL.toMillis(), SETTLE_INTERVAL.toMillis(),
                TimeUnit.MILLISECONDS);
        // 끊김 기록은 장비별 수신 표 주기(5초)와 같은 간격이면 충분하다 — 표가 그보다 자주 바뀌지 않는다.
        settler.scheduleWithFixedDelay(this::recordOutagesQuietly, SETTLE_INTERVAL.toMillis(), SETTLE_INTERVAL.toMillis(),
                TimeUnit.MILLISECONDS);
    }

    /**
     * 진행 중인 로그 유형 적용을 ingest 상태(적용 보고·지표 중 늦은 것)로 끝낸다 — applied, 또는 failed와 되돌림.
     *
     * @throws dev.clipsplatform.data.ingestconfig.ConfigStorageException DB 실패
     */
    void settle() {
        List<Scrape> scrapes = latest.get().map(CollectedSnapshot::scrapes).orElse(List.of());
        config.logTypes().settle(config.reports().status(config.serverRevision(), ConfigStatus.observations(scrapes)),
                IngestConfig.SYSTEM_ACTOR);
    }

    private void settleQuietly() {
        try {
            settle();
        } catch (RuntimeException e) {
            // 주기 실행이 예외로 끝나면 다시 돌지 않는다(ScheduledExecutorService). 남기고 다음 주기에 다시 한다.
            LOG.log(System.Logger.Level.WARNING, "로그 유형 적용 결과를 반영하지 못했다: {0}", e.getClass().getName());
        }
    }

    private void recordOutagesQuietly() {
        try {
            outages.tick();
        } catch (RuntimeException e) {
            // 주기 실행이 예외로 끝나면 다시 돌지 않는다. 남기고 다음 주기에 다시 한다.
            LOG.log(System.Logger.Level.WARNING, "장비 끊김 기록 회차가 실패했다: {0}", e.getClass().getName());
        }
    }

    IngestConfig config() {
        return config;
    }

    UnmatchedStream unmatched() {
        return unmatched;
    }

    ListenerEndpoints listeners() {
        return listeners;
    }

    IngestTables tables() {
        return tables;
    }

    /** 이 묶음의 경로인가(리스너 경로는 OpsApi가 따로 본다). */
    static boolean handles(String path) {
        return DeviceEndpoints.handles(path) || DeviceTypeEndpoints.handles(path)
                || CandidateEndpoints.handles(path) || LogTypeEndpoints.handles(path) || UnmatchedStream.PATH.equals(path)
                || CONFIG_REVISION_PATH.equals(path);
    }

    /**
     * 장비·장비 유형·후보·리비전 요청.
     *
     * @return 맡지 않는 메서드·경로면 빈 값
     */
    Optional<ApiResponse> route(ApiRequest request, Caller caller) {
        String path = request.path();
        if (DeviceEndpoints.handles(path)) {
            return devices.route(request, caller);
        }
        if (DeviceTypeEndpoints.handles(path)) {
            return deviceTypes.route(request, caller);
        }
        if (CandidateEndpoints.handles(path)) {
            // 후보 상태(registered)와 재처리 조건이 적용 결과에 기댄다. 보기 전에 반영한다.
            settle();
            return candidates.route(request, caller);
        }
        if (LogTypeEndpoints.handles(path)) {
            settle();
            return logTypes.route(request, caller);
        }
        if (CONFIG_REVISION_PATH.equals(path) && "GET".equals(request.method())) {
            List<Scrape> scrapes = latest.get().map(CollectedSnapshot::scrapes).orElse(List.of());
            return Optional.of(OpsProblems.json(200, ConfigStatus.revision(config, scrapes).toJson(),
                    caller.requestId()));
        }
        return Optional.empty();
    }

    @Override
    public void close() {
        settler.shutdownNow();
        unmatched.close();
        candidates.close();
        testLogs.close();
        tables.close();
    }
}
