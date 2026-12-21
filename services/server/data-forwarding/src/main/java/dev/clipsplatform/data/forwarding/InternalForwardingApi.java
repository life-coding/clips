package dev.clipsplatform.data.forwarding;

// server ↔ forwarder 내부 경로 (forwarding.yaml internal 태그):
//   GET  /internal/forwarding/snapshot?since=&wait=&instance=   forwarder가 스냅샷을 가져간다(long-poll, IC-D6과 같은 규칙)
//   POST /internal/forwarding/applied                            forwarder가 적용 결과를 보고한다
// 외부 노출 금지다(ADR-0008). bootstrap이 루프백 내부 포트(platform.http.internal_port)에만 묶는다. 인증 스킴은 없다.
// 보고 본문은 다른 프로세스가 보낸 값이라 믿지 않는다 — 모양·길이·개수를 다시 본다(AGENTS.md §5.7).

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
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** 내부 경로 처리. 스레드 안전하다. long-poll은 부르는 스레드를 최대 {@code wait}초 붙잡는다(가상 스레드를 전제한다). */
public final class InternalForwardingApi {

    /** 이 API가 맡는 경로의 앞부분. */
    public static final String PREFIX = "/internal/forwarding/";
    static final String SNAPSHOT_PATH = "/internal/forwarding/snapshot";
    static final String APPLIED_PATH = "/internal/forwarding/applied";

    /**
     * 적용 보고 본문 상한. 계약에 숫자가 없어(413만 있다) 규칙 256개 × 이유 512자 + 남은 소비자 256개를 담는 크기로 둔다.
     * ingest 보고(64 KiB)보다 크다 — 규칙별 결과가 더 붙는다.
     */
    public static final int MAX_REPORT_BYTES = 256 * 1024;

    /** forwarding.yaml getForwardingSnapshot.wait.maximum. */
    static final int MAX_WAIT_SECONDS = 60;

    /** forwarding.yaml ForwardingApplyReport.rules·orphan_consumers maxItems. */
    static final int MAX_REPORT_ITEMS = 256;
    static final int MAX_REASON = 512;

    /** 보고를 받는 기본 역할 이름(스냅샷 물음에는 process 칸이 없다). */
    static final String FORWARDER = "forwarder";

    private static final Pattern PROCESS = Pattern.compile("^[a-z][a-z0-9-]{0,31}$");
    /** 응답·로그에 다시 쓰이므로 공백·제어 문자 없는 ASCII로 좁힌다. */
    private static final Pattern INSTANCE = Pattern.compile("^[!-~]{1,64}$");
    private static final Pattern CONSUMER = Pattern.compile("^forward-[0-9]{1,19}$");
    private static final Pattern REQUEST_ID = Pattern.compile("^[A-Za-z0-9._-]{1,128}$");
    private static final Set<String> RESULTS = Set.of("applied", "failed");
    private static final Set<String> SOURCES = Set.of("server", "local", "none");

    private static final System.Logger LOG = System.getLogger(InternalForwardingApi.class.getName());

    private final ForwardSnapshots snapshots;
    private final RevisionSignal signal;
    private final ApplyState applyState;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    InternalForwardingApi(ForwardSnapshots snapshots, RevisionSignal signal, ApplyState applyState, Clock clock) {
        this.snapshots = snapshots;
        this.signal = signal;
        this.applyState = applyState;
        this.clock = clock;
    }

    /**
     * 요청 하나.
     *
     * @param query 질의 인자(같은 이름이 여럿이면 첫 값)
     * @param requestId 받은 {@code X-Request-Id}
     * @param body 본문(UTF-8 글자, 상한 + 1바이트까지 읽은 것)
     */
    public Response handle(String method, String path, Map<String, String> query, Optional<String> requestId,
            String body) {
        String id = requestId.filter(value -> REQUEST_ID.matcher(value).matches()).orElseGet(this::newRequestId);
        try {
            if (SNAPSHOT_PATH.equals(path) && "GET".equals(method)) {
                return snapshot(query, id);
            }
            if (APPLIED_PATH.equals(path) && "POST".equals(method)) {
                return applied(body, id);
            }
            return Response.problem(404, "common.not-found", "리소스가 없다", "그런 내부 경로가 없다", id);
        } catch (ForwardingStorageException e) {
            LOG.log(System.Logger.Level.WARNING, "전송 설정 저장소를 읽지 못했다: request_id={0}, 원인={1}", id,
                    e.getCause() == null ? "-" : e.getCause().getClass().getName());
            return Response.problem(503, "common.service-unavailable", "하위 구성요소를 쓸 수 없다",
                    "전송 설정 저장소(PostgreSQL)를 읽을 수 없다. 지금 판으로 계속 보내고 다시 묻는다", id);
        }
    }

