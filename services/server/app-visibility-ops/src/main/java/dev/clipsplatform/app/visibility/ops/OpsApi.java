package dev.clipsplatform.app.visibility.ops;

// 운영 API의 입구: /api/v1/ops/* (spec/openapi/ops-metrics.yaml)와, S5부터 수신 설정 API
// (/api/v1/devices*, /api/v1/device-types*, /api/v1/ingest/config/revision, /api/v1/ingest/candidates* —
// device-registry.yaml, ingest-config.yaml, log-onboarding.yaml).
//
// 검색 API(QueryApi)와 같은 방식이다: HTTP 프레임워크 없이 요청 값(ApiRequest)을 받고 출력(StreamSink)에 쓴다.
// 실제 HTTP 바인딩은 조립 모듈(services/server/bootstrap)이 한다.

import dev.clipsplatform.app.visibility.search.ApiRequest;
import dev.clipsplatform.platform.internalauth.InternalToken;
import dev.clipsplatform.app.visibility.search.ApiResponse;
import dev.clipsplatform.app.visibility.search.RequestIdentity;
import dev.clipsplatform.data.ingestconfig.ConfigStorageException;
import dev.clipsplatform.data.ingestconfig.IngestConfig;
import dev.clipsplatform.data.query.QueryExecutor;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.device.registry.RegistryStorageException;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * 운영 API.
 *
 * <table>
 *   <caption>엔드포인트</caption>
 *   <tr><th>경로</th><th>처리</th></tr>
 *   <tr><td>{@code GET /api/v1/ops/pipeline}</td><td>링버퍼의 가장 최근 스냅샷. 첫 수집 전이면 503</td></tr>
 *   <tr><td>{@code GET /api/v1/ops/pipeline/stream}</td><td>SSE. 연결 수 상한을 넘으면 503</td></tr>
 *   <tr><td>{@code GET·POST /api/v1/ops/listeners}, {@code GET·PUT·DELETE /{id}}</td><td>저장된 리스너(PostgreSQL)와
 *       ingest별 실제 상태({@link ListenerEndpoints}, S5)</td></tr>
 *   <tr><td>{@code POST /api/v1/ops/listeners/{id}/test-logs}</td><td>그 리스너로만 테스트 로그({@link TestLogSender})</td></tr>
 *   <tr><td>{@code GET·PUT /api/v1/ops/loadgen}</td><td>loggen 제어 API로 위임({@link LoadgenClient}).
 *       개발 전용 — {@link OpsSettings#loadgenEnabled()}가 꺼져 있으면(제품 기본값) 경로가 없다(404)</td></tr>
 *   <tr><td>장비·장비 유형·설정 리비전·후보</td><td>{@link ConfigApis}</td></tr>
 * </table>
 * 수신 설정 경로는 PostgreSQL이 구성된 server에만 있다. 없으면 503이다(설정 저장소를 쓸 수 없다).
 * 그 밖의 경로·메서드는 404다(405가 문제 유형 등록부에 없다 — QueryApi와 같다).
 *
 * <p>스레드 안전하다. {@link #close()}는 수집을 멈추고 열린 SSE를 정상 종료시킨다.
 */
public final class OpsApi implements AutoCloseable {

    /** 이 API가 맡는 경로의 앞부분. */
    public static final String PREFIX = "/api/v1/ops";

    static final String PIPELINE_PATH = PREFIX + "/pipeline";
    static final String STREAM_PATH = PREFIX + "/pipeline/stream";
    static final String LISTENERS_PATH = PREFIX + "/listeners";
    static final String LISTENER_PREFIX = LISTENERS_PATH + "/";
    static final String LOADGEN_PATH = PREFIX + "/loadgen";
    static final String TEST_LOGS_SUFFIX = "/test-logs";

    private static final System.Logger LOG = System.getLogger(OpsApi.class.getName());

    private final OpsSettings settings;
    private final BoundedHttp http;
    private final PipelineCollector collector;
    private final SnapshotStreams streams;
    /** 비어 있으면 부하 생성 경로를 등록하지 않은 것이다(제품 기본값, IC-R20). */
    private final Optional<LoadgenClient> loadgen;
    /** 비어 있으면 이 server에 설정 저장소(PostgreSQL)가 없다. */
    private final Optional<ConfigApis> configApis;
    private final RequestIdentity identity = RequestIdentity.development();
    /** 일별 저장 사용량 원천(H39, ST-K6). 조립이 저장소에 맞는 것을 꽂는다. 없으면 그 경로가 503이다. */
    private final java.util.concurrent.atomic.AtomicReference<Optional<StorageUsage>> storageUsage =
            new java.util.concurrent.atomic.AtomicReference<>(Optional.empty());
    private final Clock clock;
    /** 상태 평가기 입력 옮기기(H32). 평가 스레드 하나만 쓴다. */
    private final HealthInputs healthInputs;

    /**
     * 수신 설정 묶음의 조립 값.
     *
     * @param config 수신 설정(PostgreSQL)
     * @param executor 장비별 마지막 수신 날짜를 묻는 질의 경로(ClickHouse 일 요약). 없으면 날짜를 모른다
     * @param deviceStaleAfter 장비 "수신 중"/"끊김" 경계(설정 {@code data.ingest.device_status.stale_after}, 기본 300초)
     * @param databases server가 쓰는 DB의 상태 행(ops-metrics.yaml DatabaseStatus)
     */
    public record ConfigWiring(IngestConfig config, Optional<QueryExecutor> executor, Duration deviceStaleAfter,
            Supplier<List<Json>> databases, Optional<dev.clipsplatform.platform.audit.AuditLog> auditOutbox,
            DeviceStaleThreshold staleThreshold, InternalToken internalToken) {

        /** 내부 토큰 없이 — 개발 기본값으로 ingest 내부 API를 부른다(시험). 설치물의 토큰을 꽂는 것은 조립(bootstrap)이다 — FX10. */
        public ConfigWiring(IngestConfig config, Optional<QueryExecutor> executor, Duration deviceStaleAfter,
                Supplier<List<Json>> databases, Optional<dev.clipsplatform.platform.audit.AuditLog> auditOutbox,
                DeviceStaleThreshold staleThreshold) {
            this(config, executor, deviceStaleAfter, databases, auditOutbox, staleThreshold,
                    InternalToken.fromEnvironment(java.util.Map.of()));
        }

        /** 장비별 학습 기준 없이(모든 장비가 기본 끊김 기준). 알람의 학습 문턱을 꽂는 것은 조립(bootstrap)이다. */
        public ConfigWiring(IngestConfig config, Optional<QueryExecutor> executor, Duration deviceStaleAfter,
                Supplier<List<Json>> databases, Optional<dev.clipsplatform.platform.audit.AuditLog> auditOutbox) {
            this(config, executor, deviceStaleAfter, databases, auditOutbox, DeviceStaleThreshold.fixed());
        }

        /**
         * 감사 아웃박스 없이(수신 설정·장비 변경의 감사를 전용 로거에 남긴다). 아웃박스를 꽂는 것은 조립(bootstrap)이다 — 작업 P5.
         */
        public ConfigWiring(IngestConfig config, Optional<QueryExecutor> executor, Duration deviceStaleAfter,
                Supplier<List<Json>> databases) {
            this(config, executor, deviceStaleAfter, databases, Optional.empty());
        }

        /** spec DeviceStatusListResponse.stale_after_seconds 기본값. */
        public static final Duration DEFAULT_DEVICE_STALE_AFTER = Duration.ofSeconds(300);
    }

    private OpsApi(OpsSettings settings, Supplier<String> selfMetrics, Clock clock, Optional<ConfigWiring> wiring) {
        this.settings = settings;
        this.clock = clock;
        this.healthInputs = new HealthInputs(clock);
        this.http = new BoundedHttp(settings.scrapeTimeout());
        this.streams = new SnapshotStreams(settings.streamMaxClients(), settings.streamKeepAlive(),
                settings.streamWriteTimeout());
        this.collector = new PipelineCollector(settings, selfMetrics, clock, http, streams::publish,
                scrapes -> extras(wiring, scrapes));
        if (settings.loadgenEnabled()) {
            // 켜진 server는 관리 API에 닿는 누구나 부하를 임의 주소로 보내게 할 수 있다. 제품 배포에 잘못 켜진 것을
            // 기동 로그에서 바로 알아보게 남긴다.
            LOG.log(System.Logger.Level.WARNING, "부하 생성 API(" + LOADGEN_PATH
                    + ")가 켜져 있다. 개발 전용이다 — 제품 배포에서는 app.visibility.ops.loadgen.enabled를 끈다");
            this.loadgen = Optional.of(new LoadgenClient(settings.loadgenUrl(), settings.loadgenTimeout(), http));
        } else {
            this.loadgen = Optional.empty();
        }
        AuditLog audit = AuditLog.logger(clock);
        this.configApis = wiring.map(w -> new ConfigApis(w.config(), settings.targets(), collector::latest,
                w.executor().map(executor -> new DeviceHistory(executor, clock)), w.deviceStaleAfter(), w.staleThreshold(), audit,
                new ChangeAudit(w.auditOutbox(), audit, clock), clock, settings.streamWriteTimeout(), w.internalToken()));
    }

    /** PipelineSnapshot에 server가 더하는 묶음(S5): 설정 리비전 요약과 DB 상태. */
    private static Map<String, Json> extras(Optional<ConfigWiring> wiring, List<Scrape> scrapes) {
        if (wiring.isEmpty()) {
            return Map.of();
        }
        Map<String, Json> out = new LinkedHashMap<>();
        out.put("config", ConfigStatus.summary(wiring.get().config(), scrapes));
        List<Json> databases = wiring.get().databases().get();
        if (!databases.isEmpty()) {
            out.put("databases", new JsonArray(databases));
        }
        return out;
    }

    /**
     * 만들고 주기 수집을 시작한다. 수신 설정 경로는 없다(503).
     *
     * @param settings 대상·주기·상한
     * @param selfMetrics server 자신의 {@code ProcessMetrics} JSON(같은 프로세스라 HTTP를 거치지 않는다)
     * @param clock 스냅샷 시각
     */
    public static OpsApi start(OpsSettings settings, Supplier<String> selfMetrics, Clock clock) {
        return start(settings, selfMetrics, clock, Optional.empty());
    }

    /**
     * 만들고 주기 수집(1초 지표, 5·10초 표)을 시작한다.
     *
     * @param wiring 수신 설정 묶음. 비어 있으면 그 경로들이 503이다
     */
    public static OpsApi start(OpsSettings settings, Supplier<String> selfMetrics, Clock clock,
            Optional<ConfigWiring> wiring) {
        OpsApi api = new OpsApi(settings, selfMetrics, clock, wiring);
        api.collector.start();
        api.configApis.ifPresent(ConfigApis::start);
        return api;
    }

    /** 주기 수집 없이 만든다. 테스트가 {@link #collectNow()}로 수집 시점을 정한다. */
    static OpsApi manual(OpsSettings settings, Supplier<String> selfMetrics, Clock clock) {
        return new OpsApi(settings, selfMetrics, clock, Optional.empty());
    }

    /** 수신 설정 묶음을 단 수동 API(테스트). 표 수집도 {@link #collectTablesNow()}로 한다. */
    static OpsApi manual(OpsSettings settings, Supplier<String> selfMetrics, Clock clock, ConfigWiring wiring) {
        return new OpsApi(settings, selfMetrics, clock, Optional.of(wiring));
    }

    /** 이 API가 맡는 경로인가. 바인딩이 검색 API와 가를 때 쓴다. */
    public static boolean handles(String path) {
        return path.equals(PREFIX) || path.startsWith(PREFIX + "/") || ConfigApis.handles(path);
    }

    /**
     * 상태 평가기 입력(작업 H32, alerting.md §4.1): 최근 수집 회차의 프로세스 상태와 장비별 마지막 수신. 전송 상태는 비어 있다 —
     * 조립이 전송 모듈의 값을 더한다. 이미 모아 둔 값을 옮기기만 한다(HTTP·DB를 매번 부르지 않는다 — 장비 대장은 10초마다).
     *
     * <p>스레드: 상태 평가 스레드 하나만 부른다(지난 회차의 UDP 버림 수를 기억한다).
     */
    public dev.clipsplatform.data.alerting.HealthReading healthReading() {
        return new dev.clipsplatform.data.alerting.HealthReading(
                collector.latest().map(healthInputs::processes),
                configApis.flatMap(apis -> healthInputs.devices(apis.tables().latest(), apis.config().registry())),
                Optional.empty());
    }

    /**
     * 저장 지연: 최근 수집 회차에서 store 소비자 지연({@code consumers[].lag_seconds})의 최대. 통계 meta {@code data_as_of}(H39)와
     * 주기 룰 구간 끝이 쓴다. 아무도 내지 않거나 수집 전이면 빈 값. 하루를 넘는 값은 하루로 자른다(시계가 틀린 원천 대비).
     *
     * <p>스레드: 여러 스레드가 함께 불러도 된다 — {@link #healthReading()}과 달리 지난 회차 상태를 고치지 않는다.
     */
    public Optional<java.time.Duration> storeLag() {
        return collector.latest().flatMap(HealthInputs::storeLagSeconds)
                .map(seconds -> java.time.Duration.ofMillis(Math.round(Math.min(seconds, 86_400.0) * 1000.0)));
    }

    /**
     * 일별 저장 사용량 원천을 꽂는다(H39). 조립이 저장소(ClickHouse)를 연 뒤 한 번 부른다.
     *
     * @param usage 여러 요청 스레드가 함께 부른다 — 스레드 안전해야 한다
     */
    public void useStorageUsage(StorageUsage usage) {
        storageUsage.set(Optional.of(java.util.Objects.requireNonNull(usage, "usage")));
    }

    /** 지금 한 번 수집한다(테스트). */
    CollectedSnapshot collectNow() {
        return collector.collectOnce();
    }

    /** 실시간 원본 스트림을 지금 한 번 모은다(테스트, 수동 모드는 주기 실행을 띄우지 않는다). */
    void tickUnmatchedNow() {
        configApis.ifPresent(apis -> apis.unmatched().tick());
    }

    /** 지금 한 번 큰 표를 모은다(테스트). */
    void collectTablesNow() {
        configApis.ifPresent(apis -> apis.tables().collect(true));
    }

    /** 링버퍼의 스냅샷(테스트·진단). */
    java.util.List<CollectedSnapshot> recent() {
        return collector.recent();
    }

    /** 열린 SSE 연결 수. */
    int openStreams() {
        return streams.openConnections();
    }

    OpsSettings settings() {
        return settings;
    }

    /**
     * 요청 하나를 처리한다. SSE는 연결이 끝날 때까지 돌아오지 않는다.
     *
     * <p>응답은 {@code sink}로 나간다. 호출자는 이 메서드가 <b>정상으로</b> 돌아오면 응답을 끝맺고, 예외면 끝맺지
     * 않고 연결을 버린다(스트림 도중의 끊김을 정상 종료로 보이지 않게).
     *
     * @throws IOException 출력이 실패했다(클라이언트가 끊었거나, 읽지 않아 끊었다)
     */
    public void handle(ApiRequest request, StreamSink sink) throws IOException {
        // 사람 없이 들어온 요청(시험)은 개발 주체로 남긴다 — HTTP 바인딩은 아래 handle(request, who, sink)를 쓴다.
        handle(request, OpsActor.development(), sink);
    }

    /**
     * 요청 하나를 사람과 함께 처리한다 — 설정 변경 감사의 주체·출발지 IP가 된다(AC-R15). HTTP 바인딩이 쓰는 입구다.
     *
     * @param who 세션의 주체와 연결의 출발지(바인딩이 만든다, 본문에서 받지 않는다)
     * @throws IOException 출력이 실패했다
     */
    public void handle(ApiRequest request, OpsActor who, StreamSink sink) throws IOException {
        handle(request, who, sink, SessionCheck.always());
    }

    /**
     * {@link #handle(ApiRequest, OpsActor, StreamSink)}과 같고, SSE는 쓰기 전에 {@code session}으로 세션을 다시 본다 — 로그아웃·만료·
     * 비활성화·종류 변경 뒤에는 스트림을 닫는다(AC-R6).
     */
    public void handle(ApiRequest request, OpsActor who, StreamSink sink, SessionCheck session) throws IOException {
        java.util.Objects.requireNonNull(who, "who");
        String requestId = OpsProblems.requestId(request);
        if ("GET".equals(request.method()) && STREAM_PATH.equals(request.path())) {
            stream(requestId, sink, session);
            return;
        }
        if ("GET".equals(request.method()) && UnmatchedStream.PATH.equals(request.path())) {
            unmatchedStream(request, requestId, who, sink, session);
            return;
        }
        ApiResponse response;
        try {
            response = route(request, requestId, who);
        } catch (dev.clipsplatform.platform.audit.AuditStorageException e) {
            // 감사 아웃박스를 못 써 변경을 되돌렸다(AC-D13). 원인에 접속 정보가 섞일 수 있어 종류만 남긴다.
            LOG.log(System.Logger.Level.WARNING, "감사 기록 실패로 변경을 되돌렸다: request_id={0}, 원인={1}", requestId,
                    e.getCause() == null ? e.getClass().getName() : e.getCause().getClass().getName());
            response = ChangeAudit.unavailable(requestId);
        } catch (ConfigStorageException | RegistryStorageException e) {
            // spec: PostgreSQL을 쓸 수 없으면 503. 없는 것(404)으로 답하지 않는다. 원인에 접속 정보가 섞일 수 있어 종류만 남긴다.
            LOG.log(System.Logger.Level.WARNING, "설정 저장소 실패: request_id={0}, 원인={1}", requestId,
                    e.getCause() == null ? e.getClass().getName() : e.getCause().getClass().getName());
            response = ConfigProblems.storageUnavailable(requestId);
        } catch (RuntimeException e) {
            // 예상하지 못한 실패다. 원인을 응답에 담지 않는다. request_id로 로그를 찾는다.
            LOG.log(System.Logger.Level.WARNING, "운영 API 처리 실패: request_id={0}, 원인={1}", requestId,
                    e.getClass().getName());
            response = OpsProblems.problem(OpsProblems.INTERNAL_ERROR, "요청을 처리할 수 없다", requestId);
        }
        sink.start(response.status(), response.contentType(), response.headers()).append(response.body());
    }

    private void stream(String requestId, StreamSink sink, SessionCheck session) throws IOException {
        Optional<SnapshotStreams.Connection> connection = streams.open();
        if (connection.isEmpty()) {
            ApiResponse rejected = OpsProblems.problem(OpsProblems.SERVICE_UNAVAILABLE,
                    "SSE 연결이 상한(" + settings.streamMaxClients() + "개)에 닿았거나 서버가 닫는 중이다", requestId);
            sink.start(rejected.status(), rejected.contentType(), rejected.headers()).append(rejected.body());
            return;
        }
        Map<String, String> headers = OpsProblems.requestIdHeader(requestId);
        // 중간 캐시·프록시가 스트림을 모아 두지 않게 한다.
        headers.put("Cache-Control", "no-cache");
        connection.get().run(sink, headers, session);
    }

    /** {@code GET /api/v1/ingest/unmatched/stream} (H13). */
    private void unmatchedStream(ApiRequest request, String requestId, OpsActor who, StreamSink sink,
            SessionCheck session) throws IOException {
        Optional<String> candidate = request.queryParameter("candidate_id");
        ApiResponse rejected = null;
        if (configApis.isEmpty()) {
            rejected = ConfigProblems.notConfigured(requestId);
        } else if (candidate.filter(id -> !id.matches("^[0-9a-f]{32}$")).isPresent()) {
            rejected = Parameters.badRequest(List.of("candidate_id"), requestId);
        }
        Optional<UnmatchedStream.Connection> connection = rejected == null
                ? configApis.get().unmatched().open(candidate, Caller.of(identity, request, requestId, who))
                : Optional.empty();
        if (rejected == null && connection.isEmpty()) {
            rejected = OpsProblems.problem(OpsProblems.SERVICE_UNAVAILABLE, "원본 스트림 연결이 상한("
                    + UnmatchedStream.MAX_CLIENTS + "개)에 닿았거나 서버가 닫는 중이다", requestId);
        }
        if (rejected != null) {
            sink.start(rejected.status(), rejected.contentType(), rejected.headers()).append(rejected.body());
            return;
        }
        Map<String, String> headers = OpsProblems.requestIdHeader(requestId);
        headers.put("Cache-Control", "no-cache");
        connection.get().run(sink, headers, session);
    }

    private ApiResponse route(ApiRequest request, String requestId, OpsActor who) {
        String path = request.path();
        String method = request.method();
        if (PIPELINE_PATH.equals(path) && "GET".equals(method)) {
            return collector.latest()
                    .map(snapshot -> OpsProblems.json(200, snapshot.json(), requestId))
                    .orElseGet(() -> OpsProblems.problem(OpsProblems.SERVICE_UNAVAILABLE,
                            "아직 첫 수집 전이다. 잠시 뒤 다시 부른다", requestId));
        }
        if (StorageDailyEndpoint.PATH.equals(path) && "GET".equals(method)) {
            return StorageDailyEndpoint.handle(request, storageUsage.get(), clock, requestId);
        }
        if (LISTENERS_PATH.equals(path) || path.startsWith(LISTENER_PREFIX)) {
            return listeners(request, requestId, who);
        }
        if (LOADGEN_PATH.equals(path) && loadgen.isPresent()) {
            if ("GET".equals(method)) {
                return loadgen.get().get(requestId);
            }
            if ("PUT".equals(method)) {
                return loadgen.get().put(request.body(), requestId);
            }
        }
        if (ConfigApis.handles(path)) {
            if (configApis.isEmpty()) {
                return ConfigProblems.notConfigured(requestId);
            }
            Optional<ApiResponse> response = configApis.get().route(request,
                    Caller.of(identity, request, requestId, who));
            if (response.isPresent()) {
                return response.get();
            }
        }
        return OpsProblems.problem(OpsProblems.NOT_FOUND, "그런 엔드포인트가 없다", requestId);
    }

    /** {@code /api/v1/ops/listeners*} (S5: 저장한다). */
    private ApiResponse listeners(ApiRequest request, String requestId, OpsActor who) {
        if (configApis.isEmpty()) {
            return ConfigProblems.notConfigured(requestId);
        }
        ListenerEndpoints endpoints = configApis.get().listeners();
        Caller caller = Caller.of(identity, request, requestId, who);
        String path = request.path();
        String method = request.method();
        if (LISTENERS_PATH.equals(path)) {
            return switch (method) {
                case "GET" -> endpoints.list(requestId);
                case "POST" -> endpoints.create(request, requestId, caller);
                default -> notFound(requestId);
            };
        }
        String rest = path.substring(LISTENER_PREFIX.length());
        if (rest.endsWith(TEST_LOGS_SUFFIX) && "POST".equals(method)) {
            String id = rest.substring(0, rest.length() - TEST_LOGS_SUFFIX.length());
            return ListenerView.LISTENER_ID.matcher(id).matches()
                    ? endpoints.testLogs(id, request, requestId, caller.actor())
                    : OpsProblems.problem(OpsProblems.NOT_FOUND, "그런 리스너가 없다", requestId);
        }
        if (rest.contains("/")) {
            return notFound(requestId);
        }
        return switch (method) {
            case "GET" -> endpoints.get(rest, requestId);
            case "PUT" -> endpoints.update(rest, request, requestId, caller);
            case "DELETE" -> endpoints.delete(rest, requestId, caller);
            default -> notFound(requestId);
        };
    }

    private static ApiResponse notFound(String requestId) {
        return OpsProblems.problem(OpsProblems.NOT_FOUND, "그런 엔드포인트가 없다", requestId);
    }

    /** 수집을 멈추고, 열린 SSE를 끝내고, HTTP 클라이언트를 닫는다. 여러 번 불러도 된다. */
    @Override
    public void close() {
        streams.close();
        collector.close();
        configApis.ifPresent(ConfigApis::close);
        http.close();
    }
}
