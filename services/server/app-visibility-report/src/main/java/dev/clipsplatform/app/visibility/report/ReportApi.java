package dev.clipsplatform.app.visibility.report;

// 보고서 API /api/v1/reports/* (spec/openapi/reports.yaml v0, report.md §4.8). HTTP 프레임워크를 모른다 — 바인딩은 bootstrap이 한다.
//
// 권한: 경로 필터가 계약의 x-permission으로 굵은 판정을 이미 했다(common.yaml §5 — 보기 view, 만들기·예약 change, 받기 export).
// 여기서는 읽기 관리자가 바꾸는 경로를 한 번 더 막는다(RP-D8 ② — 필터 설정이 틀려도 새지 않게).
// 감사(RP-D8 ①): 예약 만들기·바꾸기(전후)·지우기와 다시 보내기(받는 사람)를 변경과 같은 트랜잭션에 남긴다(ADR-0006).
// 입력은 적대적이다: 본문 모양을 닫힌 스키마로 보고(모르는 칸 거절), 길이·개수 상한, 주소 모양, ID 무늬를 본다.

import dev.clipsplatform.data.alerting.ChannelMail;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNull;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.json.JsonString;
import dev.clipsplatform.platform.audit.AuditActor;
import dev.clipsplatform.platform.audit.AuditEvent;
import dev.clipsplatform.platform.audit.AuditLog;
import dev.clipsplatform.platform.audit.AuditOutcome;
import dev.clipsplatform.platform.job.Job;
import dev.clipsplatform.platform.scheduler.Cadence;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 보고서 API. 스레드 안전하다(요청마다 상태를 만들지 않는다). */
public final class ReportApi {

    /** 이 API가 맡는 경로의 앞부분. */
    public static final String PREFIX = "/api/v1/reports/";

    /** 감사 동작(reports.yaml x-permission과 같은 문자열 — access.md §4.4.2). */
    static final String SCHEDULE_WRITE = "reports:schedule:write";
    static final String DELIVERY_SEND = "reports:delivery:send";

    /** 이력 목록 한 쪽(common.yaml Limit 기본 50, 상한 200 — 이 경로의 상한). */
    private static final int DEFAULT_LIMIT = 50;
    private static final int MAX_LIMIT = 200;
    private static final int MAX_NAME = 100;
    private static final int MAX_SCHEDULES_PER_TENANT = ReportStore.MAX_SCHEDULES;

