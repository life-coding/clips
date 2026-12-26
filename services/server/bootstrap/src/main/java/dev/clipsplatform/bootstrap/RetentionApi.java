package dev.clipsplatform.bootstrap;

// spec/openapi/system.yaml §7 원본 보관 기간 ↔ LogRetention (작업 FX11, mvp-goals ST-G3). 판정(바꾸기·미리 보기는 account)은 앞의
// AccessGate가 이미 했다. 여기서는 요청 모양, 감사, 응답 모양만 본다.
//
// 감사를 **먼저** 쓰고 적용한다: 보관 기간을 줄이면 로그가 지워져 되돌릴 수 없다 — 감사 없이 지우는 일이 없어야 한다(AC-D13과 같은
// 뜻). 감사를 쓰지 못하면 503이고 아무것도 바꾸지 않는다. 적용하다 실패하면 실패도 감사에 남긴다(적용한 묶음까지는 바뀌었다).
// 감사 아웃박스가 없는 구성(설정 저장소 없음)에서는 바꾸기를 받지 않는다 — 보기만 된다.

import dev.clipsplatform.app.visibility.search.ApiRequest;
import dev.clipsplatform.app.visibility.search.ApiResponse;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonBool;
import dev.clipsplatform.data.query.json.JsonNull;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.store.clickhouse.retention.LogRetention;
import dev.clipsplatform.platform.audit.AuditActor;
import dev.clipsplatform.platform.audit.AuditEvent;
import dev.clipsplatform.platform.audit.AuditLog;
import dev.clipsplatform.platform.audit.AuditOutcome;
import dev.clipsplatform.platform.audit.AuditStorageException;
import dev.clipsplatform.platform.iam.Principal;
import java.io.IOException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

/** 스레드 안전하다(상태 없음 — 바꾸기의 "한 번에 하나"는 LogRetention이 지킨다). */
final class RetentionApi {

    static final String PATH = "/api/v1/system/retention";
    static final String PREVIEW_PATH = PATH + "/preview";

    /** 감사 동작 = 경로 계약의 x-permission(ADR-0003 — 권한과 감사가 어긋나지 않게). */
    static final String ACTION = "data:retention:write";
    private static final String RESOURCE_TYPE = "log_retention";
    private static final String RESOURCE_ID = "logs";
    /** 묶음 수 상한(system.yaml RetentionUpdate.logs maxProperties). */
    private static final int MAX_GROUPS = 64;
    /** 개발 우회(인증 없음)일 때 감사에 남길 주체(SystemApi와 같다). */
    private static final String DEVELOPMENT_ACTOR = "development";

    private static final System.Logger LOG = System.getLogger(RetentionApi.class.getName());

    /** 감사 쓰기. 운영은 감사 아웃박스(AuditLog — 같은 PostgreSQL)이고, 시험은 목록에 모은다. */
    interface AuditSink {
        String newEventId();

        /** @throws AuditStorageException 쓰지 못했다 */
        void record(AuditEvent event);

        static AuditSink of(AuditLog log) {
            return new AuditSink() {
                @Override
                public String newEventId() {
                    return log.newEventId();
                }

                @Override
                public void record(AuditEvent event) {
                    log.record(event);
                }
            };
        }
    }

    private final Optional<LogRetention> retention;
    private final Optional<AuditSink> audit;
    private final Clock clock;

    /**
     * @param retention 저장소가 ClickHouse가 아니면 빈 값 — 경로가 503이다
     * @param audit 감사 아웃박스. 없으면 바꾸기·미리 보기가 503이다(보기는 된다)
     */
    RetentionApi(Optional<LogRetention> retention, Optional<AuditSink> audit, Clock clock) {
        this.retention = retention;
        this.audit = audit;
        this.clock = clock;
    }

    static boolean handles(String path) {
        return path.equals(PATH) || path.equals(PREVIEW_PATH);
    }

