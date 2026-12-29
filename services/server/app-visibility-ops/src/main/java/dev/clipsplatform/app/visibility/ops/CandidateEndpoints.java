package dev.clipsplatform.app.visibility.ops;

// 처음 보는 로그 종류 후보 (log-onboarding.yaml /api/v1/ingest/candidates*, docs/spec/ingest-config.md IC-R9·R18·D5, §4.10).
//
// | 경로 | 원천 |
// | GET candidates, {id} | ingest 여럿의 후보 표(IngestTables)를 candidate_id로 합친다. 상태는 후보로 만든 로그 유형(PostgreSQL) |
// | PUT {id}/status | 무시(ignored)·되살리기. 메모리에만 둔다 — 후보 카운터와 같은 수명이다 |
// | GET {id}/quarantine | 격리 원본은 ingest 로컬 디스크에 있다. ingest마다 GET /internal/quarantine을 부르고 합친다. 조회마다 감사 |
// | POST {id}/reprocess | ingest마다 POST /internal/quarantine/reprocess. 그 ingest가 새 리비전을 아직 적용하지 않았으면 기다렸다가 다시 시킨다 |
//
// 원본(raw)은 적대적 입력이다. 그대로 옮기되 감사에는 줄 수만 남긴다(IC-N13).

import dev.clipsplatform.app.visibility.search.ApiRequest;
import dev.clipsplatform.platform.internalauth.InternalToken;
import dev.clipsplatform.app.visibility.search.ApiResponse;
import dev.clipsplatform.data.ingestconfig.CandidateLink;
import dev.clipsplatform.data.ingestconfig.IngestConfig;
import dev.clipsplatform.data.ingestconfig.StoredListener;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonBool;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.json.JsonString;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/** 후보 엔드포인트. 스레드 안전하다. */
final class CandidateEndpoints implements AutoCloseable {

    static final String PREFIX = "/api/v1/ingest/candidates";

    /** S5 후보 ID(ops-metrics.yaml CandidateCounter.candidate_id). 경로·ingest 질의에 들어가므로 이 규칙만 받는다. */
    private static final Pattern CANDIDATE_ID = Pattern.compile("^[0-9a-f]{32}$");

    /** spec CounterStatus.candidate_limit(IC-N3). */
    static final int CANDIDATE_LIMIT = 1000;

    /** spec getCandidateQuarantine.limit. */
    private static final int MAX_QUARANTINE_LIMIT = 200;
    private static final int DEFAULT_QUARANTINE_LIMIT = 50;

    /** 격리 원본 한 쪽 응답 상한: 200줄 × 8,192자(UTF-8 최대 3배) + 여유. */
    private static final int MAX_QUARANTINE_BYTES = 8 * 1024 * 1024;

    /** ingest 내부 호출 하나의 시간 상한. */
    private static final Duration CALL_TIMEOUT = Duration.ofSeconds(5);

    /** 재처리 대기: 그 ingest가 리비전을 적용하기를 이 간격으로 다시 묻고, 이 시간이 지나면 그만둔다. */
    static final Duration REPROCESS_RETRY = Duration.ofSeconds(5);
    static final Duration REPROCESS_GIVE_UP = Duration.ofMinutes(10);

    private static final Set<String> STATUSES = Set.of("new", "ignored", "drafting", "registered");

    private static final System.Logger LOG = System.getLogger(CandidateEndpoints.class.getName());

    private final IngestConfig config;
    private final IngestTables tables;
    private final AuditLog audit;
    private final Clock clock;
    private final BoundedHttp http;
    /** 관리자가 무시한 후보. 후보 표 상한만큼만 기억한다. */
    private final Set<String> ignored = ConcurrentHashMap.newKeySet();
    private final ExecutorService retries = Executors.newVirtualThreadPerTaskExecutor();

    /** ingest 내부 API에 보낼 공유 토큰(FX10, common.yaml internalToken). */
    private final InternalToken internalToken;

    CandidateEndpoints(IngestConfig config, IngestTables tables, AuditLog audit, Clock clock, InternalToken internalToken) {
        this.internalToken = java.util.Objects.requireNonNull(internalToken);
        this.config = config;
        this.tables = tables;
        this.audit = audit;
        this.clock = clock;
        this.http = new BoundedHttp(CALL_TIMEOUT, MAX_QUARANTINE_BYTES);
    }

    static boolean handles(String path) {
        return path.equals(PREFIX) || path.startsWith(PREFIX + "/");
    }

