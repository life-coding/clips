package dev.clipsplatform.app.visibility.ops;

// ingest 여럿의 큰 표 모으기 (docs/spec/ingest-config.md IC-D5·D8, ops-metrics.yaml GET /internal/metrics "큰 표는 요청할 때만").
//
// 1초 주기 수집(PipelineCollector)과 따로 돈다: 표가 크고(장비 10,000행, 미등록 출발지 65,536행) 화면이 초 단위로 볼
// 값이 아니라서다. 장비별 수신은 **바뀐 장비만**(devices_since 커서, ops-metrics.yaml S24) 1초마다 묻는다 — 로그 끊김 알람이 5초 안에
// 나야 한다(alerting.md §4.2.4 #3, 작업 H33). 커서를 주지 않는 ingest(그 기능이 없는 판)에는 전에처럼 5초마다 표 전체를 묻는다.
// 미등록·후보는 10초마다. 메모리에만 둔다(PostgreSQL에 쓰지 않는다) — ingest를 재기동하면 그 ingest 몫은 처음부터 센다(spec).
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
import java.net.URLEncoder;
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

    /** 수집 박자: {@code devices_since}로 바뀐 장비만 1초마다(ops-metrics.yaml "바뀐 장비만" 권고). */
    static final Duration TICK = Duration.ofSeconds(1);

    /** 표 전체를 다시 받는 간격(커서가 없을 때). spec 권고 {@code include=devices} 5초. */
    static final Duration DEVICES_INTERVAL = Duration.ofSeconds(5);

    /** 미등록·후보 표 간격(spec 권고 10초). */
    static final Duration LARGE_TABLES_INTERVAL = Duration.ofSeconds(10);

    /** 커서 모양: 불투명하지만 질의 문자열에 다시 실어 보낸다 — 보이는 ASCII 128자까지만 받는다(ops-metrics.yaml by_device_cursor). */
    private static final Pattern CURSOR = Pattern.compile("^[!-~]{1,128}$");

    /** 큰 표 응답 상한. 미등록 출발지 65,536행 × 한 행 수백 바이트를 담는다. 넘으면 그 회차는 실패로 본다. */
    static final int MAX_TABLE_BYTES = 32 * 1024 * 1024;

    /** 표 하나 요청의 시간 상한. 수 MB JSON도 루프백에서는 1초 안이다. */
    static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);

    /** 이보다 오래된 표는 "지금 지표를 못 받는다"로 본다(장비 수신 상태 unknown). 수집 주기 세 번. */
    static final Duration FRESH_FOR = DEVICES_INTERVAL.multipliedBy(3);

    /** ops-metrics.yaml IngestMetrics.by_device maxItems(장비 수 상한). */
    static final int MAX_DEVICES = 10_000;

    private static final Pattern CANDIDATE_ID = Pattern.compile("^[0-9a-f]{32}$");

    private static final System.Logger LOG = System.getLogger(IngestTables.class.getName());

    private final List<ScrapeTarget> targets;
    private final Clock clock;
    private final BoundedHttp http;
    private final Map<ScrapeTarget, Tables> latest = new ConcurrentHashMap<>();
    /** 대상별 장비 표 따라가기 상태. 수집 스레드 하나만 쓴다. */
    private final Map<ScrapeTarget, DeviceFeed> feeds = new ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler;
    private Instant lastLargeTables = Instant.MIN;

    /** 장비 표 따라가기: 다음 커서와 마지막으로 표 전체를 받은 시각. */
    private record DeviceFeed(Optional<String> cursor, Instant lastFull) {
        static final DeviceFeed NONE = new DeviceFeed(Optional.empty(), Instant.MIN);
    }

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
        scheduler.scheduleWithFixedDelay(this::tick, 0, TICK.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** 한 회차(1초마다). 10초마다 미등록·후보도 묻는다. */
    private void tick() {
        try {
            Instant now = clock.instant();
            boolean large = !now.isBefore(lastLargeTables.plus(LARGE_TABLES_INTERVAL));
            if (large) {
                lastLargeTables = now;
            }
            collect(large, now);
        } catch (RuntimeException e) {
            // 수집 스레드가 죽으면 다시 돌지 않는다(ScheduledExecutorService). 남기고 다음 회차로 넘어간다.
            LOG.log(System.Logger.Level.WARNING, "ingest 표 수집 실패: {0}", e.getClass().getName());
        }
    }

    /** 지금 한 번 모은다 — 장비 표는 커서가 있으면 바뀐 것만, 없으면 전체(기동 때 한 번, 테스트). */
    void collect(boolean withLargeTables) {
        collect(withLargeTables, clock.instant());
    }

    private void collect(boolean withLargeTables, Instant now) {
        for (ScrapeTarget target : targets) {
            DeviceFeed feed = feeds.getOrDefault(target, DeviceFeed.NONE);
            // 커서가 없는 ingest(바뀐 장비만 주는 기능이 없는 판)에는 표 전체를 5초마다만 묻는다 — 1초마다 1만 행을 받지 않게.
            boolean devicesDue = feed.cursor().isPresent() || !now.isBefore(feed.lastFull().plus(DEVICES_INTERVAL));
            if (!devicesDue && !withLargeTables) {
                continue;
            }
            StringBuilder query = new StringBuilder("include=");
            List<String> include = new ArrayList<>();
            if (devicesDue) {
                include.add("devices");
            }
            if (withLargeTables) {
                include.add("unregistered");
                include.add("candidates");
            }
            query.append(String.join(",", include));
            if (devicesDue && feed.cursor().isPresent()) {
                query.append("&devices_since=").append(URLEncoder.encode(feed.cursor().get(), StandardCharsets.UTF_8));
            }
            Optional<JsonObject> metrics = fetch(target, query.toString());
            Tables previous = latest.get(target);
            if (metrics.isEmpty()) {
                // 커서를 버린다 — 다음 회차는 표 전체부터(앞 표에 바뀐 행을 덮으면 놓친 회차의 변화가 빠진다).
                feeds.put(target, DeviceFeed.NONE);
                latest.put(target, Tables.failed(target, previous));
                continue;
            }
            JsonObject ingest = object(metrics.get(), "ingest");
            boolean changedOnly = devicesDue && feed.cursor().isPresent()
                    && text(ingest, "by_device_mode").filter("changed"::equals).isPresent();
            if (devicesDue) {
                Optional<String> cursor = text(ingest, "by_device_cursor").filter(c -> CURSOR.matcher(c).matches());
                feeds.put(target, new DeviceFeed(cursor, changedOnly ? feed.lastFull() : now));
            }
            latest.put(target, parse(target, metrics.get(), devicesDue, changedOnly, withLargeTables, previous, now));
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

    private Optional<JsonObject> fetch(ScrapeTarget target, String query) {
        URI uri = URI.create("http://" + target.baseUrl().orElseThrow().getRawAuthority()
                + "/internal/metrics?" + query);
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

    /**
     * 응답 → 표.
     *
     * @param withDevices 이번에 장비 표를 물었다. 아니면 앞 표를 그대로 둔다
     * @param changedOnly 바뀐 장비만 왔다 — 앞 표에 덮어 쓴다(ops-metrics.yaml "바뀐 장비만")
     */
    private static Tables parse(ScrapeTarget target, JsonObject metrics, boolean withDevices, boolean changedOnly,
            boolean withLargeTables, Tables previous, Instant now) {
        Optional<String> instance = target.instance().or(() -> text(metrics, "instance")
                .filter(name -> name.length() <= 64 && ListenerView.LISTENER_ID.matcher(name).matches()));
        JsonObject ingest = metrics.find("ingest").filter(JsonObject.class::isInstance).map(JsonObject.class::cast)
                .orElse(new JsonObject(Map.of()));
        Optional<List<DeviceReceipt>> before = Optional.ofNullable(previous).flatMap(Tables::devices);
        if (!withDevices) {
            return new Tables(target, instance, Optional.ofNullable(previous).flatMap(Tables::collectedAt), before,
                    withLargeTables ? Optional.of(unregistered(ingest)) : Optional.ofNullable(previous)
                            .flatMap(Tables::unregistered),
                    withLargeTables ? Optional.of(candidates(ingest)) : Optional.ofNullable(previous)
                            .flatMap(Tables::candidates));
        }
        Map<Long, DeviceReceipt> merged = new java.util.LinkedHashMap<>();
        if (changedOnly) {
            before.ifPresent(rows -> rows.forEach(row -> merged.put(row.deviceId(), row)));
        }
        for (JsonObject row : objects(ingest, "by_device")) {
            Optional<Long> id = count(row, "device_id").filter(v -> v >= 1);
            // 장비 수 상한(10,000) 밖으로 늘지 않게 — 바뀐 행 덮어쓰기가 표를 키우는 길이다.
            if (id.isPresent() && (merged.containsKey(id.get()) || merged.size() < MAX_DEVICES)) {
                merged.put(id.get(), new DeviceReceipt(id.get(), count(row, "events_total"), rate(row, "eps"),
                        time(row, "last_received_at"), count(row, "parse_failed_total"), count(row, "parse_partial_total")));
            }
        }
        List<DeviceReceipt> devices = new ArrayList<>(merged.values());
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

    /**
     * @param parseFailed (S33) 이 장비의 파싱 실패 누적 수. 옛 ingest는 내지 않는다
     * @param parsePartial (S33) 일부만 매핑한 누적 수
     */
    record DeviceReceipt(long deviceId, Optional<Long> eventsTotal, Optional<Double> eps,
            Optional<Instant> lastReceivedAt, Optional<Long> parseFailed, Optional<Long> parsePartial) {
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