    ApiResponse handle(ApiRequest request, Optional<Principal> principal, Optional<String> sourceIp) {
        String requestId = Problems.requestId(request);
        String key = request.method() + " " + request.path();
        if (!key.equals("GET " + PATH) && !key.equals("PUT " + PATH) && !key.equals("POST " + PREVIEW_PATH)) {
            return Problems.of(404, "urn:problem:common.not-found", "리소스가 없다", "그런 경로가 없다", requestId);
        }
        if (retention.isEmpty()) {
            return unavailable("원본 보관 기간은 ClickHouse 저장소에서만 바꾼다", requestId);
        }
        LogRetention logs = retention.get();
        try {
            if (key.startsWith("GET ")) {
                return json(200, settingsJson(logs.snapshot(), clock.instant()), requestId);
            }
            if (audit.isEmpty()) {
                return unavailable("감사 기록을 쓸 수 없어 보관 기간을 바꾸지 않는다(설정 저장소가 없다)", requestId);
            }
            Update update = parse(request);
            if (key.startsWith("POST ")) {
                return json(200, previewJson(logs.preview(update.logs())), requestId);
            }
            return update(logs, update, principal, sourceIp, requestId);
        } catch (BadRequest e) {
            return Problems.of(400, "urn:problem:common.bad-request", "요청이 명세와 맞지 않다", e.getMessage(), requestId);
        } catch (LogRetention.Rejected e) {
            return rejected(e, requestId);
        } catch (LogRetention.Busy e) {
            return Problems.of(409, "urn:problem:common.conflict", "현재 상태와 충돌한다", e.getMessage(), requestId);
        } catch (IOException e) {
            // 원인 메시지에 접속 정보가 섞일 수 있어 종류만 남긴다(coding-rules §3.4).
            LOG.log(System.Logger.Level.WARNING, "원본 보관 기간을 읽지 못했다: request_id={0}, {1}", requestId,
                    e.getClass().getName());
            return unavailable("저장소에 묻지 못했다. 잠시 뒤 다시 부른다", requestId);
        }
    }

    private ApiResponse update(LogRetention logs, Update update, Optional<Principal> principal, Optional<String> sourceIp,
            String requestId) throws IOException {
        AuditSink outbox = audit.orElseThrow();
        AuditActor actor = new AuditActor(AuditActor.Type.USER,
                principal.map(Principal::userId).orElse(DEVELOPMENT_ACTOR), Optional.empty(), sourceIp, Optional.empty());
        long tenantId = principal.map(Principal::tenantId).orElse(0L);
        try {
            logs.update(update.logs(), update.confirmDelete(), preview -> outbox.record(
                    event(outbox, actor, tenantId, preview, AuditOutcome.SUCCESS, Optional.empty(), requestId)));
        } catch (LogRetention.ConfirmRequired e) {
            LogRetention.Preview preview = e.preview();
            return Problems.of(409, "urn:problem:data.retention.confirm-required", "지울 날이 있어 확인이 필요하다",
                    "줄이면 " + preview.deleteDays() + "일치(" + preview.deleteBytes() + "바이트, " + preview.deleteRows()
                            + "행)를 지운다. 지울 양을 확인하고 confirm_delete를 참으로 다시 보낸다", requestId);
        } catch (AuditStorageException e) {
            LOG.log(System.Logger.Level.WARNING, "감사 기록 실패 — 보관 기간을 바꾸지 않았다: request_id={0}, {1}", requestId,
                    e.getClass().getSimpleName());
            return unavailable("감사 기록을 쓸 수 없어 보관 기간을 바꾸지 않았다", requestId);
        } catch (LogRetention.ApplyFailed e) {
            String reason = e.failedGroup() + " 적용 실패 — 앞서 적용한 묶음: "
                    + String.join(",", e.applied().stream().map(LogRetention.Change::group).toList());
            LOG.log(System.Logger.Level.ERROR, "원본 보관 기간을 적용하다 실패했다: request_id={0}, {1}, {2}", requestId,
                    reason, e.getCause() == null ? "-" : e.getCause().getClass().getName());
            try {
                outbox.record(event(outbox, actor, tenantId,
                        new LogRetention.Preview(clock.instant().atOffset(java.time.ZoneOffset.UTC).toLocalDate(),
                                e.applied()), AuditOutcome.FAILURE, Optional.of(reason), requestId));
            } catch (AuditStorageException auditFailure) {
                LOG.log(System.Logger.Level.ERROR, "보관 기간 적용 실패를 감사에 남기지 못했다: request_id={0}", requestId);
            }
            return Problems.of(500, "urn:problem:common.internal-error", "서버 오류",
                    "일부 묶음만 바뀌었을 수 있다. 지금 값을 다시 읽는다", requestId);
        }
        return json(200, settingsJson(logs.snapshot(), clock.instant()), requestId);
    }

