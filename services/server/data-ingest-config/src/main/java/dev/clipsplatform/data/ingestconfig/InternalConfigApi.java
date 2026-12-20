package dev.clipsplatform.data.ingestconfig;

// server ↔ ingest 내부 경로 (spec/openapi/ingest-config.yaml):
//   GET  /internal/config/snapshot?since=&wait=&process=&instance=   ingest가 스냅샷을 가져간다(long-poll)
//   POST /internal/config/applied                                     ingest가 적용 결과를 보고한다
// 외부 노출 금지다(ADR-0008). bootstrap이 루프백 내부 포트(platform.http.internal_port)에만 묶는다. 인증 스킴은 없다.
// HTTP 프레임워크를 모른다 — 바인딩은 bootstrap이 하고, 여기서는 요청 값을 받아 응답 값을 돌려준다.

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.json.JsonString;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** 내부 경로 처리. 스레드 안전하다. long-poll은 부르는 스레드를 최대 {@code wait}초 붙잡는다(가상 스레드를 전제한다). */
public final class InternalConfigApi {

    /** 이 API가 맡는 경로. */
    public static final String SNAPSHOT_PATH = "/internal/config/snapshot";
    public static final String APPLIED_PATH = "/internal/config/applied";

    /** spec: 적용 보고 본문 64 KiB. */
    public static final int MAX_REPORT_BYTES = 64 * 1024;

    /** spec getConfigSnapshot.wait.maximum. */
    static final int MAX_WAIT_SECONDS = 60;

    /** spec ConfigApplyReport.problems.maxItems. */
    static final int MAX_PROBLEMS = 100;

    /** spec ProcessName. */
    private static final Pattern PROCESS = Pattern.compile("^[a-z][a-z0-9-]{0,31}$");

    /** spec instance: 1~64자. 응답·로그에 다시 쓰이므로 공백·제어 문자 없는 ASCII로 좁힌다. */
    private static final Pattern INSTANCE = Pattern.compile("^[!-~]{1,64}$");

    private static final Set<String> RESULTS = Set.of("applied", "failed");
    private static final Set<String> SOURCES = Set.of("server", "local", "seed", "none");

    /** 요청 ID 글자(common.yaml XRequestId: 128자). 헤더로 되돌아가므로 안전한 글자만 남긴다. */
    private static final Pattern REQUEST_ID = Pattern.compile("^[A-Za-z0-9._-]{1,128}$");

    private static final System.Logger LOG = System.getLogger(InternalConfigApi.class.getName());

    private final ConfigSnapshots snapshots;
    private final RevisionSignal signal;
    private final ApplyReports reports;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    public InternalConfigApi(ConfigSnapshots snapshots, RevisionSignal signal, ApplyReports reports, Clock clock) {
        this.snapshots = snapshots;
        this.signal = signal;
        this.reports = reports;
        this.clock = clock;
    }

    /**
     * 응답 값.
     *
     * @param status HTTP 상태
     * @param contentType 본문 형식. 본문이 없으면 의미 없다
     * @param headers 더할 헤더
     * @param body 본문(없으면 빈 글자)
     */
    public record Response(int status, String contentType, Map<String, String> headers, String body) {

        public Response {
            headers = Map.copyOf(headers);
        }
    }

    /** 이 API의 경로인가. */
    public static boolean handles(String path) {
        return SNAPSHOT_PATH.equals(path) || APPLIED_PATH.equals(path);
    }

