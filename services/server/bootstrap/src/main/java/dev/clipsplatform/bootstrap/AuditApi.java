package dev.clipsplatform.bootstrap;

// spec/openapi/audit.yaml ↔ platform-audit (작업 P4). 판정(누가 부를 수 있나 — 검색·검사는 view, CSV는 export)은 앞의 AccessGate가
// 계약의 x-permission·x-access-class로 이미 했다. 여기서는 요청 모양과 처리만 본다.
//
// 감사 조회·CSV·검사는 MVP에서 감사에 남기지 않는다(AC-D4, audit.yaml "조회는 MVP에서 남지 않는다").

import dev.clipsplatform.app.visibility.search.ApiRequest;
import dev.clipsplatform.app.visibility.search.ApiResponse;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.json.JsonString;
import dev.clipsplatform.platform.audit.AuditDeliverer;
import dev.clipsplatform.platform.audit.AuditEvent;
import dev.clipsplatform.platform.audit.AuditOutcome;
import dev.clipsplatform.platform.audit.AuditQuery;
import dev.clipsplatform.platform.audit.AuditStorageException;
import dev.clipsplatform.platform.audit.AuditStore;
import dev.clipsplatform.platform.iam.Principal;
import dev.clipsplatform.platform.job.Job;
import dev.clipsplatform.platform.job.JobProgress;
import dev.clipsplatform.platform.job.JobService;
import dev.clipsplatform.platform.job.JobState;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 스레드 안전하다(상태 없음, 저장소·작업 저장소가 스레드 안전). */
final class AuditApi {

    static final String EVENTS_PATH = "/api/v1/audit-events";
    static final String EXPORTS_PATH = EVENTS_PATH + "/exports";
    static final String VERIFICATIONS_PATH = EVENTS_PATH + "/verifications";
    private static final Pattern DOWNLOAD_PATH = Pattern.compile("^/api/v1/audit-events/exports/([A-Za-z0-9_-]{1,64})/download$");

    /** 작업 종류(jobs.yaml {@code JobKind}, audit.yaml). */
    static final String EXPORT_KIND = "audit.export";
    static final String VERIFY_KIND = "audit.verify";

    /** 목록 기본 개수(common.yaml {@code Limit.default}). */
    static final int DEFAULT_LIMIT = 100;

    /** 커서 판 표시. 커서 모양을 바꾸면 올린다 — 옛 커서를 조용히 다르게 읽지 않게. */
    private static final String CURSOR_VERSION = "a1";

    /** 개발 우회(인증 없음)일 때의 주체. 다른 조립(SystemApi)과 같은 값이다. */
    private static final String DEVELOPMENT_ACTOR = "development";

    private final Optional<AuditStore> store;
    private final Optional<JobService> jobs;
    private final Path exportRoot;

    /**
     * @param store 감사 본체. 없으면(ClickHouse 미구성) 모든 경로가 503
     * @param jobs 작업 저장소. 없으면 CSV·검사가 503
     * @param exportRoot CSV 파일 영역({@link AuditJobs#exportFile})
     */
    AuditApi(Optional<AuditStore> store, Optional<JobService> jobs, Path exportRoot) {
        this.store = store;
        this.jobs = jobs;
        this.exportRoot = exportRoot;
    }

    static boolean handles(String path) {
        return path.equals(EVENTS_PATH) || path.startsWith(EVENTS_PATH + "/");
    }

    /**
     * 요청 하나를 처리한다.
     *
     * @param principal 로그인한 주체. 개발 우회면 빈 값(테넌트 0, 주체 {@value #DEVELOPMENT_ACTOR})
     */
    ApiResponse handle(ApiRequest request, Optional<Principal> principal) {
        String requestId = Problems.requestId(request);
        long tenantId = principal.map(Principal::tenantId).orElse(0L);
        String actor = principal.map(Principal::userId).orElse(DEVELOPMENT_ACTOR);
        String path = request.path();
        String method = request.method();
        if (store.isEmpty()) {
            return unavailable(requestId, "감사 본체(ClickHouse)가 구성되지 않았다");
        }
        try {
            if (path.equals(EVENTS_PATH)) {
                return "GET".equals(method) ? list(request, tenantId, requestId) : notAllowed(requestId);
            }
            if (path.equals(EXPORTS_PATH)) {
                return "POST".equals(method) ? createExport(request, tenantId, actor, requestId) : notAllowed(requestId);
            }
            if (path.equals(VERIFICATIONS_PATH)) {
                return "POST".equals(method) ? createVerification(request, tenantId, actor, requestId)
                        : notAllowed(requestId);
            }
            Matcher download = DOWNLOAD_PATH.matcher(path);
            if (download.matches()) {
                return "GET".equals(method) ? download(download.group(1), tenantId, actor, requestId)
                        : notAllowed(requestId);
            }
            return Problems.of(404, "urn:problem:common.not-found", "찾을 수 없다", "없는 경로다", requestId);
        } catch (BadRequest e) {
            return Problems.of(400, "urn:problem:common.bad-request", "요청이 명세와 맞지 않다", e.getMessage(), requestId);
        } catch (AuditStorageException e) {
            // 원인 메시지에는 접속 정보가 섞일 수 있다(연결 문자열) — 응답·로그에는 종류만 적는다.
            System.getLogger(AuditApi.class.getName()).log(System.Logger.Level.WARNING,
                    "감사 본체에 닿지 못했다: request_id={0}, 원인={1}", requestId,
                    e.getCause() == null ? "-" : e.getCause().getClass().getName());
            return unavailable(requestId, "감사 본체(ClickHouse)에 닿지 못했다");
        }
    }

