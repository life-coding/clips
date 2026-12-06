package dev.clipsplatform.app.visibility.ops;

// 수집기: 주기마다 모든 대상의 GET /internal/metrics를 동시에 부르고, 시간 상한까지 기다려 스냅샷을 만든다.
// 스냅샷은 링버퍼에 두고 구독자(SSE)에게 알린다. ops-metrics.yaml "수집 구조".

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.json.JsonString;
import java.net.URI;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 파이프라인 지표 수집기.
 *
 * <p><b>대상이 죽어 있어도 수집 주기가 밀리지 않는다.</b> 대상마다 비동기로 부르고 한 번의 수집 전체를
 * {@code scrapeTimeout}까지만 기다린다. 그때까지 답하지 않은 대상은 요청을 취소하고 {@code unreachable}이다.
 * 그 대상의 값은 0이 아니라 빠진다(명세 규칙 1).
 *
 * <p>스레드: 수집은 단일 스레드({@code ops-collector})가 한다. {@link #latest()}·{@link #recent()}는 어느
 * 스레드에서 불러도 된다.
 */
final class PipelineCollector implements AutoCloseable {

    /** ops-metrics.yaml {@code /internal/metrics}. */
    static final String METRICS_PATH = "/internal/metrics";

    private static final System.Logger LOG = System.getLogger(PipelineCollector.class.getName());

    private final OpsSettings settings;
    private final Supplier<String> selfMetrics;
    private final Clock clock;
    private final BoundedHttp http;
    private final Consumer<CollectedSnapshot> subscriber;
    /** server가 스냅샷에 더하는 묶음(S5: config·databases). 수집 스레드에서 불린다. */
    private final Function<List<Scrape>, Map<String, Json>> extras;
    private final ScrapeTarget self = new ScrapeTarget(ScrapeTarget.SERVER_PROCESS, Optional.empty(),
            Optional.empty());

    private final ReentrantLock lock = new ReentrantLock();
    private final ArrayDeque<CollectedSnapshot> ring;
    private long sequence;
    private ScheduledExecutorService scheduler;

    /**
     * @param settings 대상·주기·상한
     * @param selfMetrics server 자신의 {@code ProcessMetrics} JSON. 같은 프로세스이므로 HTTP를 거치지 않는다
     * @param clock 스냅샷 시각과 {@code age_ms}
     * @param http 대상을 부를 클라이언트. 닫는 책임은 호출자에게 있다
     * @param subscriber 새 스냅샷마다 불린다(수집 스레드에서). 오래 걸리면 안 된다
     */
    PipelineCollector(OpsSettings settings, Supplier<String> selfMetrics, Clock clock, BoundedHttp http,
            Consumer<CollectedSnapshot> subscriber) {
        this(settings, selfMetrics, clock, http, subscriber, scrapes -> Map.of());
    }

    /**
     * @param extras 이번 수집 결과로 server가 더할 묶음(이름 → 값). 이름은 PipelineSnapshot의 칸이어야 한다
     */
    PipelineCollector(OpsSettings settings, Supplier<String> selfMetrics, Clock clock, BoundedHttp http,
            Consumer<CollectedSnapshot> subscriber, Function<List<Scrape>, Map<String, Json>> extras) {
        this.extras = extras;
        this.settings = settings;
        this.selfMetrics = selfMetrics;
        this.clock = clock;
        this.http = http;
        this.subscriber = subscriber;
        this.ring = new ArrayDeque<>(Math.min(settings.history(), 1024));
    }

    /** 주기 수집을 시작한다. 첫 수집은 곧바로 한다. */
    void start() {
        lock.lock();
        try {
            if (scheduler != null) {
                throw new IllegalStateException("이미 시작했다");
            }
            scheduler = Executors.newSingleThreadScheduledExecutor(
                    Thread.ofPlatform().name("ops-collector").daemon(true).factory());
            // fixed rate: 수집이 주기보다 오래 걸리면(상한이 주기 이하라 드물다) 다음 수집이 겹치지 않고 밀린다.
            scheduler.scheduleAtFixedRate(this::collectSafely, 0, settings.interval().toNanos(),
                    TimeUnit.NANOSECONDS);
        } finally {
            lock.unlock();
        }
    }

    /** 가장 최근 스냅샷. 아직 한 번도 수집하지 않았으면 빈 값. */
    Optional<CollectedSnapshot> latest() {
        lock.lock();
        try {
            return Optional.ofNullable(ring.peekLast());
        } finally {
            lock.unlock();
        }
    }

    /** 링버퍼의 스냅샷. 오래된 것부터. */
    List<CollectedSnapshot> recent() {
        lock.lock();
        try {
            return List.copyOf(ring);
        } finally {
            lock.unlock();
        }
    }

    private void collectSafely() {
        try {
            collectOnce();
        } catch (RuntimeException e) {
            // 예외가 나가면 ScheduledExecutorService가 이후 실행을 모두 멈춘다. 한 번의 실패로 감시가 꺼지지 않게 한다.
            LOG.log(System.Logger.Level.WARNING, "지표 수집 한 번이 실패했다: {0}", e.getClass().getName());
        }
    }

    /**
     * 한 번 수집해 링버퍼에 넣고 구독자에게 알린다.
     *
     * @return 만든 스냅샷
     */
    CollectedSnapshot collectOnce() {
        long started = System.nanoTime();
        List<ScrapeTarget> targets = settings.targets();
        List<CompletableFuture<HttpResponse<byte[]>>> calls = new ArrayList<>(targets.size());
        String requestId = "ops-collector";
        for (ScrapeTarget target : targets) {
            calls.add(target.baseUrl()
                    .map(base -> http.send(BoundedHttp.get(metricsUri(base), settings.scrapeTimeout(), requestId)))
                    .orElse(null));
        }
        List<Scrape> scrapes = new ArrayList<>(targets.size() + 1);
        scrapes.add(local());
        long deadline = started + settings.scrapeTimeout().toNanos();
        for (int i = 0; i < targets.size(); i++) {
            scrapes.add(await(targets.get(i), calls.get(i), deadline));
        }
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        double window = settings.interval().toMillis() / 1000.0;
        JsonObject assembled = SnapshotAssembler.assemble(now, window, scrapes, SnapshotAssembler.host());
        Map<String, Json> added = extras.apply(scrapes);
        JsonObject body;
        if (added.isEmpty()) {
            body = assembled;
        } else {
            Map<String, Json> members = new java.util.LinkedHashMap<>(assembled.members());
            members.putAll(added);
            body = new JsonObject(members);
        }
        CollectedSnapshot snapshot;
        lock.lock();
        try {
            sequence++;
            snapshot = new CollectedSnapshot(sequence, now, body, body.toJson(), scrapes);
            if (ring.size() == settings.history()) {
                ring.removeFirst();
            }
            ring.addLast(snapshot);
        } finally {
            lock.unlock();
        }
        subscriber.accept(snapshot);
        return snapshot;
    }

    private Scrape local() {
        try {
            return interpret(self, selfMetrics.get().getBytes(StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            return Scrape.failed(self, Scrape.Status.ERROR, "자기 지표를 만들지 못했다");
        }
    }

    private Scrape await(ScrapeTarget target, CompletableFuture<HttpResponse<byte[]>> call, long deadline) {
        if (call == null) {
            return Scrape.failed(target, Scrape.Status.NOT_CONFIGURED, "이 구성에서 쓰지 않는다(설정에 주소가 없다)");
        }
        HttpResponse<byte[]> response;
        try {
            response = call.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            call.cancel(true);
            return timedOut(target);
        } catch (InterruptedException e) {
            call.cancel(true);
            Thread.currentThread().interrupt();
            return Scrape.failed(target, Scrape.Status.UNREACHABLE, "수집이 중단되었다");
        } catch (ExecutionException e) {
            // 요청 자체의 timeout이 기다림 상한보다 먼저 끝난 경우다(같은 길이라 순서는 일정에 달렸다). 같은 결과로 알린다.
            if (BoundedHttp.timedOut(e.getCause())) {
                return timedOut(target);
            }
            // 연결 거절·끊김·본문 상한 초과. 원인 메시지는 담지 않는다(주소·내부 정보가 섞일 수 있다).
            return e.getCause() instanceof BoundedHttp.TooLargeException
                    ? Scrape.failed(target, Scrape.Status.ERROR, "응답이 크기 상한(" + BoundedHttp.MAX_RESPONSE_BYTES
                            + "바이트)을 넘었다")
                    : Scrape.failed(target, Scrape.Status.UNREACHABLE, "연결하지 못했다");
        }
        if (response.statusCode() != 200) {
            return Scrape.failed(target, Scrape.Status.ERROR, "HTTP " + response.statusCode() + " 응답이다");
        }
        return interpret(target, response.body());
    }

    private Scrape timedOut(ScrapeTarget target) {
        return Scrape.failed(target, Scrape.Status.UNREACHABLE,
                "시간 상한(" + settings.scrapeTimeout().toMillis() + "ms) 안에 응답하지 않았다");
    }

    /** 응답 본문 → 수집 결과. 해석할 수 없으면 {@code error}, 오래되었으면 {@code stale}. */
    private Scrape interpret(ScrapeTarget target, byte[] bytes) {
        Json parsed;
        try {
            String text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
            parsed = Json.parse(text);
        } catch (CharacterCodingException | JsonParseException e) {
            return Scrape.failed(target, Scrape.Status.ERROR, "응답이 JSON이 아니다");
        }
        Optional<JsonObject> metrics = MetricsShape.processMetrics(parsed);
        if (metrics.isEmpty()) {
            return Scrape.failed(target, Scrape.Status.ERROR,
                    "응답이 ProcessMetrics 모양이 아니다(process·collected_at·window_seconds)");
        }
        String process = ((JsonString) metrics.get().find("process").orElseThrow()).value();
        if (!process.equals(target.process())) {
            // 포트를 잘못 적어 다른 프로세스가 답했다. 그 지표를 이 이름으로 보이면 화면이 거짓말을 한다.
            return Scrape.failed(target, Scrape.Status.ERROR, "다른 프로세스(" + process + ")가 응답했다");
        }
        Instant collectedAt = MetricsShape.instant(metrics.get().find("collected_at").orElseThrow()).orElseThrow();
        long age = Math.max(0, Duration.between(collectedAt, clock.instant()).toMillis());
        if (age > settings.staleAfter().toMillis()) {
            return new Scrape(target, Scrape.Status.STALE, metrics, Optional.of(collectedAt), Optional.of(age),
                    Optional.of("프로세스의 지표가 " + age + "ms 전 것이다(상한 " + settings.staleAfter().toMillis()
                            + "ms)"));
        }
        return new Scrape(target, Scrape.Status.OK, metrics, Optional.of(collectedAt), Optional.of(age),
                Optional.empty());
    }

    private static URI metricsUri(URI base) {
        return URI.create("http://" + base.getRawAuthority() + METRICS_PATH);
    }

    /** 주기 수집을 멈춘다. 진행 중인 수집은 끝나기를 잠깐 기다린다. 여러 번 불러도 된다. */
    @Override
    public void close() {
        ScheduledExecutorService running;
        lock.lock();
        try {
            running = scheduler;
        } finally {
            lock.unlock();
        }
        if (running == null) {
            return;
        }
        running.shutdownNow();
        try {
            if (!running.awaitTermination(settings.scrapeTimeout().toMillis() + 1000, TimeUnit.MILLISECONDS)) {
                LOG.log(System.Logger.Level.WARNING, "지표 수집 스레드가 제때 끝나지 않았다");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
