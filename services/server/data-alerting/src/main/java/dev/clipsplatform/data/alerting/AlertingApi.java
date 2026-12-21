package dev.clipsplatform.data.alerting;

// 알람 공개 API (spec/openapi/alerting.yaml: /api/v1/alerts, /api/v1/alert-rules, /api/v1/notification-channels)와
// 내부 경로 POST /internal/alerting/firings·GET /internal/alerting/rules/snapshot(long-poll, 작업 R1). HTTP 프레임워크를 모른다 — 바인딩(bootstrap)이 요청을 값으로 넘기고 응답 값을
// 그대로 쓴다(수신 설정의 InternalConfigApi와 같은 방식).
//
// 권한: 세밀한 권한(x-permission)은 2단계다(사용자 결정 2026-12-21). 지금은 바꾸는 요청에 "읽기 관리자가 아닌가"만 본다
// (각 서비스의 requireChange). 오류 본문은 RFC 9457(common.yaml Problem)이고 detail에 입력 값을 되돌리지 않는다.

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/** 알람 API. 스레드 안전하다. */
public final class AlertingApi {

    static final String ALERTS = "/api/v1/alerts";
    static final String RULES = "/api/v1/alert-rules";
    static final String CHANNELS = "/api/v1/notification-channels";
    static final String FIRINGS = "/internal/alerting/firings";
    static final String RULE_SNAPSHOT = "/internal/alerting/rules/snapshot";

    /** alerting.yaml getRealtimeRuleSnapshot wait.maximum. */
    static final int MAX_WAIT_SECONDS = 60;

    /** 시험 발송 간격(alerting.yaml testNotificationChannel "채널당 5초에 한 번"). */
    static final long TEST_INTERVAL_NANOS = 5_000_000_000L;