    private ApiResponse list(ApiRequest request, long tenantId, String requestId) {
        Map<String, List<String>> query = request.queryParameters();
        Optional<AuditQuery.Position> cursor = single(query, "cursor").map(AuditApi::decodeCursor);
        int limit = single(query, "limit").map(text -> integer(text, "limit")).orElse(DEFAULT_LIMIT);
        List<String> actions = new ArrayList<>();
        single(query, "actions").ifPresent(text -> {
            for (String part : text.split(",", -1)) {
                if (!part.isEmpty()) {
                    actions.add(part);
                }
            }
            if (actions.isEmpty()) {
                throw new BadRequest("actions가 비었다");
            }
        });
        AuditQuery audit = query(tenantId, required(single(query, "from"), "from"), required(single(query, "to"), "to"),
                single(query, "actor_id"), single(query, "resource_type"), actions, single(query, "action"),
                single(query, "outcome"), cursor, limit);
        AuditQuery.Page page = store.orElseThrow().search(audit);
        List<Json> events = new ArrayList<>(page.events().size());
        for (AuditDeliverer.Chained row : page.events()) {
            events.add(eventJson(row));
        }
        JsonObject.Builder pageInfo = JsonObject.builder().put("has_more", page.next().isPresent())
                .put("next_cursor", page.next().map(position -> Json.of(encodeCursor(position))).orElse(Json.ofNull()));
        String body = JsonObject.builder().put("events", JsonArray.of(events)).put("page", pageInfo.build()).build()
                .toJson();
        return new ApiResponse(200, ApiResponse.JSON, Map.of("X-Request-Id", requestId), body);
    }

    private ApiResponse createExport(ApiRequest request, long tenantId, String actor, String requestId) {
        if (jobs.isEmpty()) {
            return unavailable(requestId, "작업 실행(PostgreSQL)이 구성되지 않았다");
        }
        JsonObject body = object(request.body());
        // 본문을 한 번 해석해 틀린 것을 지금 400으로 알린다. 작업은 같은 본문을 다시 읽는다(AuditJobs).
        filterOf(body, tenantId, 1);
        Optional<String> key = request.header("Idempotency-Key").filter(value -> !value.isBlank());
        if (key.isPresent() && key.get().length() > 64) {
            throw new BadRequest("Idempotency-Key는 64자까지다");
        }
        Job job = jobs.get().create(new JobService.NewJob(tenantId, EXPORT_KIND, body.toJson(), actor,
                JobProgress.Unit.ROWS, key, 3));
        return accepted(job, requestId);
    }

    private ApiResponse createVerification(ApiRequest request, long tenantId, String actor, String requestId) {
        if (jobs.isEmpty()) {
            return unavailable(requestId, "작업 실행(PostgreSQL)이 구성되지 않았다");
        }
        JsonObject body = object(request.body());
        for (String name : body.names()) {
            if (!name.equals("from") && !name.equals("to")) {
                throw new BadRequest("모르는 칸: " + clip(name));
            }
        }
        Instant from = instant(requiredText(body, "from"), "from");
        Instant to = instant(requiredText(body, "to"), "to");
        if (!from.isBefore(to)) {
            throw new BadRequest("from은 to보다 앞이어야 한다");
        }
        // 테넌트에 동시에 1개(audit.yaml). 검사가 둘이면 같은 본체를 두 번 훑을 뿐 얻는 것이 없다.
        List<Job> running = jobs.get().list(tenantId, Optional.of(VERIFY_KIND),
                List.of(JobState.PENDING, JobState.RUNNING), 1);
        if (!running.isEmpty()) {
            return Problems.of(409, "urn:problem:common.conflict", "충돌", "무결성 검사가 이미 돌고 있다(작업 "
                    + running.get(0).id() + ")", requestId);
        }
        Job job = jobs.get().create(new JobService.NewJob(tenantId, VERIFY_KIND, body.toJson(), actor,
                JobProgress.Unit.ROWS, Optional.empty(), 3));
        return accepted(job, requestId);
    }

