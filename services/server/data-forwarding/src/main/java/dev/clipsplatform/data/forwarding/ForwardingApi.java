package dev.clipsplatform.data.forwarding;

// 공개 경로 (forwarding.yaml forwarding 태그, forwarding.md §4.13):
//   GET/POST /api/v1/forwarding/rules · GET/PUT/DELETE /rules/{ruleId} · POST /rules/{ruleId}/enable|disable
//   POST /api/v1/forwarding/preview|test (server → forwarder 중계, FW-D12) · GET /api/v1/forwarding/status
// HTTP 프레임워크를 모른다 — 바인딩·인증·권한 판정(x-permission → view/change, platform-authz)은 bootstrap이 먼저 한다.
// 테넌트는 요청한 사람(Actor)에서만 온다(ADR-0002).

import dev.clipsplatform.data.ingestconfig.RevisionSignal;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNull;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.json.JsonString;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 공개 API. 스레드 안전하다(테스트 전송 횟수 기록만 이 객체로 동기화한다). */
public final class ForwardingApi {

    /** 이 API가 맡는 경로의 앞부분. */
    public static final String PREFIX = "/api/v1/forwarding/";

    /** forwarding.yaml createForwardRule: 본문 상한 1 MiB(CA·인증서 PEM 포함). */
    static final int MAX_BODY_CHARS = 1024 * 1024;

    /** forwarding.md §4.10: 테스트 전송은 사용자 × 대상(호스트:포트)마다 5초에 1번. */
    static final Duration TEST_INTERVAL = Duration.ofSeconds(5);

    /** 테스트 전송 기록 수 상한. 넘으면 지난 기록을 치운다(5초가 지난 기록은 뜻이 없다). */
    static final int MAX_TEST_KEYS = 1024;

    /** forwarding.yaml runForwardPreview: 응답 상한 5초(+ 연결 여유). */
    static final Duration PREVIEW_TIMEOUT = Duration.ofSeconds(6);

    /** runForwardTest: 전체 응답 상한 15초(+ 여유). */
    static final Duration TEST_TIMEOUT = Duration.ofSeconds(16);

    /** 미리 보기 응답 상한: 샘플 3건 × 8,192자 + 칸. */
    static final int MAX_RELAY_BYTES = 256 * 1024;

    private static final Pattern RULE = Pattern.compile("^/api/v1/forwarding/rules/([0-9]{1,18})(/enable|/disable)?$");
    private static final Pattern REQUEST_ID = Pattern.compile("^[A-Za-z0-9._-]{1,128}$");

    private static final System.Logger LOG = System.getLogger(ForwardingApi.class.getName());

    private final ForwardRules rules;
    private final ForwardSnapshots snapshots;
    private final RevisionSignal signal;
    private final ApplyState applyState;
    private final ForwarderMonitor monitor;
    private final Optional<ForwarderClient> forwarder;
    private final ForwardingAudit audit;
    private final Clock clock;
    private final Map<String, Instant> lastTests = new LinkedHashMap<>();
    private final SecureRandom random = new SecureRandom();

    ForwardingApi(ForwardRules rules, ForwardSnapshots snapshots, RevisionSignal signal, ApplyState applyState,
            ForwarderMonitor monitor, Optional<ForwarderClient> forwarder, ForwardingAudit audit, Clock clock) {
        this.rules = rules;
        this.snapshots = snapshots;
        this.signal = signal;
        this.applyState = applyState;
        this.monitor = monitor;
        this.forwarder = forwarder;
        this.audit = audit;
        this.clock = clock;
    }

    /** 이 API의 경로인가. */
    public static boolean handles(String path) {
        return path.startsWith(PREFIX) || "/api/v1/forwarding".equals(path);
    }