    Optional<ApiResponse> route(ApiRequest request, Caller caller) {
        String path = request.path();
        String method = request.method();
        if (PREFIX.equals(path)) {
            return "GET".equals(method) ? Optional.of(list(request, caller)) : Optional.empty();
        }
        String[] parts = path.substring(PREFIX.length() + 1).split("/", -1);
        String id = parts[0];
        if (!CANDIDATE_ID.matcher(id).matches()) {
            return Optional.of(notFound(caller));
        }
        if (parts.length == 1 && "GET".equals(method)) {
            return Optional.of(merged(caller).stream().filter(c -> c.id.equals(id)).findFirst()
                    .map(candidate -> OpsProblems.json(200, candidate.toJson().toJson(), caller.requestId()))
                    .orElseGet(() -> notFound(caller)));
        }
        if (parts.length == 2 && "status".equals(parts[1]) && "PUT".equals(method)) {
            return Optional.of(setStatus(id, request, caller));
        }
        if (parts.length == 2 && "quarantine".equals(parts[1]) && "GET".equals(method)) {
            return Optional.of(quarantine(id, request, caller));
        }
        if (parts.length == 2 && "reprocess".equals(parts[1]) && "POST".equals(method)) {
            return Optional.of(reprocess(id, caller));
        }
        return Optional.empty();
    }

    // --- 목록 ---------------------------------------------------------------------------------------------

    private ApiResponse list(ApiRequest request, Caller caller) {
        List<String> problems = new ArrayList<>();
        int limit = Parameters.limit(request, problems);
        Optional<Integer> offset = Parameters.offsetCursor(request, problems);
        Optional<String> status = request.queryParameter("status");
        if (status.filter(value -> !STATUSES.contains(value)).isPresent()) {
            problems.add("status");
        }
        Optional<String> format = request.queryParameter("format");
        // S33: 장비 패널 "로그 확인"의 처음 보는 종류 — 그 장비가 보낸 후보만(IC-R28).
        Optional<Long> device = Parameters.integer(request, "device_id", 1, 9_007_199_254_740_991L, problems);
        if (!problems.isEmpty()) {
            return Parameters.badRequest(problems, caller.requestId());
        }
        List<Merged> all = merged(caller).stream()
                // spec: status를 생략하면 ignored를 뺀 전부.
                .filter(c -> status.map(c.status::equals).orElse(!"ignored".equals(c.status)))
                // H13: ingest가 후보의 첫 줄로 정한 형식(옛 ingest면 unknown)으로 거른다.
                .filter(c -> format.map(c.format::equals).orElse(true))
                .filter(c -> device.map(id -> c.deviceId == id).orElse(true))
                .toList();
        int from = Math.min(offset.orElse(0), all.size());
        int to = Math.min(from + limit, all.size());
        List<Json> items = new ArrayList<>();
        all.subList(from, to).forEach(candidate -> items.add(candidate.toJson()));
        Optional<String> next = to < all.size() ? Optional.of(Parameters.encodeOffset(to)) : Optional.empty();
        long evicted = 0;
        Instant since = Instant.EPOCH;
        for (IngestTables.Tables table : tables.latest()) {
            if (table.candidates().isPresent()) {
                evicted += table.candidates().get().evictedTotal();
                Instant started = table.candidates().get().since().orElse(Instant.EPOCH);
                // spec: 합친 ingest들 중 가장 늦게 기동한 시각.
                since = started.isAfter(since) ? started : since;
            }
        }
        JsonObject counters = JsonObject.builder()
                .put("since", (since.equals(Instant.EPOCH) ? clock.instant() : since).toString())
                .put("candidate_limit", CANDIDATE_LIMIT)
                .put("candidates_evicted", evicted)
                .build();
        return OpsProblems.json(200, JsonObject.builder().put("candidates", new JsonArray(items))
                .put("page", Parameters.page(next)).put("counters", counters).build().toJson(), caller.requestId());
    }

