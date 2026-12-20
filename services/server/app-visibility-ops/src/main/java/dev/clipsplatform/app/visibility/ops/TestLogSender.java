package dev.clipsplatform.app.visibility.ops;

// POST /api/v1/ops/listeners/{id}/test-logs (S5, IC-R16, ops-metrics.yaml sendListenerTestLogs).
//
// 부하 생성 도구(loadgen, 개발 전용)를 대신하는 제품 기능이다. 그래서 상한을 server가 강제한다(화면 검사를 믿지 않는다,
// docs/coding-rules.md §3.3): 1~1,000건, 1~100 EPS, 리스너 하나에 하나씩. 보낼 곳은 요청으로 받지 않는다 — 저장된 리스너의
// 포트와, 그 리스너를 연 ingest의 주소(수집 대상 설정)에서 정한다. 그래서 이 API로 임의 주소에 트래픽을 보낼 수 없다.

import dev.clipsplatform.app.visibility.search.ApiRequest;
import dev.clipsplatform.app.visibility.search.ApiResponse;
import dev.clipsplatform.data.ingestconfig.DeviceType;
import dev.clipsplatform.data.ingestconfig.IngestConfig;
import dev.clipsplatform.data.ingestconfig.StoredListener;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.device.registry.IpAddresses;
import java.io.IOException;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

/** 테스트 로그 보내기. 스레드 안전하다(리스너마다 하나만 돌게 동시 집합으로 막는다). */
final class TestLogSender implements AutoCloseable {

    /** spec TestLogsRequest.count: 1~1,000, 기본 100. */
    static final int MAX_COUNT = 1000;
    static final int DEFAULT_COUNT = 100;

    /** spec TestLogsRequest.eps: 1~100, 기본 10. */
    static final int MAX_EPS = 100;
    static final int DEFAULT_EPS = 10;