    /**
     * 요청 하나.
     *
     * @param requestId 받은 {@code X-Request-Id}
     * @param body 본문(UTF-8 글자)
     * @param actor 요청한 사람(인증된 주체)
     */
    public Response handle(String method, String path, Optional<String> requestId, String body, Actor actor) {
        String id = requestId.filter(value -> REQUEST_ID.matcher(value).matches()).orElseGet(this::newRequestId);
        try {
            return route(method, path, id, body, actor);
        } catch (ForwardRejection e) {
            return Response.of(e, id);
        } catch (ForwardingStorageException e) {
            // 어느 일(e.getMessage — 코드가 정한 이름)과 SQLState만 남긴다. DB 오류 문장은 값(규칙 이름 등)을 담을 수 있어 찍지 않는다.
            // SQLState가 있어야 잠금 충돌(40P01·55P03)·연결 상한(53300)·스키마 없음(42P01)을 가를 수 있다(H33 CI 간헐 503).
            LOG.log(System.Logger.Level.WARNING, "전송 규칙 저장소를 쓰지 못했다: request_id={0}, 일={1}, 원인={2}, SQLState={3}",
                    id, e.getMessage(), e.getCause() == null ? "-" : e.getCause().getClass().getName(),
                    e.getCause() instanceof java.sql.SQLException sql && sql.getSQLState() != null ? sql.getSQLState()
                            : "-");
            return Response.problem(503, "common.service-unavailable", "하위 구성요소를 쓸 수 없다",
                    "전송 규칙 저장소(PostgreSQL)를 쓸 수 없다", id);
        }
    }

    private Response route(String method, String path, String id, String body, Actor actor) throws ForwardRejection {
        switch (path) {
            case "/api/v1/forwarding/rules" -> {
                return switch (method) {
                    case "GET" -> Response.json(200, id, list(actor).toJson());
                    case "POST" -> Response.json(201, id,
                            rules.create(actor, parse(body), Optional.of(id)).response().toJson());
                    default -> methodNotAllowed(id);
                };
            }
            case "/api/v1/forwarding/preview" -> {
                return "POST".equals(method) ? relay(actor, parse(body), false, id) : methodNotAllowed(id);
            }
            case "/api/v1/forwarding/test" -> {
                return "POST".equals(method) ? relay(actor, parse(body), true, id) : methodNotAllowed(id);
            }
            case "/api/v1/forwarding/status" -> {
                return "GET".equals(method) ? Response.json(200, id, status(actor).toJson()) : methodNotAllowed(id);
            }
            default -> {
                return rule(method, path, id, body, actor);
            }
        }
    }

    private Response rule(String method, String path, String id, String body, Actor actor) throws ForwardRejection {
        Matcher matcher = RULE.matcher(path);
        if (!matcher.matches()) {
            return Response.problem(404, "common.not-found", "리소스가 없다", "그런 경로가 없다", id);
        }
        long ruleId = Long.parseLong(matcher.group(1));
        if (ruleId < 1) {
            throw ForwardRejection.notFound();
        }
        String action = matcher.group(2);
        if (action != null) {
            if (!"POST".equals(method)) {
                return methodNotAllowed(id);
            }
            return Response.json(200, id, rules.setEnabled(actor, ruleId, "/enable".equals(action), Optional.of(id))
                    .response().toJson());
        }
        return switch (method) {
            case "GET" -> Response.json(200, id, rules.get(actor.tenantId(), ruleId)
                    .orElseThrow(ForwardRejection::notFound).response().toJson());
            case "PUT" -> Response.json(200, id, rules.update(actor, ruleId, parse(body), Optional.of(id))
                    .response().toJson());
            case "DELETE" -> {
                rules.delete(actor, ruleId, Optional.of(id));
                yield Response.empty(204, id);
            }
            default -> methodNotAllowed(id);
        };
    }

    private JsonObject list(Actor actor) {
        List<Json> items = new ArrayList<>();
        for (ForwardRules.Stored rule : rules.list(actor.tenantId())) {
            items.add(rule.response());
        }
        return JsonObject.builder().put("rules", JsonArray.of(items)).put("max_enabled_rules", rules.maxEnabled())
                .build();
    }

    // ---------------------------------------------------------------- 미리 보기·테스트 (FW-D12)