    private static final Pattern ID = Pattern.compile("^[a-z0-9]{1,64}$");
    private static final Pattern TEMPLATE_ID = Pattern.compile("^[a-z][a-z0-9_]*(\\.[a-z0-9_]+)+$");
    private static final Pattern CHANNEL_ID = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,63}$");
    private static final Pattern TIME = Pattern.compile("^([01][0-9]|2[0-3]):[0-5][0-9]$");
    private static final Pattern RUN_PATH = Pattern.compile("^/api/v1/reports/runs/([^/]+)$");
    private static final Pattern FILE_PATH = Pattern.compile("^/api/v1/reports/runs/([^/]+)/files/([^/]+)$");
    private static final Pattern RUN_ACTION = Pattern.compile("^/api/v1/reports/runs/([^/]+)/(retry|deliveries)$");
    private static final Pattern SCHEDULE_PATH = Pattern.compile("^/api/v1/reports/schedules/([^/]+)$");
    private static final Pattern SCHEDULE_TEST = Pattern.compile("^/api/v1/reports/schedules/([^/]+)/test$");

    private static final Map<String, String> CONTENT_TYPES = Map.of("pdf", "application/pdf", "xlsx",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");

    private static final System.Logger LOG = System.getLogger(ReportApi.class.getName());

    /**
     * 응답. 파일 응답이면 {@code file}이 있고 본문은 비었다 — 바인딩이 파일을 그대로 흘려 보낸다.
     *
     * @param file 보낼 파일과 길이. JSON 응답이면 빈 값
     */
    public record Response(int status, String contentType, Map<String, String> headers, String body,
            Optional<Path> file, long fileLength) {

        public Response {
            headers = Map.copyOf(headers);
        }
    }

    /** 요청을 거절하는 이유(problem+json). */
    static final class Rejection extends Exception {
        private static final long serialVersionUID = 1L;
        final int status;
        final String type;
        final String title;
        final transient List<String[]> errors;

        Rejection(int status, String type, String title, String detail, List<String[]> errors) {
            super(detail, null, false, false);
            this.status = status;
            this.type = type;
            this.title = title;
            this.errors = List.copyOf(errors);
        }

        static Rejection badRequest(String detail) {
            return new Rejection(400, "common.bad-request", "요청이 틀렸다", detail, List.of());
        }

        static Rejection notFound(String detail) {
            return new Rejection(404, "common.not-found", "없다", detail, List.of());
        }

        static Rejection forbidden() {
            return new Rejection(403, "common.forbidden", "권한이 없다", "읽기 관리자는 보고서를 보기만 한다", List.of());
        }

        static Rejection runRejected(String pointer, String detail) {
            return new Rejection(422, "app.report.run-rejected", "보고서를 만들 수 없다", detail,
                    List.<String[]>of(new String[] {pointer, detail}));
        }

        static Rejection scheduleRejected(String pointer, String detail) {
            return new Rejection(422, "app.report.schedule-rejected", "예약을 저장할 수 없다", detail,
                    List.<String[]>of(new String[] {pointer, detail}));
        }
    }

    private final Reports reports;
    private final ReportStore store;
    private final ReportFiles files;
    private final ReportTemplates templates;
    private final ChannelMail mail;
    private final AuditLog audit;
    private final ReportSettings settings;
    private final java.time.Clock clock;
    private final SecureRandom random = new SecureRandom();
    private final java.util.concurrent.atomic.AtomicReference<UserNames> userNames =
            new java.util.concurrent.atomic.AtomicReference<>(UserNames.unknown());

    ReportApi(Reports reports, ReportStore store, ReportFiles files, ReportTemplates templates, ChannelMail mail,
            AuditLog audit, ReportSettings settings, java.time.Clock clock) {
        this.reports = reports;
        this.store = store;
        this.files = files;
        this.templates = templates;
        this.mail = mail;
        this.audit = audit;
        this.settings = settings;
        this.clock = clock;
    }

    /**
     * 만든 사람의 이름을 찾는 곳을 꽂는다(reports.yaml {@code trigger.user_name}). 조립이 계정 저장소로 한 번 부른다.
     */
    public void useUserNames(UserNames names) {
        userNames.set(java.util.Objects.requireNonNull(names, "names"));
    }

    /** 이 API의 경로인가. */
    public static boolean handles(String path) {
        return path.startsWith(PREFIX) || path.equals("/api/v1/reports");
    }

    /**
     * 요청 하나를 처리한다.
     *
     * @param query 질의 문자열(이미 풀었다 — 이름 → 값들)
     * @param requestId 요청 추적 ID. 없으면 만든다
     * @param body 요청 본문(UTF-8, 바인딩이 크기 상한을 이미 봤다)
     */
    public Response handle(String method, String path, Map<String, List<String>> query, Optional<String> requestId,
            String body, ReportActor actor) {
        String rid = requestId.filter(id -> id.matches("^[A-Za-z0-9._-]{1,128}$")).orElseGet(this::newRequestId);
        try {
            return route(method, path, query, rid, body, actor);
        } catch (Rejection e) {
            return problem(e, rid);
        } catch (ReportStorageException | dev.clipsplatform.platform.job.JobStorageException e) {
            LOG.log(System.Logger.Level.WARNING, "보고서 저장소를 쓸 수 없다: request_id={0} ({1})", rid,
                    e.getClass().getName());
            return problem(new Rejection(503, "common.service-unavailable", "하위 구성요소를 쓸 수 없다",
                    "보고서 저장소(PostgreSQL)를 쓸 수 없다", List.of()), rid);
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "보고서 API 내부 오류: request_id={0} ({1})", rid, e.getClass().getName());
            return problem(new Rejection(500, "common.internal-error", "내부 오류", "보고서 요청을 처리하지 못했다",
                    List.of()), rid);
        }
    }

    private Response route(String method, String path, Map<String, List<String>> query, String rid, String body,
            ReportActor actor) throws Rejection {
        Matcher m;
        if (path.equals("/api/v1/reports/runs")) {
            return switch (method) {
                case "GET" -> json(200, listRuns(actor, query), rid);
                case "POST" -> createRun(actor, body, rid);
                default -> methodNotAllowed(rid);
            };
        }
        if ((m = FILE_PATH.matcher(path)).matches()) {
            return "GET".equals(method) ? download(actor, id(m.group(1)), m.group(2), rid) : methodNotAllowed(rid);
        }
        if ((m = RUN_ACTION.matcher(path)).matches()) {
            if (!"POST".equals(method)) {
                return methodNotAllowed(rid);
            }
            return "retry".equals(m.group(2)) ? retry(actor, id(m.group(1)), rid)
                    : deliver(actor, id(m.group(1)), body, rid);
        }
        if ((m = RUN_PATH.matcher(path)).matches()) {
            return "GET".equals(method) ? json(200, runJson(run(actor, id(m.group(1)))), rid) : methodNotAllowed(rid);
        }
        if (path.equals("/api/v1/reports/schedules")) {
            return switch (method) {
                case "GET" -> json(200, listSchedules(actor), rid);
                case "POST" -> createSchedule(actor, body, rid);
                default -> methodNotAllowed(rid);
            };
        }
        if (path.equals("/api/v1/reports/schedule-tests")) {
            return "POST".equals(method) ? testUnsaved(actor, body, rid) : methodNotAllowed(rid);
        }
        if ((m = SCHEDULE_TEST.matcher(path)).matches()) {
            return "POST".equals(method) ? testSaved(actor, id(m.group(1)), rid) : methodNotAllowed(rid);
        }
        if ((m = SCHEDULE_PATH.matcher(path)).matches()) {
            String scheduleId = id(m.group(1));
            return switch (method) {
                case "GET" -> json(200, scheduleJson(schedule(actor, scheduleId)), rid);
                case "PUT" -> updateSchedule(actor, scheduleId, body, rid);
                case "DELETE" -> deleteSchedule(actor, scheduleId, rid);
                default -> methodNotAllowed(rid);
            };
        }
        throw Rejection.notFound("그런 경로가 없다");
    }

    // ------------------------------------------------------------------ 실행

    private Response createRun(ReportActor actor, String body, String rid) throws Rejection {
        requireChange(actor);
        JsonObject request = object(body, Set.of("template_id", "from", "to", "disabled_items", "formats"));
        ReportTemplates.Template template = template(actor, text(request, "template_id", "/template_id"), true);
        Instant from = instant(request, "from");
        Instant to = instant(request, "to");
        if (!to.isAfter(from)) {
            throw Rejection.runRejected("/to", "기간 끝이 시작보다 앞이거나 같다");
        }
        WidgetQuery.Range range = new WidgetQuery.Range(from, to);
        if (template.maxRange().filter(max -> Duration.between(from, to).compareTo(max) > 0).isPresent()) {
            throw Rejection.runRejected("/to", "기간이 템플릿 상한(" + template.maxRange().get().toDays() + "일)을 넘었다");
        }
        List<String> disabled = disabledItems(request, template, true);
        List<String> formats = formats(request, true);
        Reports.Created created = reports.createRun(actor.tenantId(), template, range, disabled, formats,
                ReportStore.MANUAL, Optional.empty(), Optional.of(actor.userId()), Optional.empty(), Optional.empty(),
                List.of(), actor.userId());
        return json(202, accepted(created.run(), created.job()), rid);
    }

    private Response retry(ReportActor actor, String runId, String rid) throws Rejection {
        requireChange(actor);
        ReportStore.Run old = run(actor, runId);
        if (!old.state().equals(ReportStore.FAILED) && !old.state().equals(ReportStore.SKIPPED)) {
            throw new Rejection(409, "app.report.not-retryable", "다시 시도할 수 없다", "실패·건너뜀인 실행만 다시 시도한다",
                    List.of());
        }
        ReportTemplates.Template template = reports.templateOrPlaceholder(actor.tenantId(), old.templateId());
        // 예약 실행이었으면 예약의 지금 받는 사람에게 보낸다(reports.yaml retryReportRun). 예약을 지웠으면 그 줄의 받는 사람.
        Optional<ReportStore.Schedule> schedule = old.scheduleId().flatMap(id -> store.findSchedule(actor.tenantId(), id));
        Optional<String> channel = schedule.map(ReportStore.Schedule::channelId).or(old::channelId);
        List<String> recipients = schedule.map(ReportStore.Schedule::recipients).orElse(old.recipients());
        Reports.Created created = reports.createRun(actor.tenantId(), template, new WidgetQuery.Range(old.from(),
                old.to()), old.disabledItems(), old.formats(), ReportStore.RETRY, old.scheduleId(),
                Optional.of(actor.userId()), Optional.of(old.id()), recipients.isEmpty() ? Optional.empty() : channel,
                channel.isEmpty() ? List.of() : recipients, actor.userId());
        return json(202, accepted(created.run(), created.job()), rid);
    }

    private Response deliver(ReportActor actor, String runId, String body, String rid) throws Rejection {
        requireChange(actor);
        ReportStore.Run run = run(actor, runId);
        JsonObject request = object(body, Set.of("channel_id", "recipients"));
        String channelId = channel(actor, request, "/channel_id");
        List<String> recipients = recipients(request);
        for (String format : run.formats()) {
            if (run.file(format).filter(file -> file.deletedAt().isEmpty()).isEmpty()) {
                throw new Rejection(410, "app.report.file-gone", "파일이 없다",
                        "보관 기간·영역 상한으로 지웠다 — 같은 조건으로 다시 만들 수 있다", List.of());
            }
        }
        if (run.files().isEmpty()) {
            throw new Rejection(410, "app.report.file-gone", "파일이 없다", "이 실행은 파일을 만들지 않았다", List.of());
        }
        Job job = reports.createDelivery(run, channelId, recipients, actor.userId());
        // 받는 사람이 감사에 남는다(RP-D8 — 보안 데이터를 밖으로 보내는 일).
        record(actor, DELIVERY_SEND, "report_run", run.id(), run.templateTitle(), Optional.empty(),
                Optional.of(JsonObject.builder().put("channel_id", channelId).put("recipients", Js.strings(recipients))
                        .put("job_id", job.id()).build().toJson()), rid);
        return json(202, accepted(run, job), rid);
    }

    private JsonObject listRuns(ReportActor actor, Map<String, List<String>> query) throws Rejection {
        Optional<String> scheduleId = single(query, "schedule_id");
        if (scheduleId.filter(value -> !ID.matcher(value).matches()).isPresent()) {
            throw Rejection.badRequest("schedule_id 모양이 틀렸다");
        }
        List<String> states = query.getOrDefault("state", List.of());
        Set<String> known = Set.of(ReportStore.PENDING, ReportStore.RUNNING, ReportStore.SUCCEEDED, ReportStore.PARTIAL,
                ReportStore.FAILED, ReportStore.SKIPPED);
        if (states.size() > known.size() || !known.containsAll(states)) {
            throw Rejection.badRequest("모르는 state 값이다");
        }
        int limit = single(query, "limit").map(value -> {
            try {
                return Integer.parseInt(value);
            } catch (NumberFormatException e) {
                return -1;
            }
        }).orElse(DEFAULT_LIMIT);
        if (limit < 1 || limit > MAX_LIMIT) {
            throw Rejection.badRequest("limit은 1~" + MAX_LIMIT + "다");
        }
        Optional<ReportStore.Cursor> cursor = single(query, "cursor").map(ReportApi::decodeCursor);
        if (cursor.isPresent() && cursor.get() == null) {
            throw Rejection.badRequest("cursor가 틀렸다");
        }
        List<ReportStore.Run> page = store.listRuns(actor.tenantId(), scheduleId, List.copyOf(new LinkedHashSet<>(states)),
                cursor, limit + 1);
        boolean more = page.size() > limit;
        List<ReportStore.Run> shown = more ? page.subList(0, limit) : page;
        Json next = more ? Json.of(encodeCursor(shown.get(shown.size() - 1))) : JsonNull.INSTANCE;
        return JsonObject.builder().put("runs", JsonArray.of(shown.stream().<Json>map(this::runJson).toList()))
                .put("page", JsonObject.builder().put("next_cursor", next).put("has_more", more).build()).build();
    }

    private Response download(ReportActor actor, String runId, String format, String rid) throws Rejection {
        // 받기는 export 분류다(필터가 막는다). 읽기 관리자는 받지 못한다(RP-D8 ②) — 여기서도 한 번 더.
        requireChange(actor);
        if (!ReportFiles.FORMATS.contains(format)) {
            throw Rejection.badRequest("형식은 pdf·xlsx다");
        }
        ReportStore.Run run = run(actor, runId);
        Optional<ReportStore.FileRef> file = run.file(format);
        if (file.isEmpty()) {
            throw Rejection.notFound("이 실행은 그 형식을 만들지 않았다");
        }
        Optional<Path> path = files.existing(actor.tenantId(), runId, format);
        if (file.get().deletedAt().isPresent() || path.isEmpty()) {
            throw new Rejection(410, "app.report.file-gone", "파일이 없다",
                    "보관 기간·영역 상한으로 지웠다 — 같은 조건으로 다시 만들 수 있다", List.of());
        }
        long length;
        try {
            length = Files.size(path.get());
        } catch (java.io.IOException e) {
            throw new Rejection(410, "app.report.file-gone", "파일이 없다", "파일을 읽을 수 없다", List.of());
        }
        String period = ReportPeriods.describe(new WidgetQuery.Range(run.from(), run.to()),
                java.time.ZoneId.of(run.timeZone())).replace(" ~ ", "_");
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("X-Request-Id", rid);
        headers.put("Content-Disposition", contentDisposition(run.templateTitle() + "_" + period, format));
        headers.put("X-Content-Type-Options", "nosniff");
        return new Response(200, CONTENT_TYPES.get(format), headers, "", path, length);
    }

    /**
     * RFC 6266·5987: ASCII 대체 이름 + UTF-8 이름. 경로 구분자·제어 문자·따옴표를 지운다(RP-N5).
     */
    static String contentDisposition(String name, String format) {
        StringBuilder clean = new StringBuilder();
        name.codePoints().forEach(cp -> {
            boolean bad = cp < 0x20 || cp == 0x7f || (cp >= 0x80 && cp < 0xa0) || cp == '/' || cp == '\\' || cp == '"'
                    || cp == ';' || cp == '%' || PlainTextCheck.invisible(cp);
            if (!bad && clean.length() < 150) {
                clean.appendCodePoint(cp);
            }
        });
        StringBuilder encoded = new StringBuilder();
        for (byte b : (clean + "." + format).getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '.' || c == '-'
                    || c == '_') {
                encoded.append((char) c);
            } else {
                encoded.append('%').append(String.format(java.util.Locale.ROOT, "%02X", c));
            }
        }
        return "attachment; filename=\"report." + format + "\"; filename*=UTF-8''" + encoded;
    }

    /** 양방향 제어 등 보이지 않는 글자(받는 쪽에서 이름을 속이는 데 쓰인다). */
    private static final class PlainTextCheck {
        static boolean invisible(int cp) {
            return cp == 0x2028 || cp == 0x2029 || (cp >= 0x202a && cp <= 0x202e) || (cp >= 0x2066 && cp <= 0x2069)
                    || cp == 0xfeff || cp == 0x200e || cp == 0x200f;
        }
    }

    // ------------------------------------------------------------------ 예약

    /** 검증을 마친 예약 내용. */
    private record Spec(String name, String templateId, List<String> disabledItems, Cadence cadence,
            List<String> formats, String channelId, List<String> recipients, boolean enabled) {
    }

    private Spec spec(ReportActor actor, String body) throws Rejection {
        JsonObject request = object(body, Set.of("name", "template_id", "disabled_items", "cadence", "formats",
                "channel_id", "recipients", "enabled"));
        String name = text(request, "name", "/name").strip();
        if (name.isEmpty() || name.length() > MAX_NAME || hasControl(name)) {
            throw Rejection.scheduleRejected("/name", "이름은 1~100자, 제어 문자 없이");
        }
        ReportTemplates.Template template = template(actor, text(request, "template_id", "/template_id"), false);
        List<String> disabled = disabledItems(request, template, false);
        Cadence cadence = cadence(request);
        List<String> formats = formats(request, false);
        String channelId = channel(actor, request, "/channel_id");
        List<String> recipients = recipients(request);
        boolean enabled = Js.bool(request, "enabled").orElseThrow(() -> Rejection.badRequest("enabled가 없다"));
        return new Spec(name, template.id(), disabled, cadence, formats, channelId, recipients, enabled);
    }

    private Cadence cadence(JsonObject request) throws Rejection {
        JsonObject cadence = Js.optionalObject(request, "cadence").orElseThrow(() -> Rejection.badRequest("cadence가 없다"));
        for (String name : cadence.names()) {
            if (!Set.of("kind", "time", "weekday", "day").contains(name)) {
                throw Rejection.badRequest("cadence에 모르는 칸: " + safe(name));
            }
        }
        String time = Js.text(cadence, "time").filter(text -> TIME.matcher(text).matches())
                .orElseThrow(() -> Rejection.scheduleRejected("/cadence/time", "시각은 HH:mm(24시간)"));
        LocalTime at = LocalTime.parse(time);
        String kind = Js.text(cadence, "kind").orElse("");
        boolean weekday = cadence.has("weekday");
        boolean day = cadence.has("day");
        return switch (kind) {
            case "daily" -> {
                if (weekday || day) {
                    throw Rejection.scheduleRejected("/cadence", "매일에는 weekday·day가 없다");
                }
                yield Cadence.daily(at);
            }
            case "weekly" -> {
                long value = Js.integer(cadence, "weekday").filter(n -> n >= 1 && n <= 7)
                        .orElseThrow(() -> Rejection.scheduleRejected("/cadence/weekday", "요일은 1(월)~7(일)"));
                if (day) {
                    throw Rejection.scheduleRejected("/cadence/day", "매주에는 day가 없다");
                }
                yield Cadence.weekly(DayOfWeek.of((int) value), at);
            }
            case "monthly" -> {
                if (weekday) {
                    throw Rejection.scheduleRejected("/cadence/weekday", "매월에는 weekday가 없다");
                }
                Optional<String> last = Js.text(cadence, "day").filter("last"::equals);
                Optional<Long> number = Js.integer(cadence, "day").filter(n -> n >= 1 && n <= Cadence.MAX_DAY_OF_MONTH);
                if (last.isEmpty() && number.isEmpty()) {
                    throw Rejection.scheduleRejected("/cadence/day", "날은 1~28 또는 last");
                }
                yield Cadence.monthly(last.isPresent() ? Cadence.LAST_DAY : number.get().intValue(), at);
            }
            default -> throw Rejection.scheduleRejected("/cadence/kind", "주기는 daily·weekly·monthly");
        };
    }

    private Response createSchedule(ReportActor actor, String body, String rid) throws Rejection {
        requireChange(actor);
        Spec spec = spec(actor, body);
        Instant now = clock.instant();
        ReportStore.Schedule schedule = new ReportStore.Schedule(store.newId(), actor.tenantId(), spec.name(),
                spec.templateId(), spec.disabledItems(), spec.cadence(), spec.formats(), spec.channelId(),
                spec.recipients(), spec.enabled(), actor.userId(), actor.displayName(), actor.email(),
                spec.enabled() ? Optional.of(spec.cadence().nextAfter(now, settings.zone())) : Optional.empty(),
                Optional.empty(), now, now);
        JsonObject after = scheduleJson(schedule);
        Boolean full = store.inTransaction("보고서 예약 만들기", tx -> {
            if (store.countSchedules(tx, actor.tenantId()) >= MAX_SCHEDULES_PER_TENANT) {
                return true;
            }
            store.insertSchedule(tx, schedule);
            auditInTransaction(tx, actor, SCHEDULE_WRITE, schedule, Optional.empty(), Optional.of(after), rid);
            return false;
        });
        if (full) {
            throw Rejection.scheduleRejected("", "예약은 테넌트마다 " + MAX_SCHEDULES_PER_TENANT + "개까지다");
        }
        return json(201, after, rid);
    }

    private Response updateSchedule(ReportActor actor, String scheduleId, String body, String rid) throws Rejection {
        requireChange(actor);
        Spec spec = spec(actor, body);
        Instant now = clock.instant();
        Optional<JsonObject> saved = store.inTransaction("보고서 예약 바꾸기", tx -> {
            Optional<ReportStore.Schedule> old = store.findSchedule(tx, actor.tenantId(), scheduleId, true);
            if (old.isEmpty()) {
                return Optional.<JsonObject>empty();
            }
            boolean timingChanged = !old.get().cadence().equals(spec.cadence()) || old.get().enabled() != spec.enabled()
                    || old.get().nextRunAt().isEmpty();
            // 주기·켜기를 바꾸면 다음 실행을 지금부터 다시 센다(reports.yaml updateReportSchedule). 그대로면 기다리던 시각을 지킨다.
            Optional<Instant> next = !spec.enabled() ? Optional.empty()
                    : timingChanged ? Optional.of(spec.cadence().nextAfter(now, settings.zone())) : old.get().nextRunAt();
            ReportStore.Schedule changed = new ReportStore.Schedule(scheduleId, actor.tenantId(), spec.name(),
                    spec.templateId(), spec.disabledItems(), spec.cadence(), spec.formats(), spec.channelId(),
                    spec.recipients(), spec.enabled(), old.get().ownerId(), old.get().ownerName(), old.get().ownerEmail(),
                    next, old.get().lastRunId(), old.get().createdAt(), now);
            store.updateSchedule(tx, changed);
            JsonObject after = scheduleJson(changed);
            auditInTransaction(tx, actor, SCHEDULE_WRITE, changed, Optional.of(scheduleJson(old.get())),
                    Optional.of(after), rid);
            return Optional.of(after);
        });
        return json(200, saved.orElseThrow(() -> Rejection.notFound("그런 예약이 없다")), rid);
    }

    private Response deleteSchedule(ReportActor actor, String scheduleId, String rid) throws Rejection {
        requireChange(actor);
        boolean deleted = store.inTransaction("보고서 예약 지우기", tx -> {
            Optional<ReportStore.Schedule> old = store.findSchedule(tx, actor.tenantId(), scheduleId, true);
            if (old.isEmpty()) {
                return false;
            }
            store.deleteSchedule(tx, actor.tenantId(), scheduleId);
            auditInTransaction(tx, actor, SCHEDULE_WRITE, old.get(), Optional.of(scheduleJson(old.get())),
                    Optional.empty(), rid);
            return true;
        });
        if (!deleted) {
            throw Rejection.notFound("그런 예약이 없다");
        }
        return new Response(204, "application/json", Map.of("X-Request-Id", rid), "", Optional.empty(), 0);
    }

    private Response testSaved(ReportActor actor, String scheduleId, String rid) throws Rejection {
        requireChange(actor);
        ReportStore.Schedule schedule = schedule(actor, scheduleId);
        return startTest(actor, new Spec(schedule.name(), schedule.templateId(), schedule.disabledItems(),
                schedule.cadence(), schedule.formats(), schedule.channelId(), schedule.recipients(), schedule.enabled()),
                Optional.of(scheduleId), rid);
    }

    private Response testUnsaved(ReportActor actor, String body, String rid) throws Rejection {
        requireChange(actor);
        return startTest(actor, spec(actor, body), Optional.empty(), rid);
    }

    /** 지금 기준 "지난 기간"으로 한 번(RP-R6). 예약 실행이 아니라 시험이다 — 다시 하기·소유자 메일이 없다. */
    private Response startTest(ReportActor actor, Spec spec, Optional<String> scheduleId, String rid) throws Rejection {
        ReportTemplates.Template template = template(actor, spec.templateId(), false);
        Instant now = clock.instant();
        Cadence.Period period = spec.cadence().previousPeriod(now, settings.zone());
        Reports.Created created = reports.createRun(actor.tenantId(), template, new WidgetQuery.Range(period.from(),
                period.to()), spec.disabledItems(), spec.formats(), ReportStore.TEST, scheduleId,
                Optional.of(actor.userId()), Optional.empty(), Optional.of(spec.channelId()), spec.recipients(),
                actor.userId());
        return json(202, accepted(created.run(), created.job()), rid);
    }

    private JsonObject listSchedules(ReportActor actor) {
        List<Json> items = new ArrayList<>();
        for (ReportStore.Schedule schedule : store.listSchedules(actor.tenantId())) {
            items.add(scheduleJson(schedule));
        }
        return JsonObject.builder().put("schedules", JsonArray.of(items)).build();
    }

    // ------------------------------------------------------------------ 응답 모양

    JsonObject scheduleJson(ReportStore.Schedule schedule) {
        Json lastRun = schedule.lastRunId().flatMap(id -> store.findRun(schedule.tenantId(), id)).<Json>map(run ->
                JsonObject.builder().put("id", run.id()).put("state", run.state())
                        .put("finished_at", Js.nullable(run.finishedAt().map(Instant::toString))).build())
                .orElse(JsonNull.INSTANCE);
        return JsonObject.builder()
                .put("id", schedule.id())
                .put("name", schedule.name())
                .put("template_id", schedule.templateId())
                .put("disabled_items", Js.strings(schedule.disabledItems()))
                .put("cadence", ReportStore.cadenceJson(schedule.cadence()))
                .put("formats", Js.strings(schedule.formats()))
                .put("channel_id", schedule.channelId())
                .put("recipients", Js.strings(schedule.recipients()))
                .put("enabled", schedule.enabled())
                .put("owner", JsonObject.builder().put("user_id", schedule.ownerId())
                        .put("display_name", Js.nullable(schedule.ownerName())).build())
                .put("time_zone", settings.zone().getId())
                .put("next_run_at", Js.nullable(schedule.nextRunAt().map(Instant::toString)))
                .put("last_run", lastRun)
                .put("created_at", schedule.createdAt().toString())
                .put("updated_at", schedule.updatedAt().toString())
                .build();
    }

    /** 이름을 못 찾아도 이력은 보인다 — 저장소 실패는 이름 없음으로 본다. */
    private Optional<String> userName(long tenantId, String userId) {
        try {
            return userNames.get().nameOf(tenantId, userId);
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "만든 사람 이름을 찾지 못했다: {0}", e.getClass().getName());
            return Optional.empty();
        }
    }

    JsonObject runJson(ReportStore.Run run) {
        List<Json> files = new ArrayList<>();
        for (ReportStore.FileRef file : run.files()) {
            files.add(JsonObject.builder().put("format", file.format()).put("size_bytes", file.sizeBytes())
                    .put("sha256", file.sha256()).put("available", file.deletedAt().isEmpty())
                    .put("deleted_at", Js.nullable(file.deletedAt().map(Instant::toString))).build());
        }
        List<Json> deliveries = new ArrayList<>();
        for (ReportStore.DeliveryRecord delivery : run.deliveries()) {
            deliveries.add(JsonObject.builder().put("recipient", delivery.recipient()).put("result", delivery.result())
                    .put("category", Js.nullable(delivery.category())).put("attached", delivery.attached())
                    .put("attempts", delivery.attempts()).put("at", delivery.at().toString()).build());
        }
        List<Json> errors = new ArrayList<>();
        for (ReportStore.ItemError error : run.itemErrors()) {
            errors.add(JsonObject.builder().put("widget_id", error.widgetId()).put("title", error.title())
                    .put("reason", error.reason()).build());
        }
        return JsonObject.builder()
                .put("id", run.id())
                .put("template", JsonObject.builder().put("id", run.templateId()).put("title", run.templateTitle())
                        .put("version", run.templateVersion()).build())
                .put("from", run.from().toString())
                .put("to", run.to().toString())
                .put("compare_from", run.compareFrom().toString())
                .put("compare_to", run.compareTo().toString())
                .put("time_zone", run.timeZone())
                .put("disabled_items", Js.strings(run.disabledItems()))
                .put("formats", Js.strings(run.formats()))
                .put("trigger", JsonObject.builder().put("kind", run.triggerKind())
                        .put("schedule_id", Js.nullable(run.scheduleId())).put("user_id", Js.nullable(run.userId()))
                        .put("user_name", Js.nullable(run.userId().flatMap(id -> userName(run.tenantId(), id))))
                        .put("retry_of", Js.nullable(run.retryOf())).build())
                .put("job_id", Js.nullable(run.jobId().filter(id -> !id.isEmpty())))
                .put("state", run.state())
                .put("reason", Js.nullable(run.reason()))
                .put("item_errors", JsonArray.of(errors))
                .put("created_at", run.createdAt().toString())
                .put("started_at", Js.nullable(run.startedAt().map(Instant::toString)))
                .put("finished_at", Js.nullable(run.finishedAt().map(Instant::toString)))
                .put("elapsed_ms", run.elapsedMs().<Json>map(Json::of).orElse(JsonNull.INSTANCE))
                .put("retry_at", Js.nullable(run.retryAt().map(Instant::toString)))
                .put("files", JsonArray.of(files))
                .put("deliveries", JsonArray.of(deliveries))
                .build();
    }

    private JsonObject accepted(ReportStore.Run run, Job job) {
        return JsonObject.builder().put("run", runJson(run)).put("job_id", job.id()).build();
    }

    // ------------------------------------------------------------------ 검증 도우미

    private static void requireChange(ReportActor actor) throws Rejection {
        if (!actor.canChange()) {
            throw Rejection.forbidden();
        }
    }

    private ReportStore.Run run(ReportActor actor, String runId) throws Rejection {
        return store.findRun(actor.tenantId(), runId).orElseThrow(() -> Rejection.notFound("그런 실행이 없다"));
    }

    private ReportStore.Schedule schedule(ReportActor actor, String scheduleId) throws Rejection {
        return store.findSchedule(actor.tenantId(), scheduleId).orElseThrow(() -> Rejection.notFound("그런 예약이 없다"));
    }

    private ReportTemplates.Template template(ReportActor actor, String id, boolean run) throws Rejection {
        if (!TEMPLATE_ID.matcher(id).matches() || id.length() > 128) {
            throw run ? Rejection.runRejected("/template_id", "템플릿 id 모양이 틀렸다")
                    : Rejection.scheduleRejected("/template_id", "템플릿 id 모양이 틀렸다");
        }
        Optional<ReportTemplates.Template> template = templates.find(id, actor.tenantId());
        if (template.isEmpty()) {
            throw run ? Rejection.runRejected("/template_id", "그런 보고서 템플릿이 없다")
                    : Rejection.scheduleRejected("/template_id", "그런 보고서 템플릿이 없다");
        }
        return template.get();
    }

    private static List<String> disabledItems(JsonObject request, ReportTemplates.Template template, boolean run)
            throws Rejection {
        List<Json> items = Js.array(request, "disabled_items");
        if (items.size() > 32) {
            throw Rejection.badRequest("disabled_items는 32개까지다");
        }
        List<String> out = new ArrayList<>();
        for (Json item : items) {
            if (!(item instanceof JsonString text) || !template.hasItem(text.value()) || out.contains(text.value())) {
                String detail = "템플릿에 없는 항목이거나 겹친다";
                throw run ? Rejection.runRejected("/disabled_items", detail)
                        : Rejection.scheduleRejected("/disabled_items", detail);
            }
            out.add(text.value());
        }
        return out;
    }

    private static List<String> formats(JsonObject request, boolean run) throws Rejection {
        List<Json> items = Js.array(request, "formats");
        List<String> out = new ArrayList<>();
        for (Json item : items) {
            if (!(item instanceof JsonString text) || !ReportFiles.FORMATS.contains(text.value())
                    || out.contains(text.value())) {
                throw Rejection.badRequest("formats는 pdf·xlsx 중 겹치지 않게");
            }
            out.add(text.value());
        }
        if (out.isEmpty()) {
            throw Rejection.badRequest("formats가 비었다");
        }
        return out;
    }

    private String channel(ReportActor actor, JsonObject request, String pointer) throws Rejection {
        String channelId = text(request, "channel_id", pointer);
        if (!CHANNEL_ID.matcher(channelId).matches()) {
            throw Rejection.scheduleRejected(pointer, "채널 id 모양이 틀렸다");
        }
        Optional<String> unusable = mail.unusable(actor.tenantId(), channelId);
        if (unusable.isPresent()) {
            throw Rejection.scheduleRejected(pointer, unusable.get()
                    + " — System › Alerts › 채널에서 메일 서버를 먼저 등록한다");
        }
        return channelId;
    }

    private static List<String> recipients(JsonObject request) throws Rejection {
        List<Json> items = Js.array(request, "recipients");
        if (items.isEmpty() || items.size() > ChannelMail.MAX_RECIPIENTS) {
            throw Rejection.scheduleRejected("/recipients", "받는 사람은 1~50개");
        }
        List<String> out = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            if (!(items.get(i) instanceof JsonString text) || !ChannelMail.isAddress(text.value())) {
                throw Rejection.scheduleRejected("/recipients/" + i, "메일 주소 모양이 틀렸다");
            }
            if (out.stream().anyMatch(text.value()::equalsIgnoreCase)) {
                throw Rejection.scheduleRejected("/recipients/" + i, "받는 사람이 겹친다");
            }
            out.add(text.value());
        }
        return out;
    }

    /** 닫힌 객체 본문(모르는 칸 거절 — additionalProperties: false). */
    private static JsonObject object(String body, Set<String> allowed) throws Rejection {
        Json json;
        try {
            json = Json.parse(body);
        } catch (JsonParseException e) {
            throw Rejection.badRequest("본문이 JSON이 아니다");
        }
        if (!(json instanceof JsonObject object)) {
            throw Rejection.badRequest("본문은 객체다");
        }
        for (String name : object.names()) {
            if (!allowed.contains(name)) {
                throw Rejection.badRequest("모르는 칸: " + safe(name));
            }
        }
        return object;
    }

    private static String text(JsonObject object, String name, String pointer) throws Rejection {
        return Js.text(object, name).orElseThrow(() -> Rejection.badRequest(pointer.substring(1) + " 글자가 없다"));
    }

    private static Instant instant(JsonObject request, String name) throws Rejection {
        String text = text(request, name, "/" + name);
        try {
            return java.time.OffsetDateTime.parse(text).toInstant();
        } catch (DateTimeParseException e) {
            throw Rejection.badRequest(name + "는 RFC 3339 시각이다");
        }
    }

    private static String id(String raw) throws Rejection {
        if (!ID.matcher(raw).matches()) {
            throw Rejection.notFound("그런 ID가 없다");
        }
        return raw;
    }

    private static Optional<String> single(Map<String, List<String>> query, String name) throws Rejection {
        List<String> values = query.getOrDefault(name, List.of());
        if (values.size() > 1) {
            throw Rejection.badRequest(name + "는 한 번만 준다");
        }
        return values.stream().findFirst();
    }

    static String encodeCursor(ReportStore.Run run) {
        long micros = run.createdAt().getEpochSecond() * 1_000_000L + run.createdAt().getNano() / 1_000;
        return Base64.getUrlEncoder().withoutPadding().encodeToString((micros + ":" + run.id())
                .getBytes(StandardCharsets.US_ASCII));
    }

    /** 틀린 커서면 null(호출자가 400으로 바꾼다). */
    static ReportStore.Cursor decodeCursor(String cursor) {
        try {
            if (cursor.length() > 200) {
                return null;
            }
            String text = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.US_ASCII);
            int colon = text.indexOf(':');
            String id = text.substring(colon + 1);
            if (colon < 1 || !ID.matcher(id).matches()) {
                return null;
            }
            long micros = Long.parseLong(text.substring(0, colon));
            return new ReportStore.Cursor(Instant.ofEpochSecond(Math.floorDiv(micros, 1_000_000L),
                    Math.floorMod(micros, 1_000_000L) * 1_000L), id);
        } catch (IllegalArgumentException | StringIndexOutOfBoundsException e) {
            return null;
        }
    }

    private static boolean hasControl(String text) {
        return text.codePoints().anyMatch(cp -> cp < 0x20 || cp == 0x7f || PlainTextCheck.invisible(cp));
    }

    /** 오류 메시지에 되돌려 줄 입력은 짧게·제어 문자 없이. */
    private static String safe(String text) {
        String clean = text.replaceAll("[\\p{Cntrl}]", "?");
        return clean.length() > 64 ? clean.substring(0, 64) + "…" : clean;
    }

    // ------------------------------------------------------------------ 감사

    private void auditInTransaction(java.sql.Connection tx, ReportActor actor, String action,
            ReportStore.Schedule schedule, Optional<JsonObject> before, Optional<JsonObject> after, String rid)
            throws SQLException {
        audit.recordInTransaction(tx, event(actor, action, "report_schedule", schedule.id(), schedule.name(),
                before.map(Json::toJson), after.map(Json::toJson), rid));
    }

    /** 바꾸지 않은 일(다시 보내기 — 작업을 만들었을 뿐)을 자기 트랜잭션으로 남긴다. */
    private void record(ReportActor actor, String action, String type, String id, String name, Optional<String> before,
            Optional<String> after, String rid) {
        audit.record(event(actor, action, type, id, name, before, after, rid));
    }

    private AuditEvent event(ReportActor actor, String action, String type, String id, String name,
            Optional<String> before, Optional<String> after, String rid) {
        Optional<AuditEvent.AuditChange> change = before.isEmpty() && after.isEmpty() ? Optional.empty()
                : Optional.of(new AuditEvent.AuditChange(before, after, List.of()));
        return new AuditEvent(audit.newEventId(), clock.instant(), AuditActor.user(actor.userId()), action,
                Optional.of(type), Optional.of(id), Optional.of(name), actor.tenantId(), OptionalLong.empty(),
                AuditOutcome.SUCCESS, Optional.empty(), change, Optional.of(rid), Optional.empty());
    }

    // ------------------------------------------------------------------ 응답

    private static Response json(int status, JsonObject body, String rid) {
        return new Response(status, "application/json", Map.of("X-Request-Id", rid), body.toJson(), Optional.empty(), 0);
    }

    private static Response methodNotAllowed(String rid) {
        // 등록부(common.yaml §1)에 405 유형이 없다 — 다른 API와 같게 "그런 경로가 없다"(404)로 답한다.
        return problem(Rejection.notFound("그런 경로·메서드가 없다"), rid);
    }

    private static Response problem(Rejection rejection, String rid) {
        JsonObject.Builder body = JsonObject.builder().put("type", "urn:problem:" + rejection.type)
                .put("title", rejection.title).put("status", rejection.status).put("detail", rejection.getMessage())
                .put("request_id", rid);
        if (!rejection.errors.isEmpty()) {
            List<Json> items = new ArrayList<>();
            for (String[] error : rejection.errors) {
                JsonObject.Builder entry = JsonObject.builder().put("reason", error[1]);
                if (!error[0].isEmpty()) {
                    entry.put("pointer", error[0]);
                }
                items.add(entry.build());
            }
            body.put("errors", JsonArray.of(items));
        }
        return new Response(rejection.status, "application/problem+json", Map.of("X-Request-Id", rid),
                body.build().toJson(), Optional.empty(), 0);
    }

    private String newRequestId() {
        byte[] bytes = new byte[12];
        random.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }
}
