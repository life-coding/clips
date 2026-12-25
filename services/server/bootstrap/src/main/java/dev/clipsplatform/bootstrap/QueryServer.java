package dev.clipsplatform.bootstrap;

// HTTP 서버 하나: QueryApi + OpsApi(/api/v1/ops) + /internal/metrics + (설정하면) 콘솔 정적 파일. 기동과 정상 종료를 맡는다.
// JDK 내장 HttpServer + 가상 스레드(H4 결정). 요청 하나가 엔진 응답을 기다리며 블록해도 플랫폼 스레드를 잡지 않는다.

import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import dev.clipsplatform.app.visibility.ops.OpsApi;
import dev.clipsplatform.app.visibility.search.QueryApi;
import dev.clipsplatform.app.visibility.search.StreamAbortCounter;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 실행 중인 HTTP 서버.
 *
 * <p>엔진의 생명주기는 이 클래스가 아니라 조립한 쪽({@link ServerMain})이 가진다. 테스트가 엔진을 직접 만들어
 * 넘길 수 있게 하기 위해서다.
 *
 * <p>{@link #close()}는 한 번만 효과가 있고 스레드 안전하다(종료 훅과 테스트가 함께 부를 수 있다).
 */
final class QueryServer implements AutoCloseable {

    /**
     * 연결 대기열 길이. 0이면 OS 기본값을 쓴다. PoC의 동시 사용자(콘솔 몇 개, bench)로는 기본값으로 충분하다.
     */
    private static final int BACKLOG = 0;

    private static final System.Logger LOG = System.getLogger(QueryServer.class.getName());

    private final HttpServer server;
    private final ExecutorService executor;
    private final Duration shutdownGrace;
    private final OpsApi ops;
    /** 운영 API 뒤에 닫을 자원(설정 저장소). 요청 처리가 다 끝난 뒤에 닫아야 마지막 요청이 닫힌 DB를 만나지 않는다. */
    private final Optional<ConfigStore> afterClose;
    /**
     * 작업 실행기. 요청 처리가 끝난 뒤, <b>설정 저장소보다 먼저</b> 닫는다 — 돌던 작업이 DB를 쓰는 중에
     * 저장소가 닫히면 마지막 상태를 못 적는다.
     */
    private final Optional<JobAssembly> jobs;
    /** 알람 통지 발송기(H30). 작업 실행기처럼 설정 저장소보다 먼저 닫는다 — 발송 기록이 DB를 쓴다. */
    private final Optional<AlertingAssembly> alerting;
    /** 전송 모듈(H32). 알람처럼 설정 저장소보다 먼저 닫는다 — 이름 표 반영·지표 수집 스레드가 DB·forwarder를 부른다. */
    private final Optional<ForwardingAssembly> forwarding;
    /** 보고서(H38). 작업 실행기보다 먼저 닫는다 — 예약 깨우기가 작업을 만들지 않게. */
    private final Optional<ReportAssembly> reports;
    /** 감사 전달(작업 P4). 작업 실행기처럼 설정 저장소보다 먼저 닫는다 — 전달기가 아웃박스(PostgreSQL)를 쓴다. */
    private final Optional<AuditAssembly> audit;
    private final AtomicBoolean closed = new AtomicBoolean();

    private QueryServer(HttpServer server, ExecutorService executor, Duration shutdownGrace, OpsApi ops,
            Optional<ConfigStore> afterClose, Optional<JobAssembly> jobs, Optional<AlertingAssembly> alerting,
            Optional<ForwardingAssembly> forwarding, Optional<ReportAssembly> reports, Optional<AuditAssembly> audit) {
        this.audit = audit;
        this.reports = reports;
        this.forwarding = forwarding;
        this.alerting = alerting;
        this.jobs = jobs;
        this.server = server;
        this.executor = executor;
        this.shutdownGrace = shutdownGrace;
        this.ops = ops;
        this.afterClose = afterClose;
    }

    /**
     * 바인딩하고 요청을 받기 시작한다.
     *
     * @param http 주소·포트·본문 상한·종료 유예
     * @param api 검색·통계 API
     * @param ops 운영 API. 이 서버가 닫을 때 함께 닫는다(바인딩에 실패해도 닫는다)
     * @param metrics server 자신의 지표({@code /internal/metrics})
     * @param aborts 첫 바이트 뒤에 끊은 응답 수. 바인딩이 센다
     * @param afterClose 이 서버를 닫을 때 맨 끝에 닫을 설정 저장소. 바인딩에 실패해도 닫는다
     * @param jobs 작업 실행기. 설정 저장소보다 먼저 닫는다
     * @param alerting 알람 모듈. 설정 저장소보다 먼저 닫는다
     * @param forwarding 전송 모듈. 설정 저장소보다 먼저 닫는다
     * @param reports 보고서 모듈. 작업 실행기보다 먼저 닫는다
     * @param access 인증·권한 필터와 계정 API(작업 P3)
     * @param staticDir 콘솔 정적 파일 디렉터리(작업 OP1 T9). 비면 화면을 내주지 않는다
     * @param system 시스템 정보·설정 백업·복원 API(작업 OP2)
     * @param audit 감사 본체·API(작업 P4). 설정 저장소보다 먼저 닫는다. 비면 감사 API가 503이다
     * @return 요청을 받고 있는 서버. 호출자가 닫는다
     * @throws IOException 바인딩할 수 없다(포트 사용 중 등), 또는 정적 파일 디렉터리에 index.html이 없다
     */
    static QueryServer start(ServerConfig.HttpSettings http, QueryApi api, OpsApi ops, ServerMetrics metrics,
            StreamAbortCounter aborts, Optional<ConfigStore> afterClose, Optional<JobAssembly> jobs,
            Optional<AlertingAssembly> alerting, Optional<ForwardingAssembly> forwarding,
            Optional<ReportAssembly> reports, AccessAssembly access, Optional<Path> staticDir, SystemApi system,
            Optional<AuditAssembly> audit) throws IOException {
        HttpServer server;
        ApiHandler apiHandler = new ApiHandler(api, ops, http.maxRequestBytes(), aborts,
                alerting.map(AlertingAssembly::api), forwarding.map(assembly -> assembly.forwarding().api()),
                reports.map(ReportAssembly::api), access, system, audit.map(AuditAssembly::api));
        HttpHandler root = apiHandler;
        try {
            if (staticDir.isPresent()) {
                // 인증 필터(ApiHandler 안)보다 앞이다 — 로그인 화면 파일은 로그인 전에 받아야 한다(StaticFiles 주석).
                root = StaticFiles.open(staticDir.get(), apiHandler);
            }
            server = HttpServer.create(new InetSocketAddress(http.host(), http.port()), BACKLOG);
        } catch (IOException | RuntimeException e) {
            audit.ifPresent(AuditAssembly::close);
            reports.ifPresent(ReportAssembly::close);
            alerting.ifPresent(AlertingAssembly::close);
            ops.close();
            jobs.ifPresent(JobAssembly::close);
            forwarding.ifPresent(ForwardingAssembly::close);
            closeQuietly(afterClose);
            throw e;
        }
        server.createContext("/", root);
        server.createContext(MetricsHandler.PATH, new MetricsHandler(apiHandler, metrics));
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(executor);
        server.start();
        return new QueryServer(server, executor, http.shutdownGrace(), ops, afterClose, jobs, alerting, forwarding,
                reports, audit);
    }

    private static void closeQuietly(Optional<ConfigStore> resource) {
        resource.ifPresent(value -> {
            try {
                value.close();
            } catch (RuntimeException e) {
                // 닫는 중이다. 남은 정리를 막지 않도록 기록만 한다.
                LOG.log(System.Logger.Level.WARNING, "설정 저장소를 닫지 못했다: {0}", e.getClass().getName());
            }
        });
    }

    /** 설정 저장소의 내부 포트(루프백). 저장소가 없으면 빈 값. */
    Optional<Integer> internalPort() {
        return afterClose.map(ConfigStore::internalPort);
    }

    /** 실제로 바인딩한 포트. 설정이 0이었으면 OS가 고른 값이다. */
    int port() {
        return server.getAddress().getPort();
    }

    /**
     * 정상 종료: 새 요청을 받지 않고, 진행 중인 요청을 유예 시간까지 기다린 뒤 닫는다.
     *
     * <p>{@code HttpServer.stop(유예)}에 기다림을 맡기지 않는다. HttpServer는 진행 중인 교환 수를 세어 0이 되기를
     * 기다리는데, 핸들러가 예외로 끝난 교환(스트리밍 중 실패로 연결을 끊은 응답, {@link ApiHandler})은 그 수에서
     * 빠지지 않는다(JDK {@code ServerImpl}). 그러면 그런 응답이 한 번이라도 있었던 프로세스는 종료 때마다 유예를
     * 꽉 채워 기다린다. 대신 요청 처리 스레드를 돌리는 executor로 기다린다:
     * <ol>
     *   <li>운영 API를 닫는다: 수집을 멈추고 열린 SSE 스트림을 정상 종료시킨다. SSE는 스스로 끝나지 않으므로 먼저
     *       닫지 않으면 아래의 기다림이 언제나 유예를 꽉 채운다</li>
     *   <li>executor를 닫는다. 이후 들어온 요청은 HttpServer가 실행을 거절당해 연결을 닫는다</li>
     *   <li>진행 중인 핸들러가 끝나기를 유예 시간까지 기다린다</li>
     *   <li>HttpServer를 바로 멈춘다(리스너와 남은 유휴 연결을 닫는다)</li>
     *   <li>유예가 지나도 끝나지 않은 처리(긴 검색)는 인터럽트한다. 엔진의 시간 상한이 따로 있으므로 더 기다리지
     *       않는다 — 종료가 우선이다</li>
     * </ol>
     */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        // 상태 평가기(알람 조립 안)가 운영 수집기를 읽는다 — 수집기를 닫기 전에 평가를 멈춘다.
        alerting.ifPresent(AlertingAssembly::stopHealth);
        ops.close();
        executor.shutdown();
        boolean drained = false;
        try {
            drained = executor.awaitTermination(shutdownGrace.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        server.stop(0);
        // 예약 깨우기를 먼저 멈춘다 — 닫히는 작업 실행기에 새 작업을 만들지 않게.
        reports.ifPresent(ReportAssembly::close);
        // 감사 전달을 멈춘다. 다 못 보낸 것은 아웃박스에 남아 다음 기동이 보낸다.
        audit.ifPresent(AuditAssembly::close);
        // 요청이 끝난 뒤 작업 실행기를 멈춘다. 돌던 작업은 임대 만료로 다음 기동이 이어받는다.
        jobs.ifPresent(JobAssembly::close);
        alerting.ifPresent(AlertingAssembly::close);
        forwarding.ifPresent(ForwardingAssembly::close);
        if (!drained) {
            LOG.log(System.Logger.Level.WARNING, "종료 유예 안에 끝나지 않은 요청 처리를 중단한다");
            executor.shutdownNow();
        }
        closeQuietly(afterClose);
    }
}