    /**
     * 초안을 검증하고(만들기와 같은 거절) forwarder 내부 경로를 부른다. 형식 코드는 forwarder에 한 벌만 있다.
     */
    private Response relay(Actor actor, Json body, boolean test, String id) throws ForwardRejection {
        if (!actor.canChange()) {
            throw ForwardRejection.forbidden();
        }
        if (!(body instanceof JsonObject request)) {
            throw ForwardRejection.badRequest("/", "객체다");
        }
        for (String name : request.names()) {
            if (!"rule".equals(name) && !"rule_id".equals(name)) {
                throw ForwardRejection.badRequest("/", "모르는 칸이 있다");
            }
        }
        Json ruleBody = request.find("rule").orElseThrow(() -> ForwardRejection.badRequest("/rule", "rule이 없다"));
        Optional<ForwardRules.Stored> saved = Optional.empty();
        if (request.find("rule_id").isPresent()) {
            long ruleId = request.find("rule_id").filter(JsonNumber.class::isInstance).map(JsonNumber.class::cast)
                    .filter(JsonNumber::integral).map(JsonNumber::longValue).filter(value -> value >= 1)
                    .orElseThrow(() -> ForwardRejection.badRequest("/rule_id", "1 이상의 정수다"));
            saved = Optional.of(rules.get(actor.tenantId(), ruleId).orElseThrow(ForwardRejection::notFound));
        }
        Optional<String> storedKey = saved.flatMap(rules::key);
        RuleSpec spec = prefixed(() -> rules.draft(ruleBody, storedKey));
        Optional<String> key = spec.clientKeyPem().or(() -> storedKey);
        if (test && !allowTest(actor, RuleSpec.hostPort(spec.stored()))) {
            return Response.problem(429, "common.rate-limited", "요청이 너무 잦다",
                    "같은 대상에 테스트 전송은 " + TEST_INTERVAL.toSeconds() + "초에 한 번이다", id, List.of(),
                    Map.of("Retry-After", Long.toString(TEST_INTERVAL.toSeconds())));
        }
        JsonObject command = JsonObject.builder().put("tenant_id", actor.tenantId())
                .put("rule", RuleSpec.snapshotRule(saved.map(ForwardRules.Stored::ruleId), actor.tenantId(),
                        spec.name(), spec.enabled(), spec.stored(), key))
                .build();
        if (forwarder.isEmpty()) {
            return unavailable(id);
        }
        if (test && !auditAttempt(actor, saved, spec, id)) {
            // 보내기 전에 대상을 남긴다(forwarding.yaml testForwardRule). 남기지 못하면 보내지 않는다.
            return Response.problem(503, "common.service-unavailable", "하위 구성요소를 쓸 수 없다",
                    "감사 기록을 남길 수 없어 테스트 전송을 하지 않았다", id);
        }
        Optional<ForwarderClient.Reply> reply = forwarder.get().post(
                test ? ForwarderClient.TEST_PATH : ForwarderClient.PREVIEW_PATH, command.toJson(), Optional.of(id),
                test ? TEST_TIMEOUT : PREVIEW_TIMEOUT, MAX_RELAY_BYTES);
        if (reply.isEmpty() || reply.get().tooLarge() || reply.get().status() >= 500) {
            return unavailable(id);
        }
        Optional<JsonObject> result = object(reply.get().body());
        int status = reply.get().status();
        if (status != 200) {
            // forwarder의 거절(400·409·422)을 그대로 돌려준다 — 이유 문장은 forwarder가 고정 문장으로 만든다.
            return result.isPresent() && List.of(400, 409, 422).contains(status)
                    ? new Response(status, Response.PROBLEM_JSON, Map.of("X-Request-Id", id), result.get().toJson())
                    : unavailable(id);
        }
        if (result.isEmpty()) {
            return unavailable(id);
        }
        if (test) {
            auditTest(actor, saved, spec, result.get(), id);
        }
        return Response.json(200, id, result.get().toJson());
    }

