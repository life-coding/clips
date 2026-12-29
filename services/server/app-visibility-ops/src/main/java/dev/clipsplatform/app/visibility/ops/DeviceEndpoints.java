package dev.clipsplatform.app.visibility.ops;

// /api/v1/devices* (spec/openapi/device-registry.yaml, docs/spec/ingest-config.md IC-R3·R5·R10·R17·R19).
//
// 장비 대장 값의 검사(키·이름 중복, 상한, 참조)는 device-registry가 하고, 여기서는 JSON 모양(400)과 응답 모양, 감사만 한다.
// 미등록 출발지·장비별 수신 상태는 ingest 여럿의 표(IngestTables)를 합친다(IC-D5·D8).

import dev.clipsplatform.app.visibility.search.ApiRequest;
import dev.clipsplatform.app.visibility.search.ApiResponse;
import dev.clipsplatform.data.ingestconfig.IngestConfig;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.device.registry.Device;
import dev.clipsplatform.device.registry.DeviceOutages;
import dev.clipsplatform.device.registry.DeviceChange;
import dev.clipsplatform.device.registry.DevicePage;
import dev.clipsplatform.device.registry.DeviceQuery;
import dev.clipsplatform.device.registry.DeviceSpec;
import dev.clipsplatform.device.registry.IdentMode;
import dev.clipsplatform.device.registry.IssuedDeviceToken;
import dev.clipsplatform.device.registry.LogTypeRequest;
import dev.clipsplatform.device.registry.MatchKeys;
import dev.clipsplatform.device.registry.RegistryRejection;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** 장비 엔드포인트. 스레드 안전하다. */
final class DeviceEndpoints {

    static final String PREFIX = "/api/v1/devices";
    static final String UNREGISTERED_PATH = PREFIX + "/unregistered";
    /** 기간 안 장비별 끊긴 시간(H39, device-registry.yaml listDeviceOutages). */
    static final String OUTAGES_PATH = PREFIX + "/outages";
    static final String STATUS_PATH = PREFIX + "/status";

    /** spec DeviceId: 1 ~ 2^53 − 1. */
    private static final long MAX_DEVICE_ID = 9_007_199_254_740_991L;

    /** spec DeviceTokenId. */
    private static final Pattern TOKEN_ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");

    /** spec DeviceSpec·LogTypeRef·timezone 글자 규칙. 도메인이 다시 보지만 400 위치를 여기서 정확히 낸다. */
    private static final Pattern LOG_TYPE = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$");
    private static final Pattern TIMEZONE = Pattern.compile("^[A-Za-z][A-Za-z0-9_+-]*(/[A-Za-z0-9_+-]+)*$");

    /** spec UnregisteredListResponse.counters.limit_per_ingest 기본값(ingest maxUnregisteredTracked). */
    static final long DEFAULT_UNREGISTERED_LIMIT = 65_536;

    private static final Set<String> SPEC_FIELDS = Set.of("name", "device_type_code", "site_id", "ident_mode",
            "match", "log_type_id", "log_type_ids", "use_device_type_log_types", "timezone", "enabled");
    private static final Set<String> MATCH_FIELDS = Set.of("source_ips", "hostnames", "header_ids",
            "allowed_sources");
    private static final Set<String> IDENT_MODES = Set.of("ip", "hostname_first", "header_id_first");
    private static final Set<String> STATES = Set.of("receiving", "stale", "never", "unknown");
    /** spec device-registry.yaml status `device_type_code.maxItems` (= content.yaml BoardView.device_types 상한). */
    private static final int MAX_STATUS_TYPES = 16;

    private final IngestConfig config;
    private final IngestTables tables;
    private final Optional<DeviceHistory> history;
    private final Duration staleAfter;
    private final DeviceStaleThreshold threshold;
    private final ChangeAudit audit;
    private final Clock clock;

