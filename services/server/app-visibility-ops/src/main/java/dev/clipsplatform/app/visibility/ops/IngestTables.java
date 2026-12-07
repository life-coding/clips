package dev.clipsplatform.app.visibility.ops;

// ingest 여럿의 큰 표 모으기 (docs/spec/ingest-config.md IC-D5·D8, ops-metrics.yaml GET /internal/metrics "큰 표는 요청할 때만").
//
// 1초 주기 수집(PipelineCollector)과 따로 돈다: 표가 크고(장비 10,000행, 미등록 출발지 65,536행) 화면이 초 단위로 볼
// 값이 아니라서다. spec 권고 주기대로 장비별 수신은 5초, 미등록·후보는 10초마다 묻는다. 메모리에만 둔다(PostgreSQL에
// 쓰지 않는다) — ingest를 재기동하면 그 ingest 몫은 처음부터 센다(spec).
//
// 받은 값은 다른 프로세스의 응답이라 믿지 않는다(AGENTS.md §5.7): 모양·길이·범위를 보고, 틀린 행은 버린다.

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNull;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.json.JsonString;
import dev.clipsplatform.device.registry.IpAddresses;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/** 표 수집기. 스레드 안전하다(대상별 최신 값을 동시 맵에 바꿔 끼운다). */
final class IngestTables implements AutoCloseable {

    /** spec 권고: {@code include=devices} 5초. */
    static final Duration DEVICES_INTERVAL = Duration.ofSeconds(5);

    /** 큰 표 응답 상한. 미등록 출발지 65,536행 × 한 행 수백 바이트를 담는다. 넘으면 그 회차는 실패로 본다. */
    static final int MAX_TABLE_BYTES = 32 * 1024 * 1024;