    /**
     * 요청 하나.
     *
     * @param method HTTP 메서드
     * @param path 경로(질의 문자열 없이)
     * @param query 질의 인자(같은 이름이 여럿이면 첫 값)
     * @param requestId 받은 {@code X-Request-Id}(없으면 빈 값)
     * @param body 본문(UTF-8 글자, 상한은 바인딩이 먼저 본다)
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
            return problem(404, "common.not-found", "리소스가 없다", "그런 내부 경로가 없다", id);
        } catch (ConfigStorageException e) {
            LOG.log(System.Logger.Level.WARNING, "설정 저장소를 읽지 못했다: request_id={0}, 원인={1}", id,
                    e.getCause() == null ? "-" : e.getCause().getClass().getName());
            return problem(503, "common.service-unavailable", "하위 구성요소를 쓸 수 없다",
                    "설정 저장소(PostgreSQL)를 읽을 수 없다. 지금 판으로 계속 받고 다시 묻는다", id);
        }
    }

    private Response snapshot(Map<String, String> query, String requestId) {
        Optional<Long> since;
        int wait;
        Optional<String> process = Optional.ofNullable(query.get("process"));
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
        if (process.filter(name -> !PROCESS.matcher(name).matches()).isPresent()
                || instance.filter(name -> !INSTANCE.matcher(name).matches()).isPresent()) {
            return badRequest("process·instance 형식이 맞지 않는다", requestId);
        }
        process.ifPresent(name -> reports.polled(new ApplyReports.Key(name, instance), clock.instant()));
        long known = signal.current();
        if (known == RevisionSignal.UNKNOWN || since.filter(value -> value > signal.current()).isPresent()) {
            // 모르거나 "ingest가 server보다 앞서 있다"고 보이면 DB를 직접 읽는다 — 다른 server의 커밋 알림을 아직 못 받았을
            // 수 있다. 그래도 작으면 DB를 되돌린 것이다(아래 reset).
            known = snapshots.storedRevision();
            signal.observe(known);
        }
        if (since.isPresent() && since.get() == known && wait > 0) {
            try {
                known = signal.awaitChange(known, Duration.ofSeconds(wait));
            } catch (InterruptedException e) {
                // server가 닫히는 중이다. ingest는 다시 묻는다.
                Thread.currentThread().interrupt();
                return problem(503, "common.service-unavailable", "하위 구성요소를 쓸 수 없다", "server가 닫히는 중이다",
                        requestId);
            }
        }
        if (since.isPresent() && since.get() == known) {
            return new Response(304, "application/json", Map.of("X-Request-Id", requestId), "");
        }
        ConfigSnapshots.Snapshot snapshot = snapshots.latest(known, instance);
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("X-Request-Id", requestId);
        headers.put("ETag", "\"" + snapshot.revision() + "\"");
        if (since.isPresent() && snapshot.revision() < since.get()) {
            headers.put("X-Config-Revision-Reset", "true");
        }
        return new Response(200, "application/json", headers, snapshot.body());
    }

    private Response applied(String body, String requestId) {
        if (body.length() > MAX_REPORT_BYTES) {
            return problem(413, "common.payload-too-large", "요청 본문이 너무 크다",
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
        Optional<Instant> reportedAt = text(report, "reported_at").flatMap(InternalConfigApi::instant);
        boolean instanceOk = instance.isEmpty() || INSTANCE.matcher(instance.get()).matches();
        if (process.isEmpty() || result.isEmpty() || attempted.isEmpty() || applied.isEmpty() || source.isEmpty()
                || reportedAt.isEmpty() || !instanceOk) {
            return badRequest("ConfigApplyReport의 필수 칸이 없거나 형식이 다르다", requestId);
        }
        Optional<List<String>> problems = problems(report);
        Optional<Map<String, String>> listenerErrors = listenerErrors(report);
        if (problems.isEmpty() || listenerErrors.isEmpty()) {
            return badRequest("problems는 100개 이하, listener_errors는 32개 이하의 정해진 모양이다", requestId);
        }
        boolean failed = "failed".equals(result.get());
        Optional<String> error = failed ? ApplyReports.errorLine(text(report, "reason"), problems.get())
                : Optional.empty();
        // 보고의 시각(reported_at)이 아니라 받은 시각으로 지표와 견준다 — ingest 시계가 server와 어긋나도 늦은 쪽이 이긴다.
        reports.report(new ApplyReports.Key(process.get(), instance),
                new ApplyReports.Observation(applied.get(), source, attempted, Optional.of(failed), error,
                        listenerErrors.get(), clock.instant()));
        return new Response(204, "application/json", Map.of("X-Request-Id", requestId), "");
    }

    private static Optional<List<String>> problems(JsonObject report) {
        Optional<Json> value = report.find("problems");
        if (value.isEmpty()) {
            return Optional.of(List.of());
        }
        if (!(value.get() instanceof JsonArray array) || array.size() > MAX_PROBLEMS) {
            return Optional.empty();
        }
        List<String> out = new ArrayList<>();
        for (Json item : array.items()) {
            if (!(item instanceof JsonObject problem)) {
                return Optional.empty();
            }
            Optional<String> reason = text(problem, "reason");
            if (reason.isEmpty()) {
                return Optional.empty();
            }
            Optional<String> where = text(problem, "where");
            out.add(where.map(w -> w + " ").orElse("") + reason.get());
        }
        return Optional.of(out);
    }

    private static Optional<Map<String, String>> listenerErrors(JsonObject report) {
        Optional<Json> value = report.find("listener_errors");
        if (value.isEmpty()) {
            return Optional.of(Map.of());
        }
        if (!(value.get() instanceof JsonArray array) || array.size() > Listeners.DEFAULT_MAX_LISTENERS) {
            return Optional.empty();
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Json item : array.items()) {
            if (!(item instanceof JsonObject entry)) {
                return Optional.empty();
            }
            Optional<String> listener = text(entry, "listener_id");
            Optional<String> error = text(entry, "error");
            if (listener.isEmpty() || error.isEmpty() || listener.get().length() > 64 || error.get().length() > 512) {
                return Optional.empty();
            }
            out.put(listener.get(), error.get());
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
            return Optional.of(Instant.parse(text));
        } catch (DateTimeParseException e) {
            return Optional.empty();
        }
    }

    private Response badRequest(String detail, String requestId) {
        return problem(400, "common.bad-request", "요청 모양이 명세와 다르다", detail, requestId);
    }

    /** RFC 9457 오류 본문(common.yaml Problem). detail은 고정 문장만 — 입력 값을 되돌리지 않는다. */
    private static Response problem(int status, String type, String title, String detail, String requestId) {
        String body = JsonObject.builder()
                .put("type", "urn:problem:" + type)
                .put("title", title)
                .put("status", status)
                .put("detail", detail)
                .put("request_id", requestId)
                .build().toJson();
        return new Response(status, "application/problem+json", Map.of("X-Request-Id", requestId), body);
    }

    /** 요청 ID가 없으면 만든다. 로그를 잇는 값이라 추측할 수 없어야 한다(docs/coding-rules.md §3.6). */
    private String newRequestId() {
        byte[] bytes = new byte[16];
        random.nextBytes(bytes);
        return java.util.HexFormat.of().formatHex(bytes);
    }
}