    /**
     * @param staleAfter 기본 끊김 기준(응답 {@code stale_after_seconds})
     * @param threshold 장비별 끊김 기준(알람과 같은 학습 문턱). {@link DeviceStaleThreshold#fixed()}면 모든 장비가 기본 기준
     */
    DeviceEndpoints(IngestConfig config, IngestTables tables, Optional<DeviceHistory> history, Duration staleAfter,
            DeviceStaleThreshold threshold, ChangeAudit audit, Clock clock) {
        this.config = config;
        this.tables = tables;
        this.history = history;
        this.staleAfter = staleAfter;
        this.threshold = threshold;
        this.audit = audit;
        this.clock = clock;
    }

    /** 이 경로를 맡는가. */
    static boolean handles(String path) {
        return path.equals(PREFIX) || path.startsWith(PREFIX + "/");
    }

    /**
     * 요청 하나.
     *
     * @return 맡지 않는 메서드·경로면 빈 값(호출자가 404)
     */
    Optional<ApiResponse> route(ApiRequest request, Caller caller) {
        String path = request.path();
        String method = request.method();
        if (PREFIX.equals(path)) {
            return switch (method) {
                case "GET" -> Optional.of(list(request, caller));
                case "POST" -> Optional.of(create(request, caller));
                default -> Optional.empty();
            };
        }
        if (UNREGISTERED_PATH.equals(path) && "GET".equals(method)) {
            return Optional.of(unregistered(request, caller));
        }
        if (STATUS_PATH.equals(path) && "GET".equals(method)) {
            return Optional.of(status(request, caller));
        }
        if (OUTAGES_PATH.equals(path) && "GET".equals(method)) {
            return Optional.of(outages(request, caller));
        }
        String[] parts = path.substring(PREFIX.length() + 1).split("/", -1);
        Optional<Long> id = deviceId(parts[0]);
        if (parts.length == 1) {
            return switch (method) {
                case "GET" -> Optional.of(id.map(value -> get(value, caller)).orElseGet(() -> notFound(caller)));
                case "PUT" -> Optional.of(id.map(value -> update(value, request, caller)).orElseGet(() -> notFound(caller)));
                case "DELETE" -> Optional.of(id.map(value -> delete(value, caller)).orElseGet(() -> notFound(caller)));
                default -> Optional.empty();
            };
        }
        if (parts.length == 2 && "tokens".equals(parts[1]) && "POST".equals(method)) {
            return Optional.of(id.map(value -> issue(value, request, caller)).orElseGet(() -> notFound(caller)));
        }
        if (parts.length == 3 && "tokens".equals(parts[1]) && "DELETE".equals(method)) {
            return Optional.of(id.map(value -> revoke(value, parts[2], caller)).orElseGet(() -> notFound(caller)));
        }
        return Optional.empty();
    }

    private ApiResponse list(ApiRequest request, Caller caller) {
        List<String> problems = new ArrayList<>();
        boolean includeDeleted = Parameters.bool(request, "include_deleted", problems).orElse(false);
        Optional<Long> type = Parameters.integer(request, "device_type_code", 1, 4_294_967_295L, problems);
        Optional<Long> site = Parameters.integer(request, "site_id", 0, 4_294_967_295L, problems);
        Optional<String> text = Parameters.text(request, "q", 1, 64, problems);
        int limit = Parameters.limit(request, problems);
        if (!problems.isEmpty()) {
            return Parameters.badRequest(problems, caller.requestId());
        }
        try {
            DevicePage page = config.registry().list(caller.tenantId(), new DeviceQuery(includeDeleted, type, site,
                    text, request.queryParameter("cursor"), limit));
            List<Json> devices = new ArrayList<>();
            page.devices().forEach(device -> devices.add(ConfigJson.device(device)));
            return OpsProblems.json(200, JsonObject.builder()
                    .put("devices", new JsonArray(devices))
                    .put("page", Parameters.page(page.nextCursor()))
                    .put("revision", page.revision())
                    .build().toJson(), caller.requestId());
        } catch (RegistryRejection e) {
            return ConfigProblems.of(e, caller.requestId());
        }
    }