    private ApiResponse download(String jobId, long tenantId, String actor, String requestId) {
        if (jobs.isEmpty()) {
            return unavailable(requestId, "작업 실행(PostgreSQL)이 구성되지 않았다");
        }
        Optional<Job> found = jobs.get().get(tenantId, jobId).filter(job -> job.kind().equals(EXPORT_KIND));
        // 만든 사람만 받는다(jobs.yaml "권한"). 남의 작업은 있는지도 알리지 않는다 — 없는 것과 같은 404다.
        if (found.isEmpty() || !found.get().createdBy().equals(actor)) {
            return Problems.of(404, "urn:problem:common.not-found", "찾을 수 없다", "그런 감사 CSV 작업이 없다", requestId);
        }
        Job job = found.get();
        if (job.state() != JobState.SUCCEEDED && job.state() != JobState.PARTIALLY_SUCCEEDED) {
            return Problems.of(409, "urn:problem:common.conflict", "충돌", "아직 끝나지 않았거나 결과가 없다("
                    + job.state().wire() + ")", requestId);
        }
        Path file = AuditJobs.exportFile(exportRoot, job.id());
        if (!Files.isRegularFile(file)) {
            // 보관 기간(7일)이 지나 지웠다. 작업 기록은 남아 있어도 파일은 없다(audit.yaml 410).
            return Problems.of(410, "urn:problem:common.not-found", "보관 기간이 지났다", "파일을 7일 보관한 뒤 지웠다",
                    requestId);
        }
        try {
            long length = Files.size(file);
            String name = "audit-" + DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(java.time.ZoneOffset.UTC)
                    .format(job.createdAt()) + ".csv";
            return new ApiResponse(200, "text/csv; charset=utf-8", Map.of("X-Request-Id", requestId,
                    "Content-Disposition", "attachment; filename=\"" + name + '"'), "",
                    Optional.of(new ApiResponse.FileBody(file, length)));
        } catch (IOException e) {
            return Problems.of(500, "urn:problem:common.internal-error", "내부 오류", "결과 파일을 읽을 수 없다", requestId);
        }
    }

    /**
     * CSV 작업 본문(audit.yaml {@code AuditEventFilter}) → 검색 조건. 작업 실행이 같은 함수로 다시 읽는다.
     *
     * @throws BadRequest 모양이 틀렸다
     */
    static AuditQuery filterOf(JsonObject body, long tenantId, int limit) {
        for (String name : body.names()) {
            if (!List.of("from", "to", "actor_id", "resource_type", "actions", "outcome").contains(name)) {
                throw new BadRequest("모르는 칸: " + clip(name));
            }
        }
        List<String> actions = new ArrayList<>();
        Optional<Json> raw = body.find("actions");
        if (raw.isPresent()) {
            if (!(raw.get() instanceof JsonArray items) || items.size() == 0) {
                throw new BadRequest("actions는 비지 않은 문자열 배열이다");
            }
            for (Json item : items.items()) {
                if (!(item instanceof JsonString text)) {
                    throw new BadRequest("actions는 문자열 배열이다");
                }
                actions.add(text.value());
            }
        }
        return query(tenantId, requiredText(body, "from"), requiredText(body, "to"), optionalText(body, "actor_id"),
                optionalText(body, "resource_type"), actions, Optional.empty(), optionalText(body, "outcome"),
                Optional.empty(), limit);
    }

    private static AuditQuery query(long tenantId, String from, String to, Optional<String> actorId,
            Optional<String> resourceType, List<String> actions, Optional<String> action, Optional<String> outcome,
            Optional<AuditQuery.Position> cursor, int limit) {
        Optional<AuditOutcome> parsedOutcome;
        try {
            parsedOutcome = outcome.map(AuditOutcome::of);
        } catch (IllegalArgumentException e) {
            throw new BadRequest("outcome은 success·failure·denied 중 하나다");
        }
        try {
            return new AuditQuery(tenantId, instant(from, "from"), instant(to, "to"), actorId, resourceType, actions,
                    action, parsedOutcome, cursor, limit);
        } catch (IllegalArgumentException e) {
            // AuditQuery의 문장은 칸 이름과 규칙만 담는다(입력값을 되풀이하지 않는다).
            throw new BadRequest(e.getMessage());
        }
    }