    /** TCP 연결 시간 상한. ingest가 같은 장비에 있으므로 짧다. */
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);

    /** 모든 인터페이스에 묶인 리스너(ListenerSpec.bind 기본값). 보낼 곳은 그 ingest의 주소다. */
    private static final Set<String> WILDCARD_BINDS = Set.of("0.0.0.0", "::");

    private static final Set<String> SENDABLE = Set.of("udp", "tcp");

    private static final System.Logger LOG = System.getLogger(TestLogSender.class.getName());

    private final IngestConfig config;
    private final Supplier<Optional<CollectedSnapshot>> latest;
    private final AuditLog audit;
    private final Clock clock;
    private final Set<String> busy = ConcurrentHashMap.newKeySet();
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();

    TestLogSender(IngestConfig config, Supplier<Optional<CollectedSnapshot>> latest, AuditLog audit, Clock clock) {
        this.config = config;
        this.latest = latest;
        this.audit = audit;
        this.clock = clock;
    }

    ApiResponse start(String id, ApiRequest request, String requestId, String actor) {
        BodyReader.Parsed parsed = BodyReader.parse(request.body(), true, requestId);
        if (parsed.rejected().isPresent()) {
            return parsed.rejected().get();
        }
        BodyReader body = parsed.reader().orElseThrow().closed(Set.of("count", "eps", "device_type_code"));
        int count = body.integer("count", 1, MAX_COUNT, false).orElse((long) DEFAULT_COUNT).intValue();
        int eps = body.integer("eps", 1, MAX_EPS, false).orElse((long) DEFAULT_EPS).intValue();
        Optional<Long> deviceTypeCode = body.integer("device_type_code", 1, 4_294_967_295L, false);
        Optional<ApiResponse> rejected = body.rejection(requestId);
        if (rejected.isPresent()) {
            return rejected.get();
        }
        Optional<StoredListener> found = config.listeners().get(id);
        if (found.isEmpty()) {
            return OpsProblems.problem(OpsProblems.NOT_FOUND, "그런 리스너가 없다", requestId);
        }
        StoredListener listener = found.get();
        if (!SENDABLE.contains(listener.protocol())) {
            return reject("udp·tcp 리스너만 보낼 수 있다(tls는 서버 인증서 신뢰, http는 장비 토큰이 필요하다)", requestId);
        }
        if (!listener.enabled()) {
            return reject("꺼진 리스너다", requestId);
        }
        Optional<InetSocketAddress> target = target(listener);
        if (target.isEmpty()) {
            return reject("이 리스너를 열고 있는 ingest가 없다", requestId);
        }
        Optional<String> typeName = Optional.empty();
        if (deviceTypeCode.isPresent()) {
            Optional<DeviceType> type = config.deviceTypes().get(deviceTypeCode.get()).filter(t -> !t.retired());
            if (type.isEmpty()) {
                return reject("모르는 장비 유형이다", requestId);
            }
            typeName = Optional.of(type.get().name());
        }
        if (!busy.add(listener.id())) {
            return OpsProblems.problem(OpsProblems.TEST_LOGS_BUSY, "그 리스너의 테스트 로그가 아직 보내지는 중이다", requestId);
        }
        Instant startedAt = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        Optional<String> shape = typeName;
        workers.execute(() -> send(listener, target.get(), count, eps, shape));
        JsonObject accepted = JsonObject.builder()
                .put("listener_id", listener.id())
                .put("count", count)
                .put("eps", eps)
                .put("estimated_seconds", (count + eps - 1) / eps)
                .put("started_at", startedAt.toString())
                .build();
        audit.record("ingest.listener.test-logs", "listener/" + listener.id(), actor, requestId, Optional.empty(),
                Optional.of(accepted));
        return new ApiResponse(202, ApiResponse.JSON, OpsProblems.requestIdHeader(requestId), accepted.toJson());
    }

    /**
     * 보낼 곳: 이 리스너를 지금 연 첫 ingest(spec: "target_instance가 null이고 ingest가 여럿이면 첫 ingest 하나로만").
     * 주소는 리스너의 {@code bind}가 특정 IP면 그것, 모든 인터페이스면 그 ingest의 수집 대상 주소(설정 값)다.
     */
    private Optional<InetSocketAddress> target(StoredListener listener) {
        for (Scrape scrape : latest.get().map(CollectedSnapshot::scrapes).orElse(java.util.List.of())) {
            Optional<String> instance = SnapshotAssembler.instanceOf(scrape);
            if (!listener.openedBy(instance) || !ListenerView.listening(scrape, listener.id())) {
                continue;
            }
            // bind는 관리자가 저장한 값이지만 이름이면 DNS를 거쳐 다른 곳을 가리킬 수 있다. IP 글자일 때만 쓴다.
            Optional<String> bindIp = IpAddresses.normalizeAddress(listener.bind())
                    .filter(ip -> !WILDCARD_BINDS.contains(ip));
            String host = bindIp.orElseGet(() -> scrape.target().baseUrl().orElseThrow().getHost());
            return Optional.of(new InetSocketAddress(host, listener.port()));
        }
        return Optional.empty();
    }

    private void send(StoredListener listener, InetSocketAddress target, int count, int eps,
            Optional<String> typeName) {
        long pauseNanos = Duration.ofSeconds(1).toNanos() / eps;
        try {
            if ("udp".equals(listener.protocol())) {
                try (DatagramSocket socket = new DatagramSocket()) {
                    for (int i = 1; i <= count; i++) {
                        byte[] line = line(i, count, typeName).getBytes(StandardCharsets.UTF_8);
                        socket.send(new DatagramPacket(line, line.length, target));
                        pause(pauseNanos);
                    }
                }
            } else {
                try (Socket socket = new Socket()) {
                    socket.connect(target, (int) CONNECT_TIMEOUT.toMillis());
                    OutputStream out = socket.getOutputStream();
                    for (int i = 1; i <= count; i++) {
                        // TCP syslog의 비투명 틀(줄바꿈으로 가른다, RFC 6587 §3.4.2).
                        out.write((line(i, count, typeName) + "\n").getBytes(StandardCharsets.UTF_8));
                        out.flush();
                        pause(pauseNanos);
                    }
                }
            }
        } catch (IOException e) {
            // 보낸 결과는 리스너 카운터로 본다(spec). 실패는 server 로그에만 남긴다 — 주소는 설정 값이라 남겨도 된다.
            LOG.log(System.Logger.Level.WARNING, "테스트 로그를 끝까지 보내지 못했다: listener={0}, 원인={1}",
                    listener.id(), e.getClass().getName());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            busy.remove(listener.id());
        }
    }

    /** RFC 5424 줄. 본문은 순번과 (있으면) 장비 유형 이름뿐이다 — 콘텐츠 예시 줄은 아직 싣지 않는다(H9.md 남은 문제). */
    private String line(int sequence, int count, Optional<String> typeName) {
        String message = "test log " + sequence + "/" + count + typeName.map(name -> " device_type=" + name).orElse("");
        return "<134>1 " + clock.instant().truncatedTo(ChronoUnit.MILLIS) + " " + localHost()
                + " test-log - - - " + message;
    }

    private static String localHost() {
        try {
            String name = InetAddress.getLocalHost().getHostName();
            // syslog HOSTNAME은 공백 없는 인쇄 가능 ASCII다(RFC 5424 §6.2.4).
            return name.matches("^[!-~]{1,255}$") ? name : "-";
        } catch (IOException e) {
            return "-";
        }
    }

    private static void pause(long nanos) throws InterruptedException {
        Thread.sleep(Duration.ofNanos(nanos));
    }

    private static ApiResponse reject(String detail, String requestId) {
        return OpsProblems.problem(OpsProblems.TEST_LOGS_REJECTED, detail, requestId);
    }

    /** 보내는 중인 것을 멈춘다. */
    @Override
    public void close() {
        workers.shutdownNow();
    }
}