    private ApiResponse get(long id, Caller caller) {
        try {
            return OpsProblems.json(200, ConfigJson.device(config.registry().get(caller.tenantId(), id)).toJson(),
                    caller.requestId());
        } catch (RegistryRejection e) {
            return ConfigProblems.of(e, caller.requestId());
        }
    }

    private ApiResponse create(ApiRequest request, Caller caller) {
        Parsed parsed = spec(request, caller.requestId());
        if (parsed.rejected().isPresent()) {
            return parsed.rejected().get();
        }
        try {
            Device created = audit.change(who(caller), Device.class,
                    device -> Optional.of(entry("device.create", "device", Long.toString(device.id()), Optional.empty(),
                            Optional.of(ConfigJson.device(device)))),
                    () -> config.registry().create(caller.tenantId(), parsed.spec().orElseThrow(), caller.actor()));
            JsonObject body = ConfigJson.device(created);
            Map<String, String> headers = OpsProblems.requestIdHeader(caller.requestId());
            headers.put("Location", PREFIX + "/" + created.id());
            return new ApiResponse(201, ApiResponse.JSON, headers, body.toJson());
        } catch (RegistryRejection e) {
            return ConfigProblems.of(e, caller.requestId());
        }
    }

    private ApiResponse update(long id, ApiRequest request, Caller caller) {
        Parsed parsed = spec(request, caller.requestId());
        if (parsed.rejected().isPresent()) {
            return parsed.rejected().get();
        }
        try {
            DeviceChange change = audit.change(who(caller), DeviceChange.class,
                    result -> Optional.of(entry("device.update", "device", Long.toString(id),
                            Optional.of(ConfigJson.device(result.before())), Optional.of(ConfigJson.device(result.after())))),
                    () -> config.registry().update(caller.tenantId(), id, parsed.spec().orElseThrow(), caller.actor()));
            JsonObject after = ConfigJson.device(change.after());
            return OpsProblems.json(200, after.toJson(), caller.requestId());
        } catch (RegistryRejection e) {
            return ConfigProblems.of(e, caller.requestId());
        }
    }

    private ApiResponse delete(long id, Caller caller) {
        try {
            audit.changeOptional(who(caller), Device.class, before -> entry("device.delete", "device", Long.toString(id),
                            Optional.of(ConfigJson.device(before)), Optional.empty()),
                    () -> config.registry().delete(caller.tenantId(), id, caller.actor()));
            return new ApiResponse(204, ApiResponse.JSON, OpsProblems.requestIdHeader(caller.requestId()), "");
        } catch (RegistryRejection e) {
            return ConfigProblems.of(e, caller.requestId());
        }
    }

    private ApiResponse issue(long id, ApiRequest request, Caller caller) {
        BodyReader.Parsed parsed = BodyReader.parse(request.body(), true, caller.requestId());
        if (parsed.rejected().isPresent()) {
            return parsed.rejected().get();
        }
        BodyReader body = parsed.reader().orElseThrow().closed(Set.of("label"));
        Optional<String> label = body.text("label", 0, 64, Optional.empty(), false);
        Optional<ApiResponse> rejected = body.rejection(caller.requestId());
        if (rejected.isPresent()) {
            return rejected.get();
        }
        try {
            // spec: 감사 이벤트에는 토큰 id만 남긴다(원문은 이 응답에만).
            IssuedDeviceToken issued = audit.change(who(caller), IssuedDeviceToken.class,
                    token -> Optional.of(entry("device.token.issue", "device_token", id + "/" + token.id(),
                            Optional.empty(), Optional.of(JsonObject.builder().put("id", token.id())
                                    .put("device_id", id).put("label", ConfigJson.text(token.label())).build()))),
                    () -> config.registry().issueToken(caller.tenantId(), id, label, caller.actor()));
            Map<String, String> headers = OpsProblems.requestIdHeader(caller.requestId());
            // 원문을 중간 캐시·브라우저 기록에 남기지 않는다(spec).
            headers.put("Cache-Control", "no-store");
            return new ApiResponse(201, ApiResponse.JSON, headers, ConfigJson.issued(issued).toJson());
        } catch (RegistryRejection e) {
            return ConfigProblems.of(e, caller.requestId());
        }
    }

