package dev.clipsplatform.app.visibility.ops;

// 운영 API의 입구: /api/v1/ops/* (spec/openapi/ops-metrics.yaml).
//
// 검색 API(QueryApi)와 같은 방식이다: HTTP 프레임워크 없이 요청 값(ApiRequest)을 받고 출력(StreamSink)에 쓴다.
// 실제 HTTP 바인딩은 조립 모듈(services/server/bootstrap)이 한다.

import dev.clipsplatform.app.visibility.search.ApiRequest;
import dev.clipsplatform.app.visibility.search.ApiResponse;
import dev.clipsplatform.data.query.json.JsonObject;
import java.io.IOException;
import java.time.Clock;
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
 *   <tr><td>{@code GET /api/v1/ops/listeners}, {@code /{id}}</td><td>ingest 지표에서 만든 목록. 행마다
 *       {@code process}·{@code instance}. {@code /{id}}는 {@code instance} 인자로 고른다</td></tr>
 *   <tr><td>{@code POST /api/v1/ops/listeners}, {@code DELETE /{id}}</td>
 *       <td>ingest의 {@code /internal/listeners}로 위임({@link ListenerControl}, S4)</td></tr>
 *   <tr><td>{@code GET·PUT /api/v1/ops/loadgen}</td><td>loggen 제어 API로 위임({@link LoadgenClient}).
 *       개발 전용 — {@link OpsSettings#loadgenEnabled()}가 꺼져 있으면(제품 기본값) 경로가 없다(404)</td></tr>
 * </table>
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

    private static final System.Logger LOG = System.getLogger(OpsApi.class.getName());

    private final OpsSettings settings;
    private final BoundedHttp http;
    private final PipelineCollector collector;
    private final SnapshotStreams streams;
    /** 비어 있으면 부하 생성 경로를 등록하지 않은 것이다(제품 기본값, IC-R20). */
    private final Optional<LoadgenClient> loadgen;
    private final ListenerControl listeners;

    private OpsApi(OpsSettings settings, Supplier<String> selfMetrics, Clock clock) {
        this.settings = settings;
        this.http = new BoundedHttp(settings.scrapeTimeout());
        this.streams = new SnapshotStreams(settings.streamMaxClients(), settings.streamKeepAlive(),
                settings.streamWriteTimeout());
        this.collector = new PipelineCollector(settings, selfMetrics, clock, http, streams::publish);
        if (settings.loadgenEnabled()) {
            // 켜진 server는 관리 API에 닿는 누구나 부하를 임의 주소로 보내게 할 수 있다. 제품 배포에 잘못 켜진 것을
            // 기동 로그에서 바로 알아보게 남긴다.
            LOG.log(System.Logger.Level.WARNING, "부하 생성 API(" + LOADGEN_PATH
                    + ")가 켜져 있다. 개발 전용이다 — 제품 배포에서는 app.visibility.ops.loadgen.enabled를 끈다");
            this.loadgen = Optional.of(new LoadgenClient(settings.loadgenUrl(), settings.loadgenTimeout(), http));
        } else {
            this.loadgen = Optional.empty();
        }
        this.listeners = new ListenerControl(settings.targets(), settings.listenersTimeout(), http,
                this::reportedInstance);
    }

    /** 대상이 최근 지표에 적은 instance. 설정에 instance가 없을 때 위임 대상을 고르는 데 쓴다. */
    private Optional<String> reportedInstance(ScrapeTarget target) {
        return collector.latest().flatMap(snapshot -> snapshot.scrapes().stream()
                .filter(scrape -> scrape.target().equals(target)).findFirst())
                .flatMap(SnapshotAssembler::instanceOf);
    }

    /**
     * 만들고 주기 수집을 시작한다.
     *
     * @param settings 대상·주기·상한
     * @param selfMetrics server 자신의 {@code ProcessMetrics} JSON(같은 프로세스라 HTTP를 거치지 않는다)
     * @param clock 스냅샷 시각
     */
    public static OpsApi start(OpsSettings settings, Supplier<String> selfMetrics, Clock clock) {
        OpsApi api = new OpsApi(settings, selfMetrics, clock);
        api.collector.start();
        return api;
    }

    /** 주기 수집 없이 만든다. 테스트가 {@link #collectNow()}로 수집 시점을 정한다. */
    static OpsApi manual(OpsSettings settings, Supplier<String> selfMetrics, Clock clock) {
        return new OpsApi(settings, selfMetrics, clock);
    }

    /** 이 API가 맡는 경로인가. 바인딩이 검색 API와 가를 때 쓴다. */
    public static boolean handles(String path) {
        return path.equals(PREFIX) || path.startsWith(PREFIX + "/");
    }

    /** 지금 한 번 수집한다(테스트). */
    CollectedSnapshot collectNow() {
        return collector.collectOnce();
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
        String requestId = OpsProblems.requestId(request);
        if ("GET".equals(request.method()) && STREAM_PATH.equals(request.path())) {
            stream(requestId, sink);
            return;
        }
        ApiResponse response;
        try {
            response = route(request, requestId);
        } catch (RuntimeException e) {
            // 예상하지 못한 실패다. 원인을 응답에 담지 않는다. request_id로 로그를 찾는다.
            LOG.log(System.Logger.Level.WARNING, "운영 API 처리 실패: request_id={0}, 원인={1}", requestId,
                    e.getClass().getName());
            response = OpsProblems.problem(OpsProblems.INTERNAL_ERROR, "요청을 처리할 수 없다", requestId);
        }
        sink.start(response.status(), response.contentType(), response.headers()).append(response.body());
    }

    private void stream(String requestId, StreamSink sink) throws IOException {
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
        connection.get().run(sink, headers);
    }

    private ApiResponse route(ApiRequest request, String requestId) {
        String path = request.path();
        String method = request.method();
        if (PIPELINE_PATH.equals(path) && "GET".equals(method)) {
            return collector.latest()
                    .map(snapshot -> OpsProblems.json(200, snapshot.json(), requestId))
                    .orElseGet(() -> OpsProblems.problem(OpsProblems.SERVICE_UNAVAILABLE,
                            "아직 첫 수집 전이다. 잠시 뒤 다시 부른다", requestId));
        }
        if (LISTENERS_PATH.equals(path)) {
            if ("GET".equals(method)) {
                return collector.latest()
                        .map(snapshot -> OpsProblems.json(200, ListenerView.list(snapshot).toJson(), requestId))
                        .orElseGet(() -> OpsProblems.problem(OpsProblems.SERVICE_UNAVAILABLE,
                                "아직 첫 수집 전이다. 잠시 뒤 다시 부른다", requestId));
            }
            if ("POST".equals(method)) {
                return listeners.create(request, requestId);
            }
        }
        if (path.startsWith(LISTENER_PREFIX)) {
            String id = path.substring(LISTENER_PREFIX.length());
            if ("GET".equals(method)) {
                return listener(id, request.queryParameter("instance"), requestId);
            }
            if ("DELETE".equals(method)) {
                return listeners.delete(id, request, requestId);
            }
        }
        if (LOADGEN_PATH.equals(path) && loadgen.isPresent()) {
            if ("GET".equals(method)) {
                return loadgen.get().get(requestId);
            }
            if ("PUT".equals(method)) {
                return loadgen.get().put(request.body(), requestId);
            }
        }
        return OpsProblems.problem(OpsProblems.NOT_FOUND, "그런 엔드포인트가 없다", requestId);
    }

    /**
     * 리스너 하나. 같은 id가 여러 ingest에 있으면 {@code instance}로 고르고, 생략했는데 여럿이 걸리면 400이다.
     * 수집하지 않는 instance 이름도 400이다(ops-metrics.yaml {@code ListenerInstance}).
     */
    private ApiResponse listener(String id, Optional<String> instance, String requestId) {
        // id 규칙(Listener.id)에 맞지 않으면 그런 리스너는 있을 수 없다. 입력을 응답 문장에 넣지 않는다.
        if (!ListenerView.LISTENER_ID.matcher(id).matches()) {
            return OpsProblems.problem(OpsProblems.NOT_FOUND, "그런 리스너가 없다", requestId);
        }
        Optional<CollectedSnapshot> latest = collector.latest();
        if (latest.isEmpty()) {
            return OpsProblems.problem(OpsProblems.SERVICE_UNAVAILABLE, "아직 첫 수집 전이다. 잠시 뒤 다시 부른다",
                    requestId);
        }
        if (instance.isPresent() && !ListenerView.instances(latest.get()).contains(instance.get())) {
            return OpsProblems.problem(OpsProblems.BAD_REQUEST, "server가 수집하는 ingest의 instance가 아니다",
                    requestId);
        }
        List<JsonObject> found = ListenerView.find(latest.get(), id, instance);
        if (found.size() > 1) {
            return OpsProblems.problem(OpsProblems.BAD_REQUEST,
                    "같은 id의 리스너가 여러 ingest에 있다. instance 질의 인자로 고른다", requestId);
        }
        return found.isEmpty()
                ? OpsProblems.problem(OpsProblems.NOT_FOUND, "그런 리스너가 없다", requestId)
                : OpsProblems.json(200, found.get(0).toJson(), requestId);
    }

    /** 수집을 멈추고, 열린 SSE를 끝내고, HTTP 클라이언트를 닫는다. 여러 번 불러도 된다. */
    @Override
    public void close() {
        streams.close();
        collector.close();
        http.close();
    }
}