    /** 감사 이벤트 하나 → audit.yaml {@code AuditEvent}. */
    static JsonObject eventJson(AuditDeliverer.Chained row) {
        AuditEvent event = row.event();
        JsonObject.Builder actor = JsonObject.builder().put("type", event.actor().type().wire())
                .put("id", event.actor().id())
                .put("on_behalf_of", nullable(event.actor().onBehalfOf()))
                .put("source_ip", nullable(event.actor().sourceIp()))
                .put("auth_method", nullable(event.actor().authMethod()));
        Json target = event.resourceType().isEmpty() ? Json.ofNull() : JsonObject.builder()
                .put("resource_type", event.resourceType().get())
                .put("resource_id", nullable(event.resourceId()))
                .put("name", nullable(event.resourceName())).build();
        JsonObject scope = JsonObject.builder().put("tenant_id", event.tenantId())
                .put("site_id", event.siteId().isPresent() ? Json.of(event.siteId().getAsLong()) : Json.ofNull())
                .put("org_path", Json.ofNull()).build();
        Json change = event.change().isEmpty() ? Json.ofNull() : changeJson(event.change().get());
        return JsonObject.builder()
                .put("id", event.eventId())
                .put("seq", row.seq())
                .put("occurred_at", timestamp(event.occurredAt()))
                .put("actor", actor.build())
                .put("action", event.action())
                .put("target", target)
                .put("scope", scope)
                .put("outcome", event.outcome().wire())
                .put("reason", nullable(event.reason()))
                .put("change", change)
                .put("request_id", nullable(event.requestId()))
                .put("job_id", nullable(event.jobId()))
                .build();
    }

    private static JsonObject changeJson(AuditEvent.AuditChange change) {
        List<Json> masked = new ArrayList<>();
        change.maskedFields().forEach(name -> masked.add(Json.of(name)));
        return JsonObject.builder().put("before", embedded(change.beforeJson())).put("after", embedded(change.afterJson()))
                .put("masked_fields", JsonArray.of(masked)).build();
    }

    /** 변경 전후는 JSON 글자로 들고 있다. 계약은 객체다 — 객체가 아니면(그럴 일이 없다) null로 둔다. */
    private static Json embedded(Optional<String> text) {
        if (text.isEmpty()) {
            return Json.ofNull();
        }
        try {
            Json parsed = Json.parse(text.get());
            return parsed instanceof JsonObject ? parsed : Json.ofNull();
        } catch (JsonParseException e) {
            return Json.ofNull();
        }
    }

    /** RFC 3339, 밀리초, UTC({@code Z}). */
    static String timestamp(Instant at) {
        return DateTimeFormatter.ISO_INSTANT.format(at.truncatedTo(ChronoUnit.MILLIS));
    }

    private static Json nullable(Optional<String> value) {
        return value.isPresent() ? Json.of(value.get()) : Json.ofNull();
    }