    private ApiResponse revoke(long id, String tokenId, Caller caller) {
        try {
            // 규칙 밖의 토큰 id는 우리가 발급한 것일 수 없다 — 없는 토큰과 같다(멱등 204). 장비가 없으면 그래도 404다.
            if (TOKEN_ID.matcher(tokenId).matches()) {
                audit.change(who(caller), Boolean.class, revoked -> revoked
                        ? Optional.of(entry("device.token.revoke", "device_token", id + "/" + tokenId,
                                Optional.of(JsonObject.builder().put("id", tokenId).put("device_id", id).build()),
                                Optional.empty()))
                        : Optional.empty(),
                        () -> config.registry().revokeToken(caller.tenantId(), id, tokenId, caller.actor()));
            } else {
                config.registry().get(caller.tenantId(), id);
            }
            return new ApiResponse(204, ApiResponse.JSON, OpsProblems.requestIdHeader(caller.requestId()), "");
        } catch (RegistryRejection e) {
            return ConfigProblems.of(e, caller.requestId());
        }
    }

    private static ChangeAudit.Who who(Caller caller) {
        return caller.who();
    }

    private static ChangeAudit.Entry entry(String legacy, String type, String id, Optional<Json> before,
            Optional<Json> after) {
        return new ChangeAudit.Entry(ChangeAudit.DEVICE_WRITE, type, id,
                ChangeAudit.nameOf(after.isPresent() ? after : before), before, after, legacy);
    }

    // --- 미등록 출발지 (IC-R5, IC-D5) --------------------------------------------------------------------

    private ApiResponse unregistered(ApiRequest request, Caller caller) {
        List<String> problems = new ArrayList<>();
        int limit = Parameters.limit(request, problems);
        Optional<Integer> offset = Parameters.offsetCursor(request, problems);
        if (!problems.isEmpty()) {
            return Parameters.badRequest(problems, caller.requestId());
        }
        Set<String> registered = config.registry().registeredSourceIps(caller.tenantId());
        Map<String, Merged> merged = new HashMap<>();
        int reporting = 0;
        long evicted = 0;
        long limitPerIngest = DEFAULT_UNREGISTERED_LIMIT;
        for (IngestTables.Tables table : tables.latest()) {
            if (table.unregistered().isEmpty()) {
                continue;
            }
            reporting++;
            IngestTables.Unregistered rows = table.unregistered().get();
            evicted += rows.evictedTotal();
            limitPerIngest = rows.limit().filter(v -> v > 0).orElse(limitPerIngest);
            for (IngestTables.UnregisteredRow row : rows.sources()) {
                // spec: 지금 등록된 장비와 맞는 출발지는 뺀다(ingest가 아직 새 리비전을 적용하지 않아 센 것 포함).
                if (!registered.contains(row.sourceIp())) {
                    merged.computeIfAbsent(row.sourceIp(), Merged::new).add(row);
                }
            }
        }
        List<Merged> sorted = merged.values().stream()
                .sorted(Comparator.comparing((Merged m) -> m.lastSeen).reversed().thenComparing(m -> m.sourceIp))
                .toList();
        int from = Math.min(offset.orElse(0), sorted.size());
        int to = Math.min(from + limit, sorted.size());
        List<Json> sources = new ArrayList<>();
        sorted.subList(from, to).forEach(m -> sources.add(m.toJson()));
        Optional<String> next = to < sorted.size() ? Optional.of(Parameters.encodeOffset(to)) : Optional.empty();
        JsonObject counters = JsonObject.builder()
                .put("total", sorted.size())
                .put("limit_per_ingest", limitPerIngest)
                .put("evicted_total", evicted)
                .put("ingests_reporting", reporting)
                .put("ingests_expected", tables.targets().size())
                .build();
        return OpsProblems.json(200, JsonObject.builder().put("sources", new JsonArray(sources))
                .put("page", Parameters.page(next)).put("counters", counters).build().toJson(), caller.requestId());
    }