    private Response snapshot(Map<String, String> query, String requestId) {
        Optional<Long> since;
        int wait;
        Optional<String> instance = Optional.ofNullable(query.get("instance"));
        try {
            since = Optional.ofNullable(query.get("since")).map(Long::parseLong);
            wait = Optional.ofNullable(query.get("wait")).map(Integer::parseInt).orElse(0);
        } catch (NumberFormatException e) {
            return badRequest("since·wait는 정수다", requestId);
        }
        if (since.filter(value -> value < 0).isPresent() || wait < 0 || wait > MAX_WAIT_SECONDS) {
            return badRequest("since는 0 이상, wait는 0~" + MAX_WAIT_SECONDS + "초다", requestId);
        }
        if (instance.filter(name -> !INSTANCE.matcher(name).matches()).isPresent()) {
            return badRequest("instance 형식이 맞지 않는다", requestId);
        }
        applyState.polled(new ApplyState.Key(FORWARDER, instance), clock.instant());
        long known = signal.current();
        if (known == RevisionSignal.UNKNOWN || since.filter(value -> value > signal.current()).isPresent()) {
            // 모르거나 "forwarder가 server보다 앞서 있다"고 보이면 DB를 직접 읽는다 — 다른 server의 커밋 알림을 아직 못 받았을 수
            // 있다. 그래도 작으면 DB를 되돌린 것이다(아래 reset).
            known = snapshots.storedRevision();
            signal.observe(known);
        }
        if (since.isPresent() && since.get() == known && wait > 0) {
            try {
                known = signal.awaitChange(known, Duration.ofSeconds(wait));
            } catch (InterruptedException e) {
                // server가 닫히는 중이다. forwarder는 다시 묻는다.
                Thread.currentThread().interrupt();
                return Response.problem(503, "common.service-unavailable", "하위 구성요소를 쓸 수 없다",
                        "server가 닫히는 중이다", requestId);
            }
        }
        if (since.isPresent() && since.get() == known) {
            return Response.empty(304, requestId);
        }
        ForwardSnapshots.Snapshot snapshot = snapshots.latest(known);
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("X-Request-Id", requestId);
        headers.put("ETag", "\"" + snapshot.revision() + "\"");
        if (since.isPresent() && snapshot.revision() < since.get()) {
            headers.put("X-Config-Revision-Reset", "true");
        }
        return new Response(200, Response.JSON, headers, snapshot.body());
    }

    private Response applied(String body, String requestId) {
        if (body.length() > MAX_REPORT_BYTES) {
            return Response.problem(413, "common.payload-too-large", "요청 본문이 너무 크다",
                    "적용 보고 본문 상한은 " + MAX_REPORT_BYTES + "바이트다", requestId);
        }
        JsonObject report;
        try {
            if (!(Json.parse(body) instanceof JsonObject object)) {
                return badRequest("본문이 JSON 객체가 아니다", requestId);
            }
            report = object;
        } catch (JsonParseException e) {
            return badRequest("본문이 JSON이 아니다", requestId);
        }
        Optional<String> process = text(report, "process").filter(name -> PROCESS.matcher(name).matches());
        Optional<String> instance = text(report, "instance");
        Optional<String> result = text(report, "result").filter(RESULTS::contains);
        Optional<Long> attempted = revision(report, "attempted_revision");
        Optional<Long> applied = revision(report, "applied_revision");
        Optional<String> source = text(report, "source").filter(SOURCES::contains);
        boolean reportedAt = text(report, "reported_at").flatMap(InternalForwardingApi::instant).isPresent();
        boolean instanceOk = instance.isEmpty() || INSTANCE.matcher(instance.get()).matches();
        if (process.isEmpty() || result.isEmpty() || attempted.isEmpty() || applied.isEmpty() || source.isEmpty()
                || !reportedAt || !instanceOk) {
            return badRequest("ForwardingApplyReport의 필수 칸이 없거나 형식이 다르다", requestId);
        }
        Optional<Map<Long, String>> ruleErrors = ruleErrors(report);
        Optional<List<String>> orphans = orphans(report);
        if (ruleErrors.isEmpty() || orphans.isEmpty()) {
            return badRequest("rules·orphan_consumers는 256개 이하의 정해진 모양이다", requestId);
        }
        Optional<String> reason = text(report, "reason").map(text -> clip(text, 64));
        applyState.report(new ApplyState.Key(process.get(), instance), new ApplyState.Report(attempted.get(),
                applied.get(), source.get(), "failed".equals(result.get()), reason, ruleErrors.get(), orphans.get(),
                clock.instant()));
        return Response.empty(204, requestId);
    }