    /** ingest 여럿의 후보를 candidate_id로 합친다(건수 합, 처음은 가장 이른 것, 마지막·리스너는 가장 늦은 것). */
    private List<Merged> merged(Caller caller) {
        Map<String, CandidateLink> links = config.candidateLinks();
        Map<String, StoredListener> listeners = listenersById();
        Map<String, Merged> byId = new LinkedHashMap<>();
        for (IngestTables.Tables table : tables.latest()) {
            for (IngestTables.CandidateRow row : table.candidates().map(IngestTables.Candidates::items)
                    .orElse(List.of())) {
                byId.computeIfAbsent(row.candidateId(), Merged::new).add(row);
            }
        }
        List<Merged> out = new ArrayList<>();
        for (Merged candidate : byId.values()) {
            Optional<StoredListener> listener = candidate.listenerId.map(listeners::get);
            if (listener.isEmpty()) {
                // spec Candidate.listener는 필수다. 리스너를 지운 뒤 남은 후보 행은 지어내지 않고 뺀다(H9.md spec 제안).
                LOG.log(System.Logger.Level.DEBUG, "리스너를 모르는 후보를 목록에서 뺀다: request_id={0}",
                        caller.requestId());
                continue;
            }
            candidate.listener = listener;
            CandidateLink link = links.get(candidate.id);
            candidate.link = Optional.ofNullable(link);
            candidate.status = link != null ? (link.registered() ? "registered" : "drafting")
                    : ignored.contains(candidate.id) ? "ignored" : "new";
            out.add(candidate);
        }
        out.sort(Comparator.comparing((Merged c) -> c.lastSeen).reversed().thenComparing(c -> c.id));
        return out;
    }

    /** 합치는 중의 후보(요청 하나 안에서만 산다). */
    private static final class Merged {
        private final String id;
        private long deviceId;
        private String logTypeId = "";
        private Optional<String> moduleValue = Optional.empty();
        private Optional<String> listenerId = Optional.empty();
        private long events;
        private Instant firstSeen = Instant.MAX;
        private Instant lastSeen = Instant.MIN;
        private Optional<StoredListener> listener = Optional.empty();
        private Optional<CandidateLink> link = Optional.empty();
        private String status = "new";
        private String format = "unknown";
        private double formatConfidence;
        private String signature = "";
        private long formatEvents = -1;
        private final Map<String, Long> senders = new LinkedHashMap<>();
        private long senderCount;

        Merged(String id) {
            this.id = id;
        }

        void add(IngestTables.CandidateRow row) {
            events = Math.addExact(events, row.events());
            if (row.firstSeen().isBefore(firstSeen)) {
                firstSeen = row.firstSeen();
            }
            if (row.lastSeen().isAfter(lastSeen)) {
                lastSeen = row.lastSeen();
                listenerId = row.listenerId();
            }
            // 형식·서명(H13): ingest마다 자기 첫 줄로 정한다. 가장 많이 받은 ingest의 것을 쓴다.
            if (row.format().isPresent() && row.events() > formatEvents) {
                formatEvents = row.events();
                format = row.format().get();
                formatConfidence = row.formatConfidence().orElse(0.0);
                signature = row.signature().orElse("");
            }
            row.senders().forEach(s -> senders.merge(s.ip(), s.events(), Long::sum));
            // spec: ingest들의 값을 더한다(같은 IP가 두 ingest에 있으면 두 번 센다 — 근사값).
            senderCount = Math.addExact(senderCount, row.senderCount().orElse((long) row.senders().size()));
            // 후보 키(장비, 로그 유형, 모듈 칸 값)는 ID가 같으면 같다.
            deviceId = row.deviceId();
            logTypeId = row.logTypeId();
            moduleValue = row.moduleValue();
        }

        /** 많이 보낸 순 16개(spec Candidate.senders). */
        private JsonArray topSenders() {
            List<Json> out = new ArrayList<>();
            senders.entrySet().stream()
                    .sorted(Map.Entry.<String, Long>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()))
                    .limit(16).forEach(e -> out.add(Json.of(e.getKey())));
            return new JsonArray(out);
        }