    /** spec: 출발지 IP로 합친다 — 건수는 더하고, 처음 시각은 가장 이른 것, 마지막 시각·호스트 이름·리스너는 가장 늦은 것. */
    private static final class Merged {
        private final String sourceIp;
        private long events;
        private Instant firstSeen = Instant.MAX;
        private Instant lastSeen = Instant.MIN;
        private Optional<String> hostname = Optional.empty();
        private Optional<String> listenerId = Optional.empty();

        Merged(String sourceIp) {
            this.sourceIp = sourceIp;
        }

        void add(IngestTables.UnregisteredRow row) {
            events = Math.addExact(events, row.events());
            if (row.firstSeen().isBefore(firstSeen)) {
                firstSeen = row.firstSeen();
            }
            if (row.lastSeen().isAfter(lastSeen)) {
                lastSeen = row.lastSeen();
                hostname = row.hostname();
                listenerId = row.listenerId();
            }
        }

        Json toJson() {
            return JsonObject.builder()
                    .put("source_ip", sourceIp)
                    .put("hostname", ConfigJson.text(hostname))
                    .put("header_device_id", Json.ofNull())
                    .put("listener_id", ConfigJson.text(listenerId))
                    .put("event_count", events)
                    .put("first_seen", firstSeen.toString())
                    .put("last_seen", lastSeen.toString())
                    .put("guessed_device_type_code", Json.ofNull())
                    .build();
        }
    }

    // --- 장비별 수신 상태 (IC-R10, IC-D8) ----------------------------------------------------------------