    /** 실패한 규칙만 담는다(성공한 규칙은 이유가 없다). */
    private static Optional<Map<Long, String>> ruleErrors(JsonObject report) {
        Optional<Json> value = report.find("rules");
        if (value.isEmpty()) {
            return Optional.empty();
        }
        if (!(value.get() instanceof JsonArray array) || array.size() > MAX_REPORT_ITEMS) {
            return Optional.empty();
        }
        Map<Long, String> out = new LinkedHashMap<>();
        for (Json item : array.items()) {
            if (!(item instanceof JsonObject rule)) {
                return Optional.empty();
            }
            Optional<Long> ruleId = revision(rule, "rule_id").filter(id -> id >= 1);
            Optional<String> result = text(rule, "result").filter(RESULTS::contains);
            if (ruleId.isEmpty() || result.isEmpty()) {
                return Optional.empty();
            }
            if ("failed".equals(result.get())) {
                Optional<String> reason = rule.find("reason").filter(JsonString.class::isInstance)
                        .map(reasonText -> ((JsonString) reasonText).value());
                out.put(ruleId.get(), clip(reason.orElse("failed"), MAX_REASON));
            }
        }
        return Optional.of(out);
    }

    private static Optional<List<String>> orphans(JsonObject report) {
        Optional<Json> value = report.find("orphan_consumers").filter(json -> !(json instanceof JsonNull));
        if (value.isEmpty()) {
            return Optional.of(List.of());
        }
        if (!(value.get() instanceof JsonArray array) || array.size() > MAX_REPORT_ITEMS) {
            return Optional.empty();
        }
        List<String> out = new ArrayList<>();
        for (Json item : array.items()) {
            if (!(item instanceof JsonString name) || !CONSUMER.matcher(name.value()).matches()) {
                return Optional.empty();
            }
            out.add(name.value());
        }
        return Optional.of(out);
    }

    private static Optional<Long> revision(JsonObject object, String name) {
        return object.find(name).filter(JsonNumber.class::isInstance).map(JsonNumber.class::cast)
                .filter(JsonNumber::integral).map(JsonNumber::longValue).filter(value -> value >= 0);
    }

    private static Optional<String> text(JsonObject object, String name) {
        return object.find(name).filter(JsonString.class::isInstance).map(value -> ((JsonString) value).value());
    }

    private static Optional<Instant> instant(String text) {
        try {
            return Optional.of(OffsetDateTime.parse(text).toInstant());
        } catch (DateTimeParseException e) {
            return Optional.empty();
        }
    }

    /** 사람이 읽는 이유를 화면 칸 길이로 자르고, 줄바꿈·제어 문자는 공백으로(로그·화면 위조 방지, docs/coding-rules.md §3.2). */
    static String clip(String text, int max) {
        String cut = text.length() <= max ? text : text.substring(0, max);
        StringBuilder out = new StringBuilder(cut.length());
        cut.codePoints().forEach(c -> out.appendCodePoint(Character.isISOControl(c) ? ' ' : c));
        return out.toString();
    }

    private static Response badRequest(String detail, String requestId) {
        return Response.problem(400, "common.bad-request", "요청 모양이 명세와 다르다", detail, requestId);
    }

    /** 요청 ID가 없으면 만든다. 로그를 잇는 값이라 추측할 수 없어야 한다(docs/coding-rules.md §3.6). */
    private String newRequestId() {
        byte[] bytes = new byte[16];
        random.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }
}