    /** 감사 한 건. 변경 전후 = 묶음 → 일수, 뒤에는 확인한 지울 양을 함께 둔다. */
    private AuditEvent event(AuditSink outbox, AuditActor actor, long tenantId, LogRetention.Preview preview,
            AuditOutcome outcome, Optional<String> reason, String requestId) {
        JsonObject.Builder before = JsonObject.builder();
        JsonObject.Builder after = JsonObject.builder();
        for (LogRetention.Change change : preview.changes()) {
            before.put(change.group(), change.fromDays().isPresent()
                    ? Json.of(change.fromDays().getAsInt()) : JsonNull.INSTANCE);
            after.put(change.group(), change.toDays());
        }
        JsonObject afterJson = JsonObject.builder().put("logs", after.build())
                .put("delete_days", preview.deleteDays()).put("delete_bytes", preview.deleteBytes())
                .put("delete_rows", preview.deleteRows()).build();
        JsonObject beforeJson = JsonObject.builder().put("logs", before.build()).build();
        return new AuditEvent(outbox.newEventId(), clock.instant(), actor, ACTION, Optional.of(RESOURCE_TYPE),
                Optional.of(RESOURCE_ID), Optional.of("원본 보관 기간"), tenantId, OptionalLong.empty(), outcome, reason,
                Optional.of(new AuditEvent.AuditChange(Optional.of(beforeJson.toJson()), Optional.of(afterJson.toJson()),
                        List.of())),
                Optional.of(requestId), Optional.empty());
    }

    // ------------------------------------------------------------------ JSON

    static JsonObject settingsJson(LogRetention.Snapshot snapshot, java.time.Instant measuredAt) {
        List<Json> logs = new ArrayList<>();
        for (LogRetention.Group group : snapshot.logs()) {
            OptionalLong retained = group.retainedDays(snapshot.today());
            logs.add(JsonObject.builder().put("group", group.group()).put("table", group.table())
                    .put("retention_days", group.retentionDays().isPresent()
                            ? Json.of(group.retentionDays().getAsInt()) : JsonNull.INSTANCE)
                    .put("default_days", group.defaultDays())
                    .put("oldest_day", group.oldestDay().<Json>map(day -> Json.of(day.toString())).orElse(JsonNull.INSTANCE))
                    .put("retained_days", retained.isPresent() ? Json.of(retained.getAsLong()) : JsonNull.INSTANCE)
                    .put("bytes", group.bytes()).put("rows", group.rows()).build());
        }
        List<Json> rollups = new ArrayList<>();
        for (LogRetention.Rollup rollup : snapshot.rollups()) {
            rollups.add(JsonObject.builder().put("interval", rollup.interval())
                    .put("tables", JsonArray.of(rollup.tables().stream().map(Json::of).toList()))
                    .put("retention_days", rollup.retentionDays()).build());
        }
        return JsonObject.builder().put("measured_at", measuredAt.toString())
                .put("today", snapshot.today().toString()).put("min_days", LogRetention.MIN_DAYS)
                .put("max_days", LogRetention.MAX_DAYS).put("logs", JsonArray.of(logs))
                .put("rollups", JsonArray.of(rollups)).build();
    }

    static JsonObject previewJson(LogRetention.Preview preview) {
        List<Json> changes = new ArrayList<>();
        for (LogRetention.Change change : preview.changes()) {
            changes.add(JsonObject.builder().put("group", change.group())
                    .put("from_days", change.fromDays().isPresent()
                            ? Json.of(change.fromDays().getAsInt()) : JsonNull.INSTANCE)
                    .put("to_days", change.toDays()).put("keep_from_day", change.keepFromDay().toString())
                    .put("delete_days", change.deleteDays()).put("delete_bytes", change.deleteBytes())
                    .put("delete_rows", change.deleteRows()).build());
        }
        return JsonObject.builder().put("today", preview.today().toString()).put("changes", JsonArray.of(changes))
                .put("delete_bytes", preview.deleteBytes()).put("delete_rows", preview.deleteRows()).build();
    }