    private ApiResponse status(ApiRequest request, Caller caller) {
        List<String> problems = new ArrayList<>();
        int limit = Parameters.limit(request, problems);
        Optional<String> state = Parameters.text(request, "state", 1, 16, problems);
        Optional<Integer> offset = Parameters.offsetCursor(request, problems);
        // H37: 장비 유형 보기의 자리가 보기의 유형만 묻는다(spec/content/README.md §4.2 7번). 없으면 모든 유형.
        Set<Long> types = Parameters.integers(request, "device_type_code", 1, 4_294_967_295L, MAX_STATUS_TYPES,
                problems);
        if (state.filter(value -> !STATES.contains(value)).isPresent()) {
            problems.add("state");
        }
        if (!problems.isEmpty()) {
            return Parameters.badRequest(problems, caller.requestId());
        }
        Instant now = clock.instant();
        // 일 요약 조회(history)가 고른 유형의 장비만 묻도록 먼저 거른다.
        List<Device> devices = config.registry().liveDevices(caller.tenantId()).stream()
                .filter(device -> types.isEmpty() || types.contains(device.deviceTypeCode())).toList();
        List<IngestTables.Tables> fresh = tables.latest().stream().filter(t -> t.fresh(now))
                .filter(t -> t.devices().isPresent()).toList();
        Map<Long, Receipt> receipts = receipts(fresh);
        Optional<Map<Long, LocalDate>> dates = history.flatMap(h -> h.lastDates(caller.tenantId(),
                devices.stream().map(Device::id).collect(Collectors.toSet())));
        List<JsonObject> rows = new ArrayList<>();
        for (Device device : devices) {
            Receipt receipt = receipts.get(device.id());
            Optional<LocalDate> day = dates.map(map -> map.get(device.id()));
            Duration deviceStaleAfter = DeviceStaleThreshold.resolve(threshold, caller.tenantId(), device.id(), staleAfter, now);
            String deviceState = state(fresh.isEmpty(), receipt == null ? Optional.<Instant>empty() : receipt.lastReceivedAt, day,
                    deviceStaleAfter, now);
            if (state.isPresent() && !state.get().equals(deviceState)) {
                continue;
            }
            rows.add(JsonObject.builder()
                    .put("device_id", device.id())
                    .put("name", device.name())
                    .put("device_type_code", device.deviceTypeCode())
                    .put("state", deviceState)
                    .put("eps", receipt == null || receipt.eps.isEmpty() ? Json.ofNull() : Json.of(receipt.eps.get()))
                    .put("last_received_at", receipt == null ? Json.ofNull() : ConfigJson.time(receipt.lastReceivedAt))
                    .put("last_received_date", day.map(d -> Json.of(d.toString())).orElse(Json.ofNull()))
                    .put("stale_after_seconds", Math.max(1, deviceStaleAfter.toSeconds()))
                    .build());
            // S33: 장비별 파싱 실패·부분 — 옛 ingest는 내지 않는다. 모르면 생략한다(0이 아니다, spec).
            if (receipt != null && (receipt.parseFailed.isPresent() || receipt.parsePartial.isPresent())) {
                JsonObject row = rows.remove(rows.size() - 1);
                Map<String, Json> members = new LinkedHashMap<>(row.members());
                receipt.parseFailed.ifPresent(v -> members.put("parse_failed_total", Json.of(v)));
                receipt.parsePartial.ifPresent(v -> members.put("parse_partial_total", Json.of(v)));
                rows.add(new JsonObject(members));
            }
        }
        int from = Math.min(offset.orElse(0), rows.size());
        int to = Math.min(from + limit, rows.size());
        Optional<String> next = to < rows.size() ? Optional.of(Parameters.encodeOffset(to)) : Optional.empty();
        return OpsProblems.json(200, JsonObject.builder()
                .put("collected_at", now.toString())
                .put("stale_after_seconds", Math.max(1, staleAfter.toSeconds()))
                .put("history_available", dates.isPresent())
                .put("devices", new JsonArray(new ArrayList<>(rows.subList(from, to))))
                .put("page", Parameters.page(next))
                .build().toJson(), caller.requestId());
    }

    /** {@code GET /api/v1/devices/outages}: 끊김 기록(OutageRecorder)의 기간 합계. 요약은 limit과 무관하게 모든 장비를 센다. */
    private ApiResponse outages(ApiRequest request, Caller caller) {
        List<String> problems = new ArrayList<>();
        Optional<Instant> from = Parameters.requiredTime(request, "from", problems);
        Optional<Instant> to = Parameters.requiredTime(request, "to", problems);
        int limit = Parameters.limit(request, problems);
        Set<Long> types = Parameters.integers(request, "device_type_code", 1, 4_294_967_295L, MAX_STATUS_TYPES,
                problems);
        if (from.isPresent() && to.isPresent() && from.get().isAfter(to.get())) {
            problems.add("from");
        }
        if (!problems.isEmpty()) {
            return Parameters.badRequest(problems, caller.requestId());
        }
        DeviceOutages.Totals totals = config.registry().outages().totals(caller.tenantId(), from.get(), to.get(), types,
                clock.instant());
        List<Json> rows = new ArrayList<>();
        for (DeviceOutages.DeviceTotal device : totals.devices().subList(0, Math.min(limit, totals.devices().size()))) {
            rows.add(JsonObject.builder()
                    .put("device_id", device.deviceId())
                    .put("name", device.name())
                    .put("device_type_code", device.deviceTypeCode())
                    .put("outage_seconds", device.outageSeconds())
                    .put("outages", device.outages())
                    .put("open", device.open())
                    .build());
        }
        return OpsProblems.json(200, JsonObject.builder()
                .put("from", from.get().toString())
                .put("to", to.get().toString())
                .put("stale_after_seconds", Math.max(1, staleAfter.toSeconds()))
                .put("recorded_since", ConfigJson.time(totals.recordedSince()))
                .put("summary", JsonObject.builder().put("devices", totals.deviceCount())
                        .put("total_seconds", totals.totalSeconds()).build())
                .put("devices", new JsonArray(rows))
                .put("has_more", totals.devices().size() > limit)
                .build().toJson(), caller.requestId());
    }