    /** 표 하나 요청의 시간 상한. 수 MB JSON도 루프백에서는 1초 안이다. */
    static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);

    /** 이보다 오래된 표는 "지금 지표를 못 받는다"로 본다(장비 수신 상태 unknown). 수집 주기 세 번. */
    static final Duration FRESH_FOR = DEVICES_INTERVAL.multipliedBy(3);

    private static final Pattern CANDIDATE_ID = Pattern.compile("^[0-9a-f]{32}$");

    private static final System.Logger LOG = System.getLogger(IngestTables.class.getName());

    private final List<ScrapeTarget> targets;
    private final Clock clock;
    private final BoundedHttp http;
    private final Map<ScrapeTarget, Tables> latest = new ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler;
    private long ticks;

    IngestTables(List<ScrapeTarget> targets, Clock clock) {
        this.targets = targets.stream().filter(t -> ListenerView.INGEST.equals(t.process()))
                .filter(t -> t.baseUrl().isPresent()).toList();
        this.clock = clock;
        this.http = new BoundedHttp(REQUEST_TIMEOUT, MAX_TABLE_BYTES);
        this.scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> Thread.ofPlatform().daemon()
                .name("ingest-tables").unstarted(runnable));
    }

    /** 주기 수집을 시작한다. */
    void start() {
        scheduler.scheduleWithFixedDelay(this::tick, 0, DEVICES_INTERVAL.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** 한 회차(5초마다). 짝수 회차에 미등록·후보도 묻는다(10초). */
    private void tick() {
        try {
            collect(ticks++ % 2 == 0);
        } catch (RuntimeException e) {
            // 수집 스레드가 죽으면 다시 돌지 않는다(ScheduledExecutorService). 남기고 다음 회차로 넘어간다.
            LOG.log(System.Logger.Level.WARNING, "ingest 표 수집 실패: {0}", e.getClass().getName());
        }
    }

    /** 지금 한 번 모은다(테스트). */
    void collect(boolean withLargeTables) {
        for (ScrapeTarget target : targets) {
            String include = withLargeTables ? "devices,unregistered,candidates" : "devices";
            Optional<JsonObject> metrics = fetch(target, include);
            Tables previous = latest.get(target);
            if (metrics.isEmpty()) {
                latest.put(target, Tables.failed(target, previous));
                continue;
            }
            latest.put(target, parse(target, metrics.get(), withLargeTables, previous, clock.instant()));
        }
    }

    /** 대상별 최신 표. 수집 대상 ingest 순서. */
    List<Tables> latest() {
        List<Tables> out = new ArrayList<>();
        for (ScrapeTarget target : targets) {
            out.add(latest.getOrDefault(target, Tables.failed(target, null)));
        }
        return out;
    }

    /** 수집 대상 ingest(주소가 있는 것). */
    List<ScrapeTarget> targets() {
        return targets;
    }

    private Optional<JsonObject> fetch(ScrapeTarget target, String include) {
        URI uri = URI.create("http://" + target.baseUrl().orElseThrow().getRawAuthority()
                + "/internal/metrics?include=" + include);
        HttpRequest request = BoundedHttp.get(uri, REQUEST_TIMEOUT, "ingest-tables");
        try {
            HttpResponse<byte[]> response = http.send(request).get(REQUEST_TIMEOUT.toMillis() * 2,
                    TimeUnit.MILLISECONDS);
            if (response.statusCode() != 200) {
                return Optional.empty();
            }
            return Json.parse(new String(response.body(), StandardCharsets.UTF_8)) instanceof JsonObject object
                    ? Optional.of(object) : Optional.empty();
        } catch (TimeoutException | ExecutionException | JsonParseException e) {
            // 닿지 못함·상한 초과·JSON 아님. 이 대상의 표를 실패로 둔다(앞 값을 계속 쓰지 않는다).
            return Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }

    private static Tables parse(ScrapeTarget target, JsonObject metrics, boolean withLargeTables, Tables previous,
            Instant now) {
        Optional<String> instance = target.instance().or(() -> text(metrics, "instance")
                .filter(name -> name.length() <= 64 && ListenerView.LISTENER_ID.matcher(name).matches()));
        JsonObject ingest = metrics.find("ingest").filter(JsonObject.class::isInstance).map(JsonObject.class::cast)
                .orElse(new JsonObject(Map.of()));
        List<DeviceReceipt> devices = new ArrayList<>();
        for (JsonObject row : objects(ingest, "by_device")) {
            Optional<Long> id = count(row, "device_id").filter(v -> v >= 1);
            if (id.isPresent()) {
                devices.add(new DeviceReceipt(id.get(), count(row, "events_total"), rate(row, "eps"),
                        time(row, "last_received_at")));
            }
        }
        Optional<Unregistered> unregistered = withLargeTables
                ? Optional.of(unregistered(ingest)) : Optional.ofNullable(previous).flatMap(Tables::unregistered);
        Optional<Candidates> candidates = withLargeTables
                ? Optional.of(candidates(ingest)) : Optional.ofNullable(previous).flatMap(Tables::candidates);
        return new Tables(target, instance, Optional.of(now), Optional.of(devices), unregistered, candidates);
    }

    private static Unregistered unregistered(JsonObject ingest) {
        JsonObject table = object(ingest, "unregistered");
        List<UnregisteredRow> rows = new ArrayList<>();
        for (JsonObject row : objects(table, "sources")) {
            Optional<String> ip = text(row, "source_ip").flatMap(IpAddresses::normalizeAddress);
            Optional<Instant> first = time(row, "first_seen");
            Optional<Instant> last = time(row, "last_seen");
            if (ip.isEmpty() || first.isEmpty() || last.isEmpty()) {
                continue;
            }
            rows.add(new UnregisteredRow(ip.get(), text(row, "hostname").filter(h -> h.length() <= 255),
                    text(row, "listener_id").filter(l -> l.length() <= 64), count(row, "events_total").orElse(0L),
                    first.get(), last.get()));
        }
        return new Unregistered(rows, count(table, "limit"), count(table, "evicted_total").orElse(0L));
    }

    private static Candidates candidates(JsonObject ingest) {
        JsonObject table = object(ingest, "candidates");
        List<CandidateRow> rows = new ArrayList<>();
        for (JsonObject row : objects(table, "items")) {
            Optional<String> id = text(row, "candidate_id").filter(v -> CANDIDATE_ID.matcher(v).matches());
            Optional<Long> device = count(row, "device_id").filter(v -> v >= 1);
            Optional<Instant> first = time(row, "first_seen");
            Optional<Instant> last = time(row, "last_seen");
            if (id.isEmpty() || device.isEmpty() || first.isEmpty() || last.isEmpty()) {
                continue;
            }
            // lead 결정(2026-12-07): 로그 유형이 없는 장비의 줄도 후보다 — log_type_id가 빈 글자로 온다.
            rows.add(new CandidateRow(id.get(), device.get(),
                    text(row, "log_type_id").filter(v -> v.length() <= 64).orElse(""),
                    text(row, "module_value").map(v -> v.length() <= 256 ? v : v.substring(0, 256)),
                    text(row, "listener_id").filter(v -> v.length() <= 64), count(row, "events_total").orElse(0L),
                    first.get(), last.get(), count(row, "quarantined_lines"), count(row, "quarantined_bytes"),
                    text(row, "format").filter(FORMATS::contains), number(row, "format_confidence")
                            .filter(v -> v >= 0 && v <= 1),
                    text(row, "signature").map(v -> v.length() <= 256 ? v : v.substring(0, 256)), senders(row),
                    count(row, "sender_count")));
        }
        return new Candidates(rows, count(table, "evicted_total").orElse(0L), time(table, "since"));
    }

    /** log-onboarding.yaml LogFormat. 모르는 값은 버린다(server는 unknown으로 본다). */
    private static final java.util.Set<String> FORMATS = java.util.Set.of("csv", "leef", "cef", "kv", "json", "unknown");

    /** CandidateCounter.senders(H13). IP 모양이 아닌 칸·16개 넘는 칸은 버린다. */
    private static List<Sender> senders(JsonObject row) {
        List<Sender> out = new ArrayList<>();
        for (JsonObject sender : objects(row, "senders")) {
            Optional<String> ip = text(sender, "ip").filter(v -> v.length() <= 45 && v.matches("^[0-9A-Fa-f:.]+$"));
            if (ip.isPresent() && out.size() < 16) {
                out.add(new Sender(ip.get(), count(sender, "events_total").orElse(0L)));
            }
        }
        return out;
    }

    private static Optional<Double> number(JsonObject parent, String name) {
        return parent.find(name).filter(dev.clipsplatform.data.query.json.JsonNumber.class::isInstance)
                .map(v -> ((dev.clipsplatform.data.query.json.JsonNumber) v).doubleValue());
    }

    private static JsonObject object(JsonObject parent, String name) {
        return parent.find(name).filter(JsonObject.class::isInstance).map(JsonObject.class::cast)
                .orElse(new JsonObject(Map.of()));
    }

    private static List<JsonObject> objects(JsonObject parent, String name) {
        List<JsonObject> out = new ArrayList<>();
        parent.find(name).filter(JsonArray.class::isInstance).map(JsonArray.class::cast).ifPresent(array -> {
            for (Json item : array.items()) {
                if (item instanceof JsonObject object) {
                    out.add(object);
                }
            }
        });
        return out;
    }

    private static Optional<String> text(JsonObject object, String name) {
        return object.find(name).filter(JsonString.class::isInstance).map(v -> ((JsonString) v).value());
    }

    private static Optional<Long> count(JsonObject object, String name) {
        return object.find(name).filter(JsonNumber.class::isInstance).map(JsonNumber.class::cast)
                .filter(JsonNumber::integral).map(JsonNumber::longValue).filter(v -> v >= 0);
    }

    private static Optional<Double> rate(JsonObject object, String name) {
        return object.find(name).filter(v -> !(v instanceof JsonNull)).filter(JsonNumber.class::isInstance)
                .map(v -> ((JsonNumber) v).doubleValue()).filter(v -> v >= 0 && Double.isFinite(v));
    }

    private static Optional<Instant> time(JsonObject object, String name) {
        return object.find(name).flatMap(MetricsShape::instant);
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
        http.close();
    }

    // --- 값 ---------------------------------------------------------------------------------------------

    /**
     * 대상 하나의 최신 표.
     *
     * @param target 수집 대상
     * @param instance 설정 또는 지표의 instance
     * @param collectedAt 마지막으로 받은 시각. 실패면 빈 값
     * @param devices 장비별 수신. 실패면 빈 값(모른다)
     * @param unregistered 미등록 출발지 표. 실패·아직 안 물었으면 빈 값
     * @param candidates 후보 표
     */
    record Tables(ScrapeTarget target, Optional<String> instance, Optional<Instant> collectedAt,
            Optional<List<DeviceReceipt>> devices, Optional<Unregistered> unregistered,
            Optional<Candidates> candidates) {

        static Tables failed(ScrapeTarget target, Tables previous) {
            return new Tables(target, previous == null ? target.instance() : previous.instance(), Optional.empty(),
                    Optional.empty(), Optional.empty(), Optional.empty());
        }

        /** 받은 지 {@link #FRESH_FOR} 안이다. */
        boolean fresh(Instant now) {
            return collectedAt.filter(at -> Duration.between(at, now).compareTo(FRESH_FOR) <= 0).isPresent();
        }
    }

    record DeviceReceipt(long deviceId, Optional<Long> eventsTotal, Optional<Double> eps,
            Optional<Instant> lastReceivedAt) {
    }

    record Unregistered(List<UnregisteredRow> sources, Optional<Long> limit, long evictedTotal) {

        Unregistered {
            sources = List.copyOf(sources);
        }
    }

    record UnregisteredRow(String sourceIp, Optional<String> hostname, Optional<String> listenerId, long events,
            Instant firstSeen, Instant lastSeen) {
    }

    record Candidates(List<CandidateRow> items, long evictedTotal, Optional<Instant> since) {

        Candidates {
            items = List.copyOf(items);
        }
    }

    record CandidateRow(String candidateId, long deviceId, String logTypeId, Optional<String> moduleValue,
            Optional<String> listenerId, long events, Instant firstSeen, Instant lastSeen,
            Optional<Long> quarantinedLines, Optional<Long> quarantinedBytes, Optional<String> format,
            Optional<Double> formatConfidence, Optional<String> signature, List<Sender> senders,
            Optional<Long> senderCount) {

        CandidateRow {
            senders = List.copyOf(senders);
        }
    }

    /** 후보의 송신지 하나(ops-metrics.yaml CandidateSender, H13). */
    record Sender(String ip, long events) {
    }
}