    private static final Pattern REQUEST_ID = Pattern.compile("^[A-Za-z0-9._-]{1,128}$");
    private static final Pattern CHANNEL_ID = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,63}$");
    /** alerting.yaml getRealtimeRuleSnapshot instance: 1~64자. 로그에 다시 쓰일 수 있어 공백·제어 문자 없는 ASCII로 좁힌다. */
    private static final Pattern INSTANCE = Pattern.compile("^[!-~]{1,64}$");
    private static final System.Logger LOG = System.getLogger(AlertingApi.class.getName());

    /** 응답 하나. */
    public record Response(int status, String contentType, Map<String, String> headers, String body) {

        public Response {
            headers = Map.copyOf(headers);
        }
    }

    private final Alerting alerting;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Long> lastTests = new ConcurrentHashMap<>();

    AlertingApi(Alerting alerting) {
        this.alerting = alerting;
    }

    /** 이 API의 공개 경로인가. */
    public static boolean handles(String path) {
        return under(path, ALERTS) || under(path, RULES) || under(path, CHANNELS);
    }

    /** 이 API의 내부 경로인가(내부 포트에서만 연다 — ADR-0008). */
    public static boolean handlesInternal(String path) {
        return FIRINGS.equals(path) || RULE_SNAPSHOT.equals(path);
    }

    private static boolean under(String path, String prefix) {
        return path.equals(prefix) || path.startsWith(prefix + "/");
    }

    /**
     * 공개 경로 요청 하나.
     *
     * @param query 질의 파라미터(같은 이름 여러 번)
     * @param requestId 요청의 X-Request-Id
     * @param operator 요청한 사람(인증 전에는 개발용 사용자)
     */
    public Response handle(String method, String path, Map<String, List<String>> query, Optional<String> requestId,
            String body, Operator operator) {
        String id = requestId.filter(value -> REQUEST_ID.matcher(value).matches()).orElseGet(this::newRequestId);
        Optional<String> traced = Optional.of(id);
        try {
            if (under(path, ALERTS)) {
                return alerts(method, path, query, body, operator, id);
            }
            if (under(path, RULES)) {
                return rules(method, path, body, operator, traced, id);
            }
            if (under(path, CHANNELS)) {
                return channels(method, path, body, operator, traced, id);
            }
            return problem(Rejection.notFound("그런 엔드포인트가 없다"), id);
        } catch (Rejection e) {
            return problem(e, id);
        } catch (AlertingStorageException e) {
            LOG.log(System.Logger.Level.WARNING, "알람 저장소 실패: request_id={0}, 원인={1}", id,
                    e.getCause() == null ? "-" : e.getCause().getClass().getName());
            return problem(new Rejection(503, "common.service-unavailable", "하위 구성요소를 쓸 수 없다",
                    "알람 저장소(PostgreSQL)를 쓸 수 없다", List.of()), id);
        }
    }

    /**
     * 내부 경로 요청 하나({@code POST /internal/alerting/firings}).
     */
    public Response handleInternal(String method, String path, Optional<String> requestId, String body) {
        return handleInternal(method, path, Map.of(), requestId, body);
    }

    /**
     * 내부 경로 요청 하나. {@code GET /internal/alerting/rules/snapshot}은 부르는 스레드를 최대 {@code wait}초 붙잡는다
     * (가상 스레드를 전제한다 — 수신 설정 스냅샷과 같다).
     *
     * @param query 질의 인자(같은 이름이 여럿이면 첫 값)
     */
    public Response handleInternal(String method, String path, Map<String, String> query, Optional<String> requestId,
            String body) {
        String id = requestId.filter(value -> REQUEST_ID.matcher(value).matches()).orElseGet(this::newRequestId);
        if (RULE_SNAPSHOT.equals(path) && "GET".equals(method)) {
            return ruleSnapshot(query, id);
        }
        if (!FIRINGS.equals(path) || !"POST".equals(method)) {
            return problem(Rejection.notFound("그런 내부 경로가 없다"), id);
        }
        long received = System.nanoTime();
        try {
            List<Firing> firings = Firing.parseBatch(body);
            List<FiringIntake.Outcome> outcomes = alerting.accept(firings, received);
            List<Json> results = new ArrayList<>(outcomes.size());
            for (FiringIntake.Outcome outcome : outcomes) {
                results.add(outcome.toJson());
            }
            return json(200, JsonObject.builder().put("results", JsonArray.of(results)).build(), id);
        } catch (Rejection e) {
            return problem(e, id);
        } catch (AlertingStorageException e) {
            LOG.log(System.Logger.Level.WARNING, "발동 저장 실패: request_id={0}, 원인={1}", id,
                    e.getCause() == null ? "-" : e.getCause().getClass().getName());
            return problem(new Rejection(503, "common.service-unavailable", "하위 구성요소를 쓸 수 없다",
                    "알람 저장소(PostgreSQL)를 쓸 수 없다. 같은 묶음을 다시 보낸다", List.of()), id);
        }
    }

    // ---------------------------------------------------------------- 실시간 룰 스냅샷

    /**
     * alerting.yaml getRealtimeRuleSnapshot 표: since 생략 → 최신 200, 리비전 > since → 바로 200, 같고 wait > 0 → 바뀌면 200·아니면 304,
     * since > 리비전(DB 복원) → 최신 200 + X-Rule-Revision-Reset, PostgreSQL을 못 읽음 → 503.
     */
    private Response ruleSnapshot(Map<String, String> query, String id) {
        Optional<Long> since;
        int wait;
        try {
            since = Optional.ofNullable(query.get("since")).map(Long::parseLong);
            wait = Optional.ofNullable(query.get("wait")).map(Integer::parseInt).orElse(0);
        } catch (NumberFormatException e) {
            return problem(Rejection.badRequest("since·wait는 정수다"), id);
        }
        Optional<String> instance = Optional.ofNullable(query.get("instance"));
        if (since.filter(value -> value < 0).isPresent() || wait < 0 || wait > MAX_WAIT_SECONDS
                || instance.filter(name -> !INSTANCE.matcher(name).matches()).isPresent()) {
            return problem(Rejection.badRequest("since는 0 이상, wait는 0~" + MAX_WAIT_SECONDS + "초, instance는 1~64자다"), id);
        }
        RealtimeRuleSnapshots snapshots = alerting.realtimeSnapshots();
        RuleRevisionSignal signal = alerting.ruleRevisions();
        try {
            long known = signal.current();
            if (known == RuleRevisionSignal.UNKNOWN || since.filter(value -> value > signal.current()).isPresent()) {
                // 모르거나 realtime이 앞서 보이면 DB를 직접 읽는다 — 다른 server의 커밋 알림을 아직 못 받았을 수 있다.
                known = snapshots.storedRevision();
                signal.observe(known);
            }
            if (since.isPresent() && since.get() == known && wait > 0) {
                known = signal.awaitChange(known, java.time.Duration.ofSeconds(wait));
            }
            if (since.isPresent() && since.get() == known) {
                return new Response(304, "application/json", Map.of("X-Request-Id", id), "");
            }
            RealtimeRuleSnapshots.Snapshot snapshot = snapshots.latest(known);
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("X-Request-Id", id);
            headers.put("ETag", "\"" + snapshot.revision() + "\"");
            if (since.isPresent() && snapshot.revision() < since.get()) {
                headers.put("X-Rule-Revision-Reset", "true");
            }
            return new Response(200, "application/json", headers, snapshot.body());
        } catch (InterruptedException e) {
            // server가 닫히는 중이다. realtime은 지금 룰로 계속 돌고 다시 묻는다.
            Thread.currentThread().interrupt();
            return problem(new Rejection(503, "common.service-unavailable", "하위 구성요소를 쓸 수 없다",
                    "server가 닫히는 중이다", List.of()), id);
        } catch (AlertingStorageException e) {
            LOG.log(System.Logger.Level.WARNING, "실시간 룰 스냅샷 실패: request_id={0}, 원인={1}", id,
                    e.getCause() == null ? "-" : e.getCause().getClass().getName());
            return problem(new Rejection(503, "common.service-unavailable", "하위 구성요소를 쓸 수 없다",
                    "알람 저장소(PostgreSQL)를 읽을 수 없다. 지금 룰로 계속 돌고 다시 묻는다", List.of()), id);
        }
    }

    // ---------------------------------------------------------------- 알람

    private Response alerts(String method, String path, Map<String, List<String>> query, String body,
            Operator operator, String id) throws Rejection {
        if (ALERTS.equals(path)) {
            requireMethod(method, "GET");
            return json(200, alerting.queries().list(operator, query), id);
        }
        String[] parts = path.substring(ALERTS.length() + 1).split("/", -1);
        String alertId = parts[0];
        if (!AlertQueries.validId(alertId) || parts.length > 2) {
            throw Rejection.notFound("그런 알람이 없다");
        }
        if (parts.length == 1) {
            requireMethod(method, "GET");
            return json(200, alerting.queries().detail(operator, alertId), id);
        }
        requireMethod(method, "POST");
        AlertHandling handling = alerting.handling();
        return switch (parts[1]) {
            case "ack" -> json(200, handling.ack(operator, alertId, body), id);
            case "assign" -> json(200, handling.assign(operator, alertId, body), id);
            case "resolve" -> json(200, handling.resolve(operator, alertId, body), id);
            case "reopen" -> json(200, handling.reopen(operator, alertId, body), id);
            case "memos" -> json(201, handling.addMemo(operator, alertId, body), id);
            default -> throw Rejection.notFound("그런 엔드포인트가 없다");
        };
    }

    // ---------------------------------------------------------------- 룰

    private Response rules(String method, String path, String body, Operator operator, Optional<String> traced,
            String id) throws Rejection {
        Rules rules = alerting.rules();
        if (RULES.equals(path)) {
            if ("GET".equals(method)) {
                List<Json> items = new ArrayList<>();
                for (RuleDefinition rule : rules.list(operator.tenantId())) {
                    items.add(rule.toJson(Rules.status(rule)));
                }
                // 룰 수는 기본 룰(수십) + 사용자 룰이라 한 페이지로 준다. 필터(origin·kind·enabled)는 화면이 건다 —
                // TODO(H30-후속): 사용자 룰이 수백을 넘으면 커서·필터를 server에서 한다.
                return json(200, JsonObject.builder().put("rules", JsonArray.of(items))
                        .put("page", JsonObject.builder().put("next_cursor", Json.ofNull()).put("has_more", false)
                                .build()).build(), id);
            }
            requireMethod(method, "POST");
            RuleDefinition created = rules.create(operator, traced, body);
            return json(201, created.toJson(Rules.status(created)), id);
        }
        String rest = path.substring(RULES.length() + 1);
        if ("preview".equals(rest)) {
            // 7일 미리보기는 주기 룰 실행(#9)과 함께 붙인다(작업 H30 범위 밖).
            throw new Rejection(503, "common.service-unavailable", "하위 구성요소를 쓸 수 없다",
                    "7일 미리보기는 아직 없다", List.of());
        }
        String[] parts = rest.split("/", -1);
        String ruleId = parts[0];
        if (!BuiltinRules.RULE_ID.matcher(ruleId).matches() || parts.length > 2
                || parts.length == 2 && !"override".equals(parts[1])) {
            throw Rejection.notFound("그런 룰이 없다");
        }
        RuleDefinition result;
        if (parts.length == 2) {
            result = switch (method) {
                case "PUT" -> rules.putOverride(operator, traced, ruleId, body);
                case "DELETE" -> rules.deleteOverride(operator, traced, ruleId);
                default -> throw methodNotAllowed();
            };
            return json(200, result.toJson(Rules.status(result)), id);
        }
        switch (method) {
            case "GET" -> result = rules.find(operator.tenantId(), ruleId)
                    .orElseThrow(() -> Rejection.notFound("그런 룰이 없다"));
            case "PUT" -> result = rules.update(operator, traced, ruleId, body);
            case "DELETE" -> {
                rules.delete(operator, traced, ruleId);
                return empty(204, id);
            }
            default -> throw methodNotAllowed();
        }
        return json(200, result.toJson(Rules.status(result)), id);
    }

    // ---------------------------------------------------------------- 채널

    private Response channels(String method, String path, String body, Operator operator, Optional<String> traced,
            String id) throws Rejection {
        Channels channels = alerting.channels();
        if (CHANNELS.equals(path)) {
            if ("GET".equals(method)) {
                return json(200, channels.list(operator), id);
            }
            requireMethod(method, "POST");
            return json(201, channels.create(operator, traced, body).toJson(), id);
        }
        String[] parts = path.substring(CHANNELS.length() + 1).split("/", -1);
        String channelId = parts[0];
        if (!CHANNEL_ID.matcher(channelId).matches() || parts.length > 2
                || parts.length == 2 && !"test".equals(parts[1])) {
            throw Rejection.notFound("그런 채널이 없다");
        }
        if (parts.length == 2) {
            requireMethod(method, "POST");
            return json(200, test(operator, traced, channelId), id);
        }
        return switch (method) {
            case "GET" -> json(200, channels.get(operator, channelId).toJson(), id);
            case "PUT" -> json(200, channels.update(operator, traced, channelId, body).toJson(), id);
            case "DELETE" -> {
                channels.delete(operator, traced, channelId);
                yield empty(204, id);
            }
            default -> throw methodNotAllowed();
        };
    }

    /** 시험 발송: 관리자만, 채널당 5초에 한 번, 감사(어디로 보냈나). */
    private JsonObject test(Operator operator, Optional<String> traced, String channelId) throws Rejection {
        if (!operator.canChange()) {
            throw Rejection.forbidden();
        }
        Channels.Channel channel = alerting.channels().get(operator, channelId);
        long now = System.nanoTime();
        String key = operator.tenantId() + "/" + channelId;
        Long previous = lastTests.put(key, now);
        if (previous != null && now - previous < TEST_INTERVAL_NANOS) {
            lastTests.put(key, previous);
            throw new Rejection(429, "common.rate-limited", "클라이언트별 상한 초과", "시험 발송은 채널당 5초에 한 번이다",
                    List.of());
        }
        Delivery result = alerting.notifier().test(channel);
        JsonObject json = result.toTestResult(alerting.clock().instant());
        alerting.channels().recordTest(operator.tenantId(), channelId, json);
        alerting.audit().record(operator, traced, new AuditTrail.Change(AuditTrail.CHANNEL_WRITE, "notification_channel",
                channelId, channel.name(), Optional.empty(), Optional.empty(), List.of()));
        return json;
    }

    // ---------------------------------------------------------------- 응답

    private static void requireMethod(String method, String expected) throws Rejection {
        if (!expected.equals(method)) {
            throw methodNotAllowed();
        }
    }

    /** 경로는 있는데 메서드가 없다. common.yaml 등록부에 405가 없어 404로 답한다(다른 API와 같다). */
    private static Rejection methodNotAllowed() {
        return Rejection.notFound("그런 엔드포인트가 없다");
    }

    private static Response json(int status, JsonObject body, String requestId) {
        return new Response(status, "application/json", Map.of("X-Request-Id", requestId), body.toJson());
    }

    private static Response empty(int status, String requestId) {
        return new Response(status, "application/json", Map.of("X-Request-Id", requestId), "");
    }

    static Response problem(Rejection rejection, String requestId) {
        JsonObject.Builder body = JsonObject.builder()
                .put("type", "urn:problem:" + rejection.type())
                .put("title", rejection.title())
                .put("status", rejection.status())
                .put("detail", rejection.getMessage())
                .put("request_id", requestId);
        if (!rejection.items().isEmpty()) {
            List<Json> items = new ArrayList<>();
            for (Rejection.Item item : rejection.items()) {
                JsonObject.Builder entry = JsonObject.builder().put("reason", item.reason());
                if (!item.pointer().isEmpty()) {
                    entry.put("pointer", item.pointer());
                }
                items.add(entry.build());
            }
            body.put("errors", JsonArray.of(items));
        }
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("X-Request-Id", requestId);
        return new Response(rejection.status(), "application/problem+json", headers, body.build().toJson());
    }

    /** 요청 ID가 없으면 만든다. 로그를 잇는 값이라 추측할 수 없어야 한다(docs/coding-rules.md §3.6). */
    private String newRequestId() {
        byte[] bytes = new byte[12];
        random.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }
}