    /**
     * spec "state 판단": 메모리의 마지막 수신이 그 장비의 끊김 기준 안이면 receiving, 오래됐거나 메모리에 없고 일 요약에 날짜가 있으면
     * stale, 둘 다 없으면 never. ingest 지표를 못 받는 동안은 unknown — "끊김"으로 그리지 않는다.
     * 장비의 {@code enabled: false}는 판단을 바꾸지 않는다(lead 결정 2026-12-07: 화면의 끊김 알림에서만 뺀다).
     */
    static String state(boolean noMetrics, Optional<Instant> last, Optional<LocalDate> day, Duration staleAfter,
            Instant now) {
        if (noMetrics) {
            return "unknown";
        }
        if (last.filter(at -> Duration.between(at, now).compareTo(staleAfter) <= 0).isPresent()) {
            return "receiving";
        }
        return last.isPresent() || day.isPresent() ? "stale" : "never";
    }

    /** spec: ingest 여럿은 EPS를 더하고 시각은 가장 늦은 것. */
    private static Map<Long, Receipt> receipts(List<IngestTables.Tables> fresh) {
        Map<Long, Receipt> out = new LinkedHashMap<>();
        for (IngestTables.Tables table : fresh) {
            for (IngestTables.DeviceReceipt row : table.devices().orElseThrow()) {
                Receipt receipt = out.computeIfAbsent(row.deviceId(), ignored -> new Receipt());
                if (row.eps().isPresent()) {
                    receipt.eps = Optional.of(receipt.eps.orElse(0.0) + row.eps().get());
                }
                // ingest 여럿의 누적 수는 더한다(같은 장비의 줄을 둘이 받으면 각자 센다).
                row.parseFailed().ifPresent(v -> receipt.parseFailed = Optional.of(receipt.parseFailed.orElse(0L) + v));
                row.parsePartial().ifPresent(v -> receipt.parsePartial = Optional.of(receipt.parsePartial.orElse(0L) + v));
                if (row.lastReceivedAt().isPresent() && (receipt.lastReceivedAt.isEmpty()
                        || row.lastReceivedAt().get().isAfter(receipt.lastReceivedAt.get()))) {
                    receipt.lastReceivedAt = row.lastReceivedAt();
                }
            }
        }
        return out;
    }

    /** 합치는 중에만 쓰는 가변 값(요청 하나 안에서만 산다). */
    private static final class Receipt {
        private Optional<Double> eps = Optional.empty();
        private Optional<Instant> lastReceivedAt = Optional.empty();
        private Optional<Long> parseFailed = Optional.empty();
        private Optional<Long> parsePartial = Optional.empty();
    }

    // --- 본문 ---------------------------------------------------------------------------------------------