    /** 초안 검증의 거절 위치를 요청 본문 기준({@code /rule/...})으로 옮긴다. */
    private static RuleSpec prefixed(DraftCheck check) throws ForwardRejection {
        try {
            return check.run();
        } catch (ForwardRejection e) {
            List<ForwardRejection.Item> items = e.items().stream()
                    .map(item -> new ForwardRejection.Item("/rule" + item.pointer(), item.reason())).toList();
            throw new ForwardRejection(e.status(), e.type(), e.title(), e.getMessage(), items);
        }
    }

    @FunctionalInterface
    private interface DraftCheck {
        RuleSpec run() throws ForwardRejection;
    }

    private synchronized boolean allowTest(Actor actor, String hostPort) {
        Instant now = clock.instant();
        String key = actor.tenantId() + "|" + actor.id() + "|" + hostPort;
        Instant last = lastTests.get(key);
        if (last != null && Duration.between(last, now).compareTo(TEST_INTERVAL) < 0) {
            return false;
        }
        if (lastTests.size() >= MAX_TEST_KEYS) {
            lastTests.values().removeIf(at -> Duration.between(at, now).compareTo(TEST_INTERVAL) >= 0);
        }
        if (lastTests.size() < MAX_TEST_KEYS) {
            lastTests.put(key, now);
        }
        return true;
    }

