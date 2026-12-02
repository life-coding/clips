package dev.clipsplatform.bootstrap;

// 조립 순서 한 곳: 설정 → 엔진 생성·등록(결과 로그) → QueryExecutor·QueryApi → HTTP 기동.
// ServerMain(운영)과 통합 테스트가 같은 길을 쓴다.

import dev.clipsplatform.app.visibility.ops.OpsApi;
import dev.clipsplatform.app.visibility.search.QueryApi;
import dev.clipsplatform.app.visibility.search.StreamAbortCounter;
import dev.clipsplatform.app.visibility.search.RequestIdentity;
import dev.clipsplatform.data.query.QueryEngine;
import dev.clipsplatform.data.query.QueryEngineRegistry;
import dev.clipsplatform.data.query.QueryExecutor;
import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.query.memory.MemoryRecord;
import java.io.IOException;
import java.net.InetAddress;
import java.time.Clock;
import java.time.Duration;
import java.util.List;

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
        FieldRegistry fields = SchemaFieldRegistry.load();
        // 인증은 PoC 범위 밖이다. 온프레미스 기본 테넌트(tenant_id = 0)로 채운다(H4 결정, ADR-0002).
        QueryApi api = new QueryApi(new QueryExecutor(registry, fields, config.limits()), fields,
                RequestIdentity.development());
        warnIfExposed(config.http());
        Clock clock = Clock.systemUTC();
        // 첫 바이트 뒤에 끊은 응답 수. 바인딩(ApiHandler)이 세고 server 지표의 query 묶음이 읽는다.
        StreamAbortCounter aborts = new StreamAbortCounter(registry.names());
        ServerMetrics metrics = new ServerMetrics(clock, Duration.ofNanos(System.nanoTime() - startedNanos), aborts);
        // 운영 API: 수집 대상의 /internal/metrics를 1초마다 모은다. server 자신은 HTTP 없이 같은 JSON을 쓴다.
        OpsApi ops = OpsApi.start(config.ops(), metrics::json, clock);
        QueryServer server = QueryServer.start(config.http(), api, ops, metrics, aborts);
        LOG.log(System.Logger.Level.INFO, "요청을 받는다: {0}:{1}, 기본 엔진 {2}, 등록 엔진 {3}",
                config.http().host(), String.valueOf(server.port()), registry.defaultEngineName(), registry.names());
        return server;
    }

    /** 실제로 바인딩한 포트. */
    int port() {
        return server.port();
    }

    @Override
    public void close() {
        server.close();
        closeAll(engineResources);
    }

    /**
     * 인증이 없으므로 루프백 밖으로 바인딩하면 같은 네트워크의 누구나 모든 로그를 검색할 수 있다. 막지는 않지만
     * (배포 시험에 필요할 수 있다) 시작 로그에 분명히 남긴다(H4 결정).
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
            LOG.log(System.Logger.Level.WARNING, "루프백이 아닌 주소({0})로 바인딩한다. v0에는 인증이 없다 — "
                    + "이 주소에 닿는 누구나 tenant_id=0의 모든 로그를 검색할 수 있다", http.host());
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