    /** 본문 → {@link DeviceSpec}. spec DeviceSpec은 닫힌 객체다(모르는 칸 400). */
    private static Parsed spec(ApiRequest request, String requestId) {
        BodyReader.Parsed parsed = BodyReader.parse(request.body(), false, requestId);
        if (parsed.rejected().isPresent()) {
            return new Parsed(Optional.empty(), parsed.rejected());
        }
        BodyReader body = parsed.reader().orElseThrow().closed(SPEC_FIELDS);
        Optional<String> name = body.text("name", 1, 64, Optional.empty(), true);
        Optional<Long> type = body.integer("device_type_code", 1, 4_294_967_295L, true);
        Optional<Long> site = body.integer("site_id", 0, 4_294_967_295L, false);
        Optional<String> mode = body.oneOf("ident_mode", IDENT_MODES, false);
        BodyReader match = body.child("match").closed(MATCH_FIELDS);
        List<String> sourceIps = match.strings("source_ips", MatchKeys.MAX_KEYS, 39);
        List<String> hostnames = match.strings("hostnames", MatchKeys.MAX_KEYS, 255);
        List<String> headerIds = match.strings("header_ids", MatchKeys.MAX_KEYS, 128);
        List<String> allowed = match.strings("allowed_sources", MatchKeys.MAX_KEYS, 43);
        Optional<String> logType = body.text("log_type_id", 1, 64, Optional.of(LOG_TYPE), false);
        LogTypeRequest logTypes = logTypes(body, logType);
        Optional<String> timezone = body.text("timezone", 1, 64, Optional.of(TIMEZONE), false);
        Optional<Boolean> enabled = body.bool("enabled");
        Optional<ApiResponse> rejected = body.rejection(requestId);
        if (rejected.isPresent()) {
            return new Parsed(Optional.empty(), rejected);
        }
        return new Parsed(Optional.of(new DeviceSpec(name.orElseThrow(), type.orElseThrow(), site.orElse(0L),
                mode.flatMap(IdentMode::of).orElse(IdentMode.IP), new MatchKeys(sourceIps, hostnames, headerIds,
                        allowed), logTypes, timezone, enabled.orElse(true))), Optional.empty());
    }

    /**
     * 로그 유형 칸(S33): 새 칸이 있으면 그것, 옛 칸 {@code log_type_id}를 보냈으면(null 포함) 이관 규칙, 아무것도 없으면 "그대로".
     * 둘을 함께 보낸 요청은 도메인이 400으로 막는다(spec 이관 규칙 "함께 오면 400"). {@code log_type_ids: null}은 빈 목록이다.
     * 개수 상한(8)은 도메인이 422로 낸다 — 여기서는 터무니없는 크기만 400으로 막는다.
     */
    private static LogTypeRequest logTypes(BodyReader body, Optional<String> legacy) {
        boolean listSent = body.present("log_type_ids") || body.present("use_device_type_log_types");
        if (!listSent) {
            return body.present("log_type_id") ? LogTypeRequest.legacy(legacy) : LogTypeRequest.keep();
        }
        Optional<java.util.List<String>> ids = body.present("log_type_ids")
                ? Optional.of(body.strings("log_type_ids", MAX_LOG_TYPE_IDS, 64)) : Optional.empty();
        LogTypeRequest list = LogTypeRequest.list(body.bool("use_device_type_log_types"), ids);
        return body.present("log_type_id") ? new LogTypeRequest(true, legacy, list.useDeviceTypeLogTypes(),
                list.logTypeIds()) : list;
    }

    /** 본문 모양 검사의 목록 크기 상한. 상한(IC-N17 8개)을 넘는 것은 422로 알리려고 여기서는 넉넉히 둔다. */
    private static final int MAX_LOG_TYPE_IDS = 64;

    private record Parsed(Optional<DeviceSpec> spec, Optional<ApiResponse> rejected) {
    }

    private static Optional<Long> deviceId(String text) {
        if (text.isEmpty() || text.length() > 16 || !text.chars().allMatch(Character::isDigit)) {
            return Optional.empty();
        }
        long id = Long.parseLong(text);
        return id >= 1 && id <= MAX_DEVICE_ID ? Optional.of(id) : Optional.empty();
    }

    private static ApiResponse notFound(Caller caller) {
        return OpsProblems.problem(OpsProblems.NOT_FOUND, "그런 장비가 없다", caller.requestId());
    }
}