    // ------------------------------------------------------------------ 요청

    /** 요청 본문(RetentionUpdate). */
    record Update(Map<String, Integer> logs, boolean confirmDelete) {
    }

    /**
     * 본문 모양만 본다. 묶음 이름·범위는 LogRetention이 본다(422).
     *
     * @throws BadRequest 모양이 틀렸다
     */
    static Update parse(ApiRequest request) {
        Json parsed;
        try {
            parsed = Json.parse(request.body());
        } catch (JsonParseException e) {
            throw new BadRequest("본문이 JSON이 아니다(" + e.line() + "행 " + e.column() + "열)");
        }
        if (!(parsed instanceof JsonObject body)) {
            throw new BadRequest("본문은 JSON 객체다");
        }
        for (String name : body.names()) {
            if (!Set.of("logs", "confirm_delete").contains(name)) {
                throw new BadRequest("모르는 칸: " + clip(name));
            }
        }
        if (!(body.find("logs").orElse(null) instanceof JsonObject logs)) {
            throw new BadRequest("logs는 객체이고 빠질 수 없다");
        }
        if (logs.names().size() > MAX_GROUPS) {
            throw new BadRequest("logs는 묶음 " + MAX_GROUPS + "개까지다");
        }
        Map<String, Integer> days = new LinkedHashMap<>();
        for (String group : logs.names()) {
            if (!(logs.find(group).orElse(null) instanceof JsonNumber number) || !number.integral()) {
                throw new BadRequest("logs." + clip(group) + "는 정수다");
            }
            long value = number.longValue();
            // 범위 검사는 422로 하지만 int를 넘는 값은 여기서 막는다(조용히 잘리지 않게).
            days.put(group, value < Integer.MIN_VALUE || value > Integer.MAX_VALUE ? -1 : (int) value);
        }
        boolean confirm = false;
        Optional<Json> flag = body.find("confirm_delete");
        if (flag.isPresent()) {
            if (!(flag.get() instanceof JsonBool bool)) {
                throw new BadRequest("confirm_delete는 참·거짓이다");
            }
            confirm = bool.value();
        }
        return new Update(days, confirm);
    }

    // ------------------------------------------------------------------ 공통

    private static ApiResponse rejected(LogRetention.Rejected e, String requestId) {
        List<Json> errors = new ArrayList<>();
        e.fields().forEach((field, reason) -> errors.add(JsonObject.builder().put("field", "logs." + clip(field))
                .put("reason", reason).build()));
        JsonObject body = JsonObject.builder().put("type", "urn:problem:data.retention.rejected")
                .put("title", "보관 기간을 바꿀 수 없다").put("status", 422)
                .put("detail", "모르는 묶음이거나 범위(" + LogRetention.MIN_DAYS + "~" + LogRetention.MAX_DAYS + "일) 밖이다")
                .put("request_id", requestId).put("errors", JsonArray.of(errors)).build();
        return new ApiResponse(422, ApiResponse.PROBLEM_JSON, Map.of("X-Request-Id", requestId), body.toJson());
    }

    private static ApiResponse unavailable(String detail, String requestId) {
        return Problems.of(503, "urn:problem:common.service-unavailable", "하위 구성요소를 쓸 수 없다", detail, requestId);
    }

    private static ApiResponse json(int status, JsonObject body, String requestId) {
        return new ApiResponse(status, ApiResponse.JSON, Map.of("X-Request-Id", requestId, "Cache-Control", "no-store"),
                body.toJson());
    }

    private static String clip(String text) {
        return text.length() > 64 ? text.substring(0, 64) : text;
    }

    /** 요청 모양 오류(400). */
    static final class BadRequest extends RuntimeException {
        private static final long serialVersionUID = 1L;

        BadRequest(String message) {
            super(message, null, false, false);
        }
    }
}