    /**
     * 테스트 전송 시도 감사: 보내기 전에 어디로 보내나(키·대상 응답 없음). 결과를 기다리지 않는다 — 시간 초과·연결 끊김으로 끝나도 기록이 남게.
     *
     * @return 남겼다. 거짓이면 보내지 않는다
     */
    private boolean auditAttempt(Actor actor, Optional<ForwardRules.Stored> saved, RuleSpec spec, String id) {
        JsonObject summary = JsonObject.builder().put("destination", RuleSpec.destination(spec.stored()))
                .put("result", "attempt").build();
        try {
            audit.record(actor, Optional.of(id), new ForwardingAudit.Entry(ForwardingAudit.RULE_TEST,
                    saved.map(rule -> Long.toString(rule.ruleId())).orElse("draft"), spec.name(), Optional.empty(),
                    Optional.of(summary.toJson()), spec.clientKeyPem().isPresent()
                            || saved.flatMap(ForwardRules.Stored::keyCipher).isPresent()));
            return true;
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "테스트 전송 시도 감사를 남기지 못해 보내지 않는다: request_id={0}, 원인={1}", id,
                    e.getClass().getName());
            return false;
        }
    }

    /** 테스트 전송 결과 감사: 어디로 보냈나와 결과 분류(키·대상 응답 없음 — forwarding.md §4.11). */
    private void auditTest(Actor actor, Optional<ForwardRules.Stored> saved, RuleSpec spec, JsonObject result,
            String id) {
        JsonObject summary = JsonObject.builder().put("destination", RuleSpec.destination(spec.stored()))
                .put("result", result.find("result").orElse(JsonNull.INSTANCE))
                .put("category", result.find("category").orElse(JsonNull.INSTANCE))
                .put("messages_sent", result.find("messages_sent").orElse(JsonNull.INSTANCE)).build();
        try {
            audit.record(actor, Optional.of(id), new ForwardingAudit.Entry(ForwardingAudit.RULE_TEST,
                    saved.map(rule -> Long.toString(rule.ruleId())).orElse("draft"), spec.name(), Optional.empty(),
                    Optional.of(summary.toJson()), spec.clientKeyPem().isPresent()
                            || saved.flatMap(ForwardRules.Stored::keyCipher).isPresent()));
        } catch (RuntimeException e) {
            // 감사 저장 실패가 이미 끝난 테스트 결과를 가리지 않게 한다. 감사 모듈이 자기 실패를 지표로 낸다.
            LOG.log(System.Logger.Level.WARNING, "테스트 전송 감사를 남기지 못했다: request_id={0}, 원인={1}", id,
                    e.getClass().getName());
        }
    }

    // ---------------------------------------------------------------- 상태 (FW-R11)

    private JsonObject status(Actor actor) {
        long serverRevision = signal.current() >= 0 ? signal.current() : snapshots.storedRevision();
        ForwarderMonitor.Observation observation = monitor.latest();
        Optional<Map.Entry<ApplyState.Key, Long>> fromMetrics = observation.appliedRevision().map(revision ->
                Map.entry(new ApplyState.Key(ForwarderMonitor.PROCESS, observation.instance()), revision));
        List<Json> forwarders = new ArrayList<>();
        for (ApplyState.View view : applyState.status(serverRevision, fromMetrics)) {
            forwarders.add(JsonObject.builder()
                    .put("process", view.key().process())
                    .putIfPresent("instance", view.key().instance().map(JsonString::new))
                    .put("state", view.state())
                    .put("applied_revision", view.appliedRevision().<Json>map(JsonNumber::of).orElse(JsonNull.INSTANCE))
                    .put("last_error", view.lastError().<Json>map(JsonString::new).orElse(JsonNull.INSTANCE))
                    .put("last_report_at", time(view.lastReportAt()))
                    .put("last_poll_at", time(view.lastPollAt()))
                    .build());
        }
        Map<Long, String> applyErrors = applyState.ruleErrors();
        List<Json> items = new ArrayList<>();
        for (ForwardRules.Stored rule : rules.list(actor.tenantId())) {
            Optional<JsonObject> metrics = observation.ok() ? Optional.ofNullable(observation.rules().get(rule.ruleId()))
                    : Optional.empty();
            items.add(JsonObject.builder()
                    .put("rule_id", rule.ruleId())
                    .put("enabled", rule.enabled())
                    .put("apply_error", Optional.ofNullable(applyErrors.get(rule.ruleId())).<Json>map(JsonString::new)
                            .orElse(JsonNull.INSTANCE))
                    // forwarder가 답했지만 이 규칙의 행이 없으면(아직 적용 전·적용 실패) ok + metrics null이다 — 이유는 apply_error.
                    .put("collect_status", observation.status())
                    .put("metrics", metrics.<Json>map(value -> value).orElse(JsonNull.INSTANCE))
                    .build());
        }
        // 남은 소비자는 지운 규칙이라 테넌트를 알 수 없다 — 시스템 테넌트(온프레미스 0)에만 보인다(다른 테넌트의 번호를 흘리지 않게).
        List<Json> orphans = actor.tenantId() == 0
                ? applyState.orphans().stream().<Json>map(JsonString::new).toList() : List.of();
        return JsonObject.builder().put("server_revision", serverRevision).put("forwarders", JsonArray.of(forwarders))
                .put("rules", JsonArray.of(items)).put("orphan_consumers", JsonArray.of(orphans)).build();
    }

    private static Json time(Optional<Instant> at) {
        return at.<Json>map(value -> new JsonString(value.toString())).orElse(JsonNull.INSTANCE);
    }

    // ---------------------------------------------------------------- 공통

    private static Json parse(String body) throws ForwardRejection {
        if (body.length() > MAX_BODY_CHARS) {
            throw new ForwardRejection(413, "common.payload-too-large", "요청 본문이 너무 크다",
                    "전송 규칙 본문 상한은 1 MiB다", List.of());
        }
        try {
            return Json.parse(body);
        } catch (JsonParseException e) {
            throw ForwardRejection.badRequest("/", "본문이 JSON이 아니다");
        }
    }

    private static Optional<JsonObject> object(String body) {
        try {
            return Json.parse(body) instanceof JsonObject object ? Optional.of(object) : Optional.empty();
        } catch (JsonParseException e) {
            return Optional.empty();
        }
    }

    private static Response unavailable(String id) {
        return Response.problem(503, "data.forwarding.forwarder-unavailable", "forwarder를 쓸 수 없다",
                "forwarder가 꺼져 있거나 답하지 않는다 — 이 동안은 전송도 되지 않는다", id);
    }

    /** 경로는 있는데 메서드가 없다. common.yaml 등록부에 405가 없어 404로 답한다(다른 API와 같다). */
    private static Response methodNotAllowed(String id) {
        return Response.problem(404, "common.not-found", "리소스가 없다", "이 경로는 그 메서드를 받지 않는다", id);
    }

    private String newRequestId() {
        byte[] bytes = new byte[16];
        random.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }
}
