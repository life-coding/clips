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
import java.util.function.Supplier;

/** 엔드포인트 묶음과 그 수명(표 수집기·테스트 로그·재처리 대기). 스레드 안전하다. */
final class ConfigApis implements AutoCloseable {

    /** ingest-config.yaml getConfigRevision. */
    static final String CONFIG_REVISION_PATH = "/api/v1/ingest/config/revision";

    private final IngestConfig config;
    private final IngestTables tables;
    private final TestLogSender testLogs;
    private final ListenerEndpoints listeners;
    private final DeviceEndpoints devices;
    private final DeviceTypeEndpoints deviceTypes;
    private final CandidateEndpoints candidates;
    private final Supplier<Optional<CollectedSnapshot>> latest;

    /**
     * @param targets 수집 대상(ingest만 쓴다)
     * @param latest 1초 수집의 최신 스냅샷
     * @param history 장비별 마지막 수신 날짜(ClickHouse 일 요약). 없으면 날짜를 모른다
     * @param deviceStaleAfter 장비 "수신 중"과 "끊김"의 경계(device-registry.yaml stale_after_seconds)
     */
    ConfigApis(IngestConfig config, List<ScrapeTarget> targets, Supplier<Optional<CollectedSnapshot>> latest,
            Optional<DeviceHistory> history, Duration deviceStaleAfter, AuditLog audit, Clock clock) {
        this.config = config;
        this.latest = latest;
        this.tables = new IngestTables(targets, clock);
        this.testLogs = new TestLogSender(config, latest, audit, clock);
        this.listeners = new ListenerEndpoints(config, latest, audit, testLogs);
        this.devices = new DeviceEndpoints(config, tables, history, deviceStaleAfter, audit, clock);
        this.deviceTypes = new DeviceTypeEndpoints(config, audit);
        this.candidates = new CandidateEndpoints(config, tables, audit, clock);
    }

    /** 표 수집을 시작한다. */
    void start() {
        tables.start();
    }

    IngestConfig config() {
        return config;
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
                || CandidateEndpoints.handles(path) || CONFIG_REVISION_PATH.equals(path);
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
            return candidates.route(request, caller);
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
        candidates.close();
        testLogs.close();
        tables.close();
    }
}
