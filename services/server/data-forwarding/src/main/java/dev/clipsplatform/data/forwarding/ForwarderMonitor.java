package dev.clipsplatform.data.forwarding;

// forwarder 지표 모으기 (forwarding.md §4.12, ops-metrics.yaml ProcessMetrics.forwarding, forwarding.yaml getForwardingStatus).
//
// 1초마다 forwarder의 GET /internal/metrics를 부른다. 운영 수집기(app-visibility-ops)는 ProcessMetrics의 forwarding 묶음을
// 거르지 않고 버리므로(그 화면은 전송을 그리지 않는다) 여기서 따로 모은다 — 전송 상태 API와 상태 평가기(forwarder 멈춤 30초,
// 대상 끊김·보류·잃은 구간)가 이 값 하나를 함께 본다. 받지 못하면 값을 0으로 채우지 않고 수집 상태로 그 이유를 둔다.

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.json.JsonString;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/** 지표 수집기. 스레드 안전하다(최신 관측을 원자적으로 바꿔 끼운다). */
final class ForwarderMonitor implements AutoCloseable {

    /** ops-metrics.yaml 수집 구조의 pull 주기·응답 상한(OpsSettings와 같은 값). */
    static final Duration INTERVAL = Duration.ofSeconds(1);
    static final Duration TIMEOUT = Duration.ofMillis(800);

    /** forwarder가 적은 collected_at이 이보다 오래되면 stale(OpsSettings DEFAULT_STALE_AFTER와 같다). */
    static final Duration STALE_AFTER = Duration.ofSeconds(5);

    /** 응답 상한. 규칙 64행 × 잃은 구간 20개를 넉넉히 담는다. */
    static final int MAX_BYTES = 4 * 1024 * 1024;

    /** ForwarderMetrics.rules.maxItems. */
    static final int MAX_RULES = 64;

    static final String PROCESS = "forwarder";

    private static final Pattern INSTANCE = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,63}$");

    private static final System.Logger LOG = System.getLogger(ForwarderMonitor.class.getName());

    /**
     * 최신 관측. 불변이다.
     *
     * @param status ops-metrics.yaml CollectStatus
     * @param instance forwarder가 적은 instance
     * @param appliedRevision 지금 적용한 전송 리비전({@code ok}일 때만)
     * @param rules 규칙 번호 → 거른 지표({@code ok}일 때만)
     * @param lastOkAt 마지막으로 {@code ok}였던 시각(이 server가 뜬 뒤)
     * @param since 지켜보기 시작한 시각
     */
    record Observation(String status, Optional<String> instance, Optional<Long> appliedRevision,
            Map<Long, JsonObject> rules, Optional<Instant> lastOkAt, Instant since) {

        Observation {
            rules = Map.copyOf(rules);
        }

        boolean ok() {
            return "ok".equals(status);
        }

        String label() {
            return instance.map(name -> PROCESS + "/" + name).orElse(PROCESS);
        }
    }

    private final Optional<ForwarderClient> client;
    private final Clock clock;
    private final AtomicReference<Observation> latest;
    private ScheduledExecutorService scheduler;

    /** @param client forwarder 주소가 없으면 빈 값 — 늘 {@code not_configured} */
    ForwarderMonitor(Optional<ForwarderClient> client, Clock clock) {
        this.client = client;
        this.clock = clock;
        Instant now = clock.instant();
        this.latest = new AtomicReference<>(new Observation(client.isPresent() ? "unreachable" : "not_configured",
                Optional.empty(), Optional.empty(), Map.of(), Optional.empty(), now));
    }

    Observation latest() {
        return latest.get();
    }

    synchronized void start() {
        if (client.isEmpty() || scheduler != null) {
            return;
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name("forwarder-monitor").daemon(true).factory());
        scheduler.scheduleWithFixedDelay(this::collectSafely, 0, INTERVAL.toMillis(), TimeUnit.MILLISECONDS);
    }

    private void collectSafely() {
        try {
            collectOnce();
        } catch (RuntimeException e) {
            // 수집 스레드가 죽으면 forwarder 멈춤 알람이 거짓으로 난다. 원인 메시지는 외부 값이 섞일 수 있어 종류만 남긴다.
            LOG.log(System.Logger.Level.WARNING, "forwarder 지표 수집 한 회차가 실패했다: {0}", e.getClass().getName());
        }
    }

    /** 한 번 모은다(테스트가 직접 부른다). */
    void collectOnce() {
        if (client.isEmpty()) {
            return;
        }
        Observation previous = latest.get();
        Optional<ForwarderClient.Reply> reply = client.get().get(ForwarderClient.METRICS_PATH, TIMEOUT, MAX_BYTES);
        Instant now = clock.instant();
        if (reply.isEmpty()) {
            latest.set(failed(previous, "unreachable"));
            return;
        }
        if (reply.get().status() != 200 || reply.get().tooLarge()) {
            latest.set(failed(previous, "error"));
            return;
        }
        latest.set(parse(reply.get().body(), now).orElseGet(() -> failed(previous, "error")));
    }

    private Optional<Observation> parse(String body, Instant now) {
        JsonObject metrics;
        try {
            if (!(Json.parse(body) instanceof JsonObject object)) {
                return Optional.empty();
            }
            metrics = object;
        } catch (JsonParseException e) {
            return Optional.empty();
        }
        // 다른 프로세스가 그 포트에 떠 있으면 그 지표를 전송 상태로 보이지 않는다(ScrapeTarget과 같은 이유).
        if (!metrics.find("process").filter(value -> value instanceof JsonString text
                && PROCESS.equals(text.value())).isPresent()) {
            return Optional.empty();
        }
        Optional<Instant> collectedAt = RuleMetrics.instant(metrics, "collected_at");
        if (collectedAt.isEmpty()) {
            return Optional.empty();
        }
        Optional<String> instance = metrics.find("instance").filter(JsonString.class::isInstance)
                .map(value -> ((JsonString) value).value()).filter(name -> INSTANCE.matcher(name).matches());
        Instant since = latest.get().since();
        if (Duration.between(collectedAt.get(), now).compareTo(STALE_AFTER) > 0) {
            // 답은 했지만 계산 루프가 멈췄다. 값은 쓰지 않는다(ops-metrics.yaml CollectStatus stale).
            return Optional.of(new Observation("stale", instance, Optional.empty(), Map.of(),
                    latest.get().lastOkAt(), since));
        }
        Map<Long, JsonObject> rules = new LinkedHashMap<>();
        Optional<JsonObject> forwarding = metrics.find("forwarding").filter(JsonObject.class::isInstance)
                .map(JsonObject.class::cast);
        Optional<Long> applied = forwarding.flatMap(value -> RuleMetrics.count(value, "applied_revision"));
        forwarding.flatMap(value -> value.find("rules")).filter(JsonArray.class::isInstance)
                .map(JsonArray.class::cast).ifPresent(array -> {
                    for (Json item : array.items()) {
                        if (rules.size() >= MAX_RULES) {
                            break;
                        }
                        RuleMetrics.sanitize(item).ifPresent(row -> rules.put(
                                RuleMetrics.count(row, "rule_id").orElseThrow(), row));
                    }
                });
        return Optional.of(new Observation("ok", instance, applied, rules, Optional.of(now), since));
    }

    private static Observation failed(Observation previous, String status) {
        return new Observation(status, previous.instance(), Optional.empty(), Map.of(), previous.lastOkAt(),
                previous.since());
    }

    @Override
    public synchronized void close() {
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
        client.ifPresent(ForwarderClient::close);
    }
}