        JsonObject toJson() {
            StoredListener on = listener.orElseThrow();
            return JsonObject.builder()
                    .put("id", id)
                    .put("status", status)
                    .put("listener", JsonObject.builder().put("protocol", on.protocol()).put("port", on.port()).build())
                    // H13: ingest 후보 카운터의 형식·서명·송신지(ops-metrics.yaml CandidateCounter). 옛 ingest는 내지 않는다.
                    .put("format", format)
                    .put("format_confidence", JsonNumber.of(formatConfidence))
                    .put("signature", signature)
                    .put("senders", topSenders())
                    .put("sender_count", Math.max(senderCount, senders.size()))
                    .put("event_count", events)
                    .put("first_seen", firstSeen.toString())
                    .put("last_seen", lastSeen.toString())
                    .put("suggested_name", Json.ofNull())
                    .put("log_type_id", link.map(l -> Json.of(l.logTypeId())).orElse(Json.ofNull()))
                    .put("device_id", deviceId)
                    .put("rejected_by_log_type_id", logTypeId.isEmpty() ? Json.ofNull() : Json.of(logTypeId))
                    .put("module_value", ConfigJson.text(moduleValue))
                    .build();
        }
    }

    private ApiResponse setStatus(String id, ApiRequest request, Caller caller) {
        BodyReader.Parsed parsed = BodyReader.parse(request.body(), false, caller.requestId());
        if (parsed.rejected().isPresent()) {
            return parsed.rejected().get();
        }
        BodyReader body = parsed.reader().orElseThrow().closed(Set.of("status"));
        // spec: drafting·registered는 server가 정하는 상태라 받지 않는다(400).
        Optional<String> status = body.oneOf("status", Set.of("new", "ignored"), true);
        Optional<ApiResponse> rejected = body.rejection(caller.requestId());
        if (rejected.isPresent()) {
            return rejected.get();
        }
        Optional<Merged> candidate = merged(caller).stream().filter(c -> c.id.equals(id)).findFirst();
        if (candidate.isEmpty()) {
            return notFound(caller);
        }
        if ("ignored".equals(status.orElseThrow()) && ignored.size() < CANDIDATE_LIMIT) {
            ignored.add(id);
        } else {
            ignored.remove(id);
        }
        return merged(caller).stream().filter(c -> c.id.equals(id)).findFirst()
                .map(c -> OpsProblems.json(200, c.toJson().toJson(), caller.requestId()))
                .orElseGet(() -> notFound(caller));
    }

    // --- 격리 원본 (IC-R9, §4.10) ---------------------------------------------------------------------------

    /**
     * ingest마다 차례로 쪽을 넘긴다: 커서 = (ingest 순번, 그 ingest의 커서). 한 쪽의 줄은 한 ingest의 것이고 그 안에서
     * 수신 시각 내림차순이다 — ingest 사이를 한 줄로 섞지 않는다(그러려면 ingest 커서를 일부만 넘길 수 있어야 한다).
     * 요약(summary)·재처리 상태는 모든 ingest의 합이다.
     */
    private ApiResponse quarantine(String id, ApiRequest request, Caller caller) {
        List<String> problems = new ArrayList<>();
        int limit = Parameters.integer(request, "limit", 1, MAX_QUARANTINE_LIMIT, problems)
                .orElse((long) DEFAULT_QUARANTINE_LIMIT).intValue();
        Optional<QuarantineCursor> cursor = request.queryParameter("cursor").map(QuarantineCursor::decode)
                .orElse(Optional.of(new QuarantineCursor(0, Optional.empty())));
        if (cursor.isEmpty()) {
            problems.add("cursor");
        }
        if (!problems.isEmpty()) {
            return Parameters.badRequest(problems, caller.requestId());
        }
        List<ScrapeTarget> ingests = tables.targets();
        Map<String, StoredListener> listeners = listenersById();
        int index = Math.min(cursor.get().ingest(), ingests.size());
        List<Json> entries = new ArrayList<>();
        Optional<String> next = Optional.empty();
        Summary summary = new Summary();
        int reached = 0;
        for (int i = 0; i < ingests.size(); i++) {
            boolean paging = i == index;
            Optional<JsonObject> page = readQuarantine(ingests.get(i), id, paging ? limit : 1,
                    paging ? cursor.get().ingestCursor() : Optional.empty(), caller.requestId());
            if (page.isEmpty()) {
                if (paging) {
                    next = nextIngest(i, ingests.size());
                }
                continue;
            }
            reached++;
            summary.add(page.get());
            if (paging) {
                Optional<String> instance = instanceOf(ingests.get(i));
                for (JsonObject entry : objects(page.get(), "entries")) {
                    entry(entry, ingests.get(i).process(), instance, listeners).ifPresent(entries::add);
                }
                Optional<String> ingestNext = page.get().find("page").filter(JsonObject.class::isInstance)
                        .flatMap(p -> ((JsonObject) p).find("next_cursor")).filter(JsonString.class::isInstance)
                        .map(v -> ((JsonString) v).value()).filter(v -> v.length() <= 4096);
                next = ingestNext.isPresent()
                        ? Optional.of(new QuarantineCursor(i, ingestNext).encode()) : nextIngest(i, ingests.size());
            }
        }
        if (!ingests.isEmpty() && reached == 0) {
            return OpsProblems.problem(OpsProblems.SERVICE_UNAVAILABLE, "격리분을 가진 ingest에 닿을 수 없다",
                    caller.requestId());
        }
        boolean known = merged(caller).stream().anyMatch(c -> c.id.equals(id));
        if (!known && summary.lines == 0 && entries.isEmpty()) {
            return notFound(caller);
        }
        audit.record("ingest.quarantine.read", "candidate/" + id, caller.actor(), caller.requestId(),
                Optional.empty(), Optional.of(JsonObject.builder().put("lines", entries.size()).build()));
        JsonObject body = JsonObject.builder()
                .put("candidate_id", id)
                .put("entries", new JsonArray(entries))
                .put("page", Parameters.page(next))
                .put("summary", summary.toJson())
                .put("reprocess", summary.reprocess())
                .put("partial", reached < ingests.size())
                .build();
        return OpsProblems.json(200, body.toJson(), caller.requestId());
    }

    private static Optional<String> nextIngest(int current, int count) {
        return current + 1 < count ? Optional.of(new QuarantineCursor(current + 1, Optional.empty()).encode())
                : Optional.empty();
    }

    /**
     * ingest의 QuarantineEntry를 명세 칸만 남겨 옮기고 process·instance·listener(H13: listener_id의 프로토콜·포트, 모르면
     * null)를 채운다. 모양이 틀린 줄은 뺀다.
     */
    private static Optional<JsonObject> entry(JsonObject entry, String process, Optional<String> instance,
            Map<String, StoredListener> listeners) {
        Optional<Json> receivedAt = entry.find("received_at").filter(v -> MetricsShape.instant(v).isPresent());
        Optional<Json> deviceId = entry.find("device_id").filter(v -> v instanceof JsonNumber n && n.integral()
                && n.longValue() >= 1);
        Optional<Json> raw = entry.find("raw").filter(v -> v instanceof JsonString s && s.value().length() <= 8192);
        Optional<Json> truncated = entry.find("raw_truncated").filter(JsonBool.class::isInstance);
        Optional<Json> size = entry.find("size_bytes").filter(v -> v instanceof JsonNumber n && n.integral()
                && n.longValue() >= 0);
        if (receivedAt.isEmpty() || deviceId.isEmpty() || raw.isEmpty() || truncated.isEmpty() || size.isEmpty()) {
            return Optional.empty();
        }
        JsonObject.Builder out = JsonObject.builder().put("received_at", receivedAt.get())
                .put("device_id", deviceId.get()).put("raw", raw.get()).put("raw_truncated", truncated.get())
                .put("size_bytes", size.get());
        Optional<String> listenerId = entry.find("listener_id")
                .filter(v -> v instanceof JsonString s && s.value().length() <= 64).map(v -> ((JsonString) v).value());
        listenerId.ifPresent(v -> out.put("listener_id", v));
        out.put("listener", listenerId.map(listeners::get).<Json>map(CandidateEndpoints::listenerRef)
                .orElse(Json.ofNull()));
        entry.find("source_ip").filter(v -> v instanceof JsonString s && s.value().length() <= 45)
                .ifPresent(v -> out.put("source_ip", v));
        out.put("process", process);
        instance.ifPresent(name -> out.put("instance", name));
        return Optional.of(out.build());
    }

    /** ingest마다의 요약을 더한다(spec QuarantineSummary·ReprocessState). 요청 하나 안에서만 쓰는 가변 값이다. */
    private static final class Summary {
        private long lines;
        private long bytes;
        private Optional<Instant> oldest = Optional.empty();
        private Optional<Instant> newest = Optional.empty();
        private long retentionSeconds = Duration.ofDays(7).toSeconds();
        private final List<String> states = new ArrayList<>();
        private Optional<JsonObject> lastReprocess = Optional.empty();

        void add(JsonObject page) {
            JsonObject summary = page.find("summary").filter(JsonObject.class::isInstance).map(JsonObject.class::cast)
                    .orElse(new JsonObject(Map.of()));
            lines = Math.addExact(lines, count(summary, "lines"));
            bytes = Math.addExact(bytes, count(summary, "bytes"));
            summary.find("oldest_received_at").flatMap(MetricsShape::instant).ifPresent(at -> oldest =
                    Optional.of(oldest.filter(o -> o.isBefore(at)).orElse(at)));
            summary.find("newest_received_at").flatMap(MetricsShape::instant).ifPresent(at -> newest =
                    Optional.of(newest.filter(n -> n.isAfter(at)).orElse(at)));
            long retention = count(summary, "retention_seconds");
            if (retention > 0) {
                retentionSeconds = retention;
            }
            page.find("reprocess").filter(JsonObject.class::isInstance).map(JsonObject.class::cast)
                    .ifPresent(state -> {
                        states.add(state.find("state").filter(JsonString.class::isInstance)
                                .map(v -> ((JsonString) v).value()).orElse("none"));
                        lastReprocess = Optional.of(state);
                    });
        }

        JsonObject toJson() {
            return JsonObject.builder()
                    .put("lines", lines)
                    .put("bytes", bytes)
                    .put("oldest_received_at", ConfigJson.time(oldest))
                    .put("newest_received_at", ConfigJson.time(newest))
                    .put("retention_seconds", retentionSeconds)
                    .build();
        }

        /**
         * 합친 재처리 상태: 하나라도 도는 중이면 running, 아니면 하나라도 실패면 failed, 모두 done이면 done, 그 밖은 none.
         * 숫자 칸은 ingest마다 달라 합치지 않는다 — ingest가 하나면 그 값을 그대로 쓴다.
         */
        JsonObject reprocess() {
            String state = states.contains("running") ? "running" : states.contains("failed") ? "failed"
                    : !states.isEmpty() && states.stream().allMatch("done"::equals) ? "done" : "none";
            if (states.size() == 1 && lastReprocess.isPresent()) {
                return reprocessShape(lastReprocess.get());
            }
            return JsonObject.builder().put("state", state).build();
        }
    }

    /** ingest의 ReprocessState를 명세 칸만 남긴다. */
    private static JsonObject reprocessShape(JsonObject state) {
        JsonObject.Builder out = JsonObject.builder();
        String value = state.find("state").filter(JsonString.class::isInstance).map(v -> ((JsonString) v).value())
                .filter(Set.of("none", "running", "done", "failed")::contains).orElse("none");
        out.put("state", value);
        for (String name : List.of("revision", "lines_total", "lines_done", "lines_unmatched")) {
            state.find(name).filter(v -> v instanceof JsonNumber n && n.integral() && n.longValue() >= 0)
                    .ifPresent(v -> out.put(name, v));
        }
        for (String name : List.of("started_at", "finished_at")) {
            state.find(name).filter(v -> MetricsShape.instant(v).isPresent()).ifPresent(v -> out.put(name, v));
        }
        state.find("error").filter(v -> v instanceof JsonString s && s.value().length() <= 512)
                .ifPresent(v -> out.put("error", v));
        return out.build();
    }

    private Optional<JsonObject> readQuarantine(ScrapeTarget ingest, String candidate, int limit,
            Optional<String> cursor, String requestId) {
        StringBuilder query = new StringBuilder("/internal/quarantine?candidate=").append(candidate)
                .append("&limit=").append(limit);
        cursor.ifPresent(c -> query.append("&cursor=").append(URLEncoder.encode(c, StandardCharsets.UTF_8)));
        HttpRequest request = HttpRequest.newBuilder(internal(ingest, query.toString())).timeout(CALL_TIMEOUT)
                .header("X-Request-Id", requestId).header(InternalToken.HEADER, internalToken.value()).GET().build();
        return call(request).filter(response -> response.statusCode() == 200).flatMap(response -> object(response));
    }

    private Map<String, StoredListener> listenersById() {
        Map<String, StoredListener> out = new LinkedHashMap<>();
        config.listeners().list().listeners().forEach(listener -> out.put(listener.id(), listener));
        return out;
    }

    /** log-onboarding.yaml ListenerRef. */
    static JsonObject listenerRef(StoredListener listener) {
        return JsonObject.builder().put("protocol", listener.protocol()).put("port", listener.port()).build();
    }

    // --- 실시간 원본(H13, UnmatchedStream이 쓴다) ---------------------------------------------------------

    /**
     * {@code since} 뒤에 줄이 들어온 후보 ID(무시한 후보 제외), 최근 것부터 최대 {@code max}개. 후보 표(5초 수집)에서 고른다.
     */
    List<String> activeCandidates(Instant since, int max) {
        List<String> out = new ArrayList<>();
        for (Merged candidate : merged(Caller.system("unmatched-stream"))) {
            if (out.size() >= max) {
                break;
            }
            if (!"ignored".equals(candidate.status) && !candidate.lastSeen.isBefore(since)) {
                out.add(candidate.id);
            }
        }
        return out;
    }

    /**
     * 후보 하나의 최근 격리 줄(ingest마다 최신 {@code limit}줄). QuarantineEntry 모양(listener 포함)이고 닿지 못한 ingest는
     * 건너뛴다. 감사는 스트림을 열 때 한 번 남긴다(UnmatchedStream).
     */
    List<JsonObject> recentEntries(String candidate, int limit, String requestId) {
        if (!CANDIDATE_ID.matcher(candidate).matches()) {
            return List.of();
        }
        Map<String, StoredListener> listeners = listenersById();
        List<JsonObject> out = new ArrayList<>();
        for (ScrapeTarget ingest : tables.targets()) {
            Optional<JsonObject> page = readQuarantine(ingest, candidate, limit, Optional.empty(), requestId);
            Optional<String> instance = instanceOf(ingest);
            page.ifPresent(p -> objects(p, "entries").forEach(entry -> entry(entry, ingest.process(), instance,
                    listeners).ifPresent(out::add)));
        }
        return out;
    }

    /** 무시한 후보인가. */
    boolean isIgnored(String candidate) {
        return ignored.contains(candidate);
    }

    // --- 재처리 (IC-R18) ------------------------------------------------------------------------------------

    private ApiResponse reprocess(String id, Caller caller) {
        Optional<Merged> candidate = merged(caller).stream().filter(c -> c.id.equals(id)).findFirst();
        CandidateLink link = config.candidateLinks().get(id);
        if (candidate.isEmpty() && link == null) {
            return notFound(caller);
        }
        if (link == null || !link.registered()) {
            return OpsProblems.problem(OpsProblems.REPROCESS_NOT_READY,
                    "이 후보로 만든 로그 유형을 아직 적용하지 않았다", caller.requestId());
        }
        long minRevision = link.activationRevision().orElseGet(config::serverRevision);
        List<ScrapeTarget> ingests = tables.targets();
        List<String> outcomes = new ArrayList<>();
        List<ScrapeTarget> waiting = new ArrayList<>();
        for (ScrapeTarget ingest : ingests) {
            Optional<HttpResponse<byte[]>> response = startReprocess(ingest, id, minRevision, caller.requestId());
            String outcome = response.map(CandidateEndpoints::outcome).orElse("unreachable");
            if ("not-ready".equals(outcome)) {
                waiting.add(ingest);
            }
            outcomes.add(outcome);
        }
        if (ingests.isEmpty() || outcomes.stream().allMatch("unreachable"::equals)) {
            return OpsProblems.problem(OpsProblems.SERVICE_UNAVAILABLE, "격리분을 가진 ingest에 닿을 수 없다",
                    caller.requestId());
        }
        if (outcomes.contains("busy")) {
            return OpsProblems.problem(OpsProblems.REPROCESS_BUSY, "그 후보의 재처리가 도는 중이다", caller.requestId());
        }
        if (outcomes.stream().filter(o -> !"unreachable".equals(o)).allMatch("done"::equals)) {
            return OpsProblems.problem(OpsProblems.REPROCESS_DONE, "그 후보는 이미 재처리했다(후보당 한 번)",
                    caller.requestId());
        }
        // spec: ingest가 그 활성화의 리비전을 아직 적용하지 않았으면 202 — server가 적용을 기다렸다가 시킨다.
        waiting.forEach(ingest -> retries.execute(() -> retry(ingest, id, minRevision, caller.requestId())));
        audit.record("ingest.quarantine.reprocess", "candidate/" + id, caller.actor(), caller.requestId(),
                Optional.empty(), Optional.of(JsonObject.builder().put("min_revision", minRevision).build()));
        JsonObject state = JsonObject.builder().put("state", "running").put("revision", minRevision).build();
        return new ApiResponse(202, ApiResponse.JSON, OpsProblems.requestIdHeader(caller.requestId()),
                state.toJson());
    }

    private void retry(ScrapeTarget ingest, String id, long minRevision, String requestId) {
        Instant giveUp = clock.instant().plus(REPROCESS_GIVE_UP);
        try {
            while (clock.instant().isBefore(giveUp)) {
                Thread.sleep(REPROCESS_RETRY);
                Optional<HttpResponse<byte[]>> response = startReprocess(ingest, id, minRevision, requestId);
                if (response.isPresent() && !"not-ready".equals(outcome(response.get()))) {
                    return;
                }
            }
            LOG.log(System.Logger.Level.WARNING, "재처리를 시키지 못했다(ingest가 리비전 {0}을 적용하지 않았다): {1}",
                    minRevision, ingest.label());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private Optional<HttpResponse<byte[]>> startReprocess(ScrapeTarget ingest, String candidate, long minRevision,
            String requestId) {
        String body = JsonObject.builder().put("candidate_id", candidate).put("min_revision", minRevision).build()
                .toJson();
        HttpRequest request = HttpRequest.newBuilder(internal(ingest, "/internal/quarantine/reprocess"))
                .timeout(CALL_TIMEOUT).header("X-Request-Id", requestId).header("Content-Type", "application/json")
                .header(InternalToken.HEADER, internalToken.value())
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build();
        return call(request);
    }

    /** ingest 응답 → started·not-ready·busy·done·failed. */
    private static String outcome(HttpResponse<byte[]> response) {
        if (response.statusCode() == 202) {
            return "started";
        }
        if (response.statusCode() == 409) {
            String type = object(response).flatMap(o -> o.find("type")).filter(JsonString.class::isInstance)
                    .map(v -> ((JsonString) v).value()).orElse("");
            if (OpsProblems.REPROCESS_NOT_READY.equals(type)) {
                return "not-ready";
            }
            return OpsProblems.REPROCESS_BUSY.equals(type) ? "busy" : "done";
        }
        return "failed";
    }

    // --- 내부 호출 -----------------------------------------------------------------------------------------

    private static URI internal(ScrapeTarget ingest, String pathAndQuery) {
        // 주소는 수집 대상 설정(http://host:port)이고, 경로·질의는 이 클래스가 정한 값과 검사한 후보 ID·쪽 커서뿐이다.
        return URI.create("http://" + ingest.baseUrl().orElseThrow().getRawAuthority() + pathAndQuery);
    }

    private Optional<HttpResponse<byte[]>> call(HttpRequest request) {
        try {
            return Optional.of(http.send(request).get(CALL_TIMEOUT.toMillis() * 2, TimeUnit.MILLISECONDS));
        } catch (TimeoutException | ExecutionException e) {
            // 닿지 못함·상한 초과. 호출자가 "닿지 못한 ingest"(partial·503)로 다룬다.
            return Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }

    private static Optional<JsonObject> object(HttpResponse<byte[]> response) {
        try {
            return Json.parse(new String(response.body(), StandardCharsets.UTF_8)) instanceof JsonObject object
                    ? Optional.of(object) : Optional.empty();
        } catch (JsonParseException e) {
            return Optional.empty();
        }
    }

    private static List<JsonObject> objects(JsonObject parent, String name) {
        List<JsonObject> out = new ArrayList<>();
        parent.find(name).filter(JsonArray.class::isInstance).ifPresent(array -> {
            for (Json item : ((JsonArray) array).items()) {
                if (item instanceof JsonObject object) {
                    out.add(object);
                }
            }
        });
        return out;
    }

    private static long count(JsonObject object, String name) {
        return object.find(name).filter(v -> v instanceof JsonNumber n && n.integral() && n.longValue() >= 0)
                .map(v -> ((JsonNumber) v).longValue()).orElse(0L);
    }

    private Optional<String> instanceOf(ScrapeTarget target) {
        return tables.latest().stream().filter(t -> t.target().equals(target)).findFirst()
                .flatMap(IngestTables.Tables::instance);
    }

    private static ApiResponse notFound(Caller caller) {
        return OpsProblems.problem(OpsProblems.NOT_FOUND, "그런 후보가 없다", caller.requestId());
    }

    @Override
    public void close() {
        retries.shutdownNow();
        http.close();
    }

    /**
     * 격리 원본의 쪽 커서: 몇 번째 ingest의 어느 쪽인가.
     *
     * @param ingest 수집 대상 ingest 순번
     * @param ingestCursor 그 ingest가 준 커서
     */
    private record QuarantineCursor(int ingest, Optional<String> ingestCursor) {

        private static final String CURSOR_PREFIX = "q:";

        String encode() {
            String raw = CURSOR_PREFIX + ingest + ":" + ingestCursor.orElse("");
            return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
        }

        static Optional<QuarantineCursor> decode(String cursor) {
            try {
                if (cursor.length() > 8192) {
                    return Optional.empty();
                }
                String raw = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
                if (!raw.startsWith(CURSOR_PREFIX)) {
                    return Optional.empty();
                }
                int colon = raw.indexOf(':', CURSOR_PREFIX.length());
                if (colon < 0) {
                    return Optional.empty();
                }
                int index = Integer.parseInt(raw.substring(CURSOR_PREFIX.length(), colon));
                String rest = raw.substring(colon + 1);
                return index < 0 ? Optional.empty()
                        : Optional.of(new QuarantineCursor(index, rest.isEmpty() ? Optional.empty() : Optional.of(rest)));
            } catch (IllegalArgumentException e) {
                return Optional.empty();
            }
        }
    }
}