    /** 커서: {@code a1:<밀리초>:<순번>}을 base64url로. 클라이언트가 해석하지 않는다(common.yaml {@code Cursor}). */
    static String encodeCursor(AuditQuery.Position position) {
        String text = CURSOR_VERSION + ":" + position.occurredAt().toEpochMilli() + ":" + position.seq();
        return Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes(StandardCharsets.US_ASCII));
    }

    static AuditQuery.Position decodeCursor(String cursor) {
        try {
            if (cursor.length() > 128) {
                throw new BadRequest("커서가 이 서버의 것이 아니다");
            }
            String text = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.US_ASCII);
            String[] parts = text.split(":", -1);
            if (parts.length != 3 || !parts[0].equals(CURSOR_VERSION)) {
                throw new BadRequest("커서가 이 서버의 것이 아니다");
            }
            return new AuditQuery.Position(Instant.ofEpochMilli(Long.parseLong(parts[1])), Long.parseLong(parts[2]));
        } catch (IllegalArgumentException | java.time.DateTimeException e) {
            // NumberFormatException(IllegalArgumentException)·깨진 base64 — 모두 같은 400이다.
            throw new BadRequest("커서가 이 서버의 것이 아니다");
        }
    }

    private static Instant instant(String text, String name) {
        try {
            return OffsetDateTime.parse(text).toInstant();
        } catch (DateTimeParseException e) {
            throw new BadRequest(name + "는 RFC 3339 시각이다");
        }
    }

    private static int integer(String text, String name) {
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException e) {
            throw new BadRequest(name + "는 정수다");
        }
    }

    private static Optional<String> single(Map<String, List<String>> query, String name) {
        List<String> values = query.getOrDefault(name, List.of());
        if (values.size() > 1) {
            throw new BadRequest(name + "는 한 번만 준다");
        }
        return values.stream().findFirst();
    }

    private static String required(Optional<String> value, String name) {
        return value.filter(text -> !text.isEmpty()).orElseThrow(() -> new BadRequest(name + "가 필요하다"));
    }

    private static String requiredText(JsonObject body, String name) {
        return optionalText(body, name).orElseThrow(() -> new BadRequest(name + "가 필요하다(문자열)"));
    }

    private static Optional<String> optionalText(JsonObject body, String name) {
        Optional<Json> value = body.find(name);
        if (value.isEmpty()) {
            return Optional.empty();
        }
        if (!(value.get() instanceof JsonString text)) {
            throw new BadRequest(name + "는 문자열이다");
        }
        return Optional.of(text.value());
    }

    private static JsonObject object(String body) {
        try {
            if (Json.parse(body) instanceof JsonObject object) {
                return object;
            }
        } catch (JsonParseException e) {
            throw new BadRequest("본문이 JSON이 아니다");
        }
        throw new BadRequest("본문은 JSON 객체다");
    }

    /** 오류 문장에 넣는 사용자 글자는 짧게 자른다(로그·응답 위조를 줄인다). */
    private static String clip(String text) {
        String cut = text.length() > 64 ? text.substring(0, 64) : text;
        return cut.replaceAll("\\p{Cntrl}", "?");
    }

    private static ApiResponse accepted(Job job, String requestId) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("X-Request-Id", requestId);
        headers.put("Location", "/api/v1/jobs/" + job.id());
        return new ApiResponse(202, ApiResponse.JSON, headers, jobJson(job));
    }

    /** 작업 하나 → jobs.yaml {@code Job}. */
    static String jobJson(Job job) {
        JsonObject.Builder json = JsonObject.builder().put("id", job.id()).put("kind", job.kind())
                .put("state", job.state().wire()).put("created_at", job.createdAt().toString())
                // 아직 집어 가지 않은 작업은 저장소에서 0번째 시도다. 계약은 1부터(jobs.yaml attempt.minimum) — 첫 실행을 기다리는 것도
                // "첫 시도"로 보인다(실서버 응답 대조에서 찾았다, 작업 P4).
                .put("created_by", job.createdBy()).put("attempt", Math.max(1, job.attempt()))
                .put("started_at", job.startedAt().map(at -> Json.of(at.toString())).orElse(Json.ofNull()))
                .put("finished_at", job.finishedAt().map(at -> Json.of(at.toString())).orElse(Json.ofNull()));
        json.put("progress", job.progress().map(progress -> {
            JsonObject.Builder value = JsonObject.builder().put("done", progress.done()).put("unit", progress.unit().wire());
            progress.total().ifPresent(total -> value.put("total", total));
            return (Json) value.build();
        }).orElse(Json.ofNull()));
        json.put("error", job.error().map(error -> (Json) JsonObject.builder().put("code", error.code())
                .put("message", error.message()).build()).orElse(Json.ofNull()));
        Json result = Json.ofNull();
        if (job.resultJson().isPresent()) {
            try {
                result = Json.parse(job.resultJson().get());
            } catch (JsonParseException e) {
                // 결과는 이 서버의 핸들러가 쓴 JSON이다. 깨졌으면 숨기지 않고 비운다 — 작업 상태는 그대로 보인다.
                result = Json.ofNull();
            }
        }
        return json.put("result", result).build().toJson();
    }

    private static ApiResponse unavailable(String requestId, String detail) {
        return Problems.of(503, "urn:problem:common.service-unavailable", "하위 구성요소를 쓸 수 없다", detail, requestId);
    }

    private static ApiResponse notAllowed(String requestId) {
        return Problems.of(404, "urn:problem:common.not-found", "찾을 수 없다", "이 경로에 그 메서드가 없다", requestId);
    }

    /** 요청 모양이 틀렸다 → 400. 문장은 사용자에게 보인다(입력값을 그대로 되풀이하지 않는다). */
    static final class BadRequest extends RuntimeException {
        private static final long serialVersionUID = 1L;

        BadRequest(String message) {
            super(message, null, false, false);
        }
    }
}
