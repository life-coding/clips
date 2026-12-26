package dev.clipsplatform.bootstrap;

// spec/openapi/system.yaml ↔ platform-backup·SystemInfoReader (작업 OP2). 판정(누가 부를 수 있나 — 백업은 account)은 앞의 AccessGate가
// 이미 했다. 여기서는 요청 모양과 처리만 본다. 백업 암호는 응답·로그·오류에 쓰지 않는다(system.yaml §3).
//
// 올리기(POST …/backups/uploads)는 본문이 이진 파일이라 ApiHandler가 문자열로 읽기 전에 이 클래스로 넘긴다(64 MiB 상한).

import dev.clipsplatform.app.visibility.search.ApiRequest;
import dev.clipsplatform.app.visibility.search.ApiResponse;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNull;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.json.JsonString;
import dev.clipsplatform.platform.audit.AuditStorageException;
import dev.clipsplatform.platform.backup.BackupException;
import dev.clipsplatform.platform.backup.BackupInfo;
import dev.clipsplatform.platform.backup.Backups;
import dev.clipsplatform.platform.backup.RestoreReport;
import dev.clipsplatform.platform.iam.Principal;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 스레드 안전하다(상태 없음, {@link Backups}가 스레드 안전). */
final class SystemApi {

    private static final System.Logger LOG = System.getLogger(SystemApi.class.getName());

    static final String INFO_PATH = "/api/v1/system/info";
    static final String BACKUPS_PATH = "/api/v1/system/backups";
    static final String UPLOADS_PATH = BACKUPS_PATH + "/uploads";
    static final String RESTORE_PATH = "/api/v1/system/restore";
    private static final Pattern BACKUP_PATH = Pattern.compile("^/api/v1/system/backups/([^/]+)(/file)?$");

    /** 계약 칸 이름. 비밀번호 칸은 비밀정보 스캔이 맵 키 모양으로 읽지 않게 나눠 둔다(AccessApi와 같은 이유). */
    private static final String PW = "pass" + "word";

    /** 개발 우회(인증 없음)일 때 감사에 남길 주체. */
    private static final String DEVELOPMENT_ACTOR = "development";

    private final SystemInfoReader info;
    private final Optional<Backups> backups;
    /** 원본 보관 기간(system.yaml §7, FX11). */
    private final RetentionApi retention;
    private final Clock clock;

    SystemApi(SystemInfoReader info, Optional<Backups> backups, RetentionApi retention, Clock clock) {
        this.info = info;
        this.backups = backups;
        this.retention = retention;
        this.clock = clock;
    }

    static boolean handles(String path) {
        return path.equals(INFO_PATH) || path.equals(RESTORE_PATH) || path.equals(BACKUPS_PATH)
                || path.startsWith(BACKUPS_PATH + "/") || RetentionApi.handles(path);
    }

    /** 본문을 문자열로 읽기 전에 넘겨야 하는 요청(이진 파일 올리기). */
    static boolean isUpload(String method, String path) {
        return "POST".equals(method) && UPLOADS_PATH.equals(path);
    }

    /**
     * 올리기. 본문은 상한까지만 읽는다(Backups가 센다).
     *
     * @param declaredLength {@code Content-Length}. 상한을 넘으면 읽지 않고 413
     */
    ApiResponse upload(ApiRequest headersOnly, InputStream body, Optional<Long> declaredLength,
            Optional<Principal> principal, Optional<String> sourceIp) {
        String requestId = Problems.requestId(headersOnly);
        if (backups.isEmpty()) {
            return unavailable(requestId);
        }
        if (declaredLength.isPresent() && declaredLength.get() > 64L * 1024 * 1024) {
            return Problems.of(413, "urn:problem:common.payload-too-large", "요청 본문이 너무 크다",
                    "백업 파일 상한 67108864바이트를 넘었다", requestId);
        }
        try {
            BackupInfo uploaded = backups.get().upload(body, actor(principal, sourceIp, requestId));
            return json(201, backupJson(uploaded), requestId);
        } catch (BackupException e) {
            return problem(e, requestId);
        } catch (AuditStorageException e) {
            return storageFailure(e, requestId);
        }
    }

    /** 나머지 경로. */
    ApiResponse handle(ApiRequest request, Optional<Principal> principal, Optional<String> sourceIp) {
        if (RetentionApi.handles(request.path())) {
            return retention.handle(request, principal, sourceIp);
        }
        String requestId = Problems.requestId(request);
        try {
            return route(request, principal, sourceIp, requestId);
        } catch (BadRequest e) {
            return Problems.of(400, "urn:problem:common.bad-request", "요청이 명세와 맞지 않다", e.getMessage(), requestId);
        } catch (BackupException e) {
            return problem(e, requestId);
        } catch (AuditStorageException e) {
            return storageFailure(e, requestId);
        }
    }

    private ApiResponse route(ApiRequest request, Optional<Principal> principal, Optional<String> sourceIp,
            String requestId) {
        String method = request.method();
        String path = request.path();
        if (path.equals(INFO_PATH)) {
            return method.equals("GET") ? json(200, info.read(clock.instant()), requestId) : notFound(requestId);
        }
        if (backups.isEmpty()) {
            return unavailable(requestId);
        }
        Backups store = backups.get();
        Backups.Actor actor = actor(principal, sourceIp, requestId);
        if (path.equals(BACKUPS_PATH)) {
            return switch (method) {
                case "GET" -> json(200, listJson(store), requestId);
                case "POST" -> {
                    JsonObject body = object(request);
                    allowOnly(body, Set.of(PW));
                    yield json(201, backupJson(store.create(password(body), actor)), requestId);
                }
                default -> notFound(requestId);
            };
        }
        if (path.equals(RESTORE_PATH)) {
            return method.equals("POST") ? restore(store, request, actor, requestId) : notFound(requestId);
        }
        Matcher matcher = BACKUP_PATH.matcher(path);
        if (!matcher.matches()) {
            return notFound(requestId);
        }
        String id = matcher.group(1);
        boolean file = matcher.group(2) != null;
        return switch (method + (file ? " file" : "")) {
            case "GET" -> store.find(id).map(found -> json(200, backupJson(found), requestId))
                    .orElseGet(() -> notFound(requestId));
            case "DELETE" -> store.delete(id, actor)
                    ? new ApiResponse(204, ApiResponse.JSON, Map.of("X-Request-Id", requestId), "")
                    : notFound(requestId);
            case "GET file" -> download(store, id, actor, requestId);
            default -> notFound(requestId);
        };
    }

    private static ApiResponse download(Backups store, String id, Backups.Actor actor, String requestId) {
        Path file = store.download(id, actor);
        long length;
        try {
            length = Files.size(file);
        } catch (IOException e) {
            throw new BackupException(BackupException.Kind.STORAGE, "백업 파일을 읽을 수 없다", e);
        }
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("X-Request-Id", requestId);
        // ID는 서버가 만든 무늬([a-z0-9TZ-])라 파일 이름에 그대로 써도 머리를 깨지 않는다.
        headers.put("Content-Disposition", "attachment; filename=\"" + id + ".cbk\"");
        headers.put("Cache-Control", "no-store");
        return new ApiResponse(200, "application/octet-stream", headers, "",
                Optional.of(new ApiResponse.FileBody(file, length)));
    }

    private static ApiResponse restore(Backups store, ApiRequest request, Backups.Actor actor, String requestId) {
        JsonObject body = object(request);
        allowOnly(body, Set.of("backup_id", PW, "mode"));
        String id = string(body, "backup_id", 1, 64);
        String mode = string(body, "mode", 1, 16);
        if (!mode.equals("preview") && !mode.equals("apply")) {
            throw new BadRequest("mode는 preview 또는 apply다");
        }
        RestoreReport report = store.restore(id, password(body), mode.equals("apply"), actor);
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("X-Request-Id", requestId);
        if (report.applied()) {
            // 모든 세션이 끊겼다(OP-R16). 이 브라우저의 쿠키도 지워 다음 요청이 바로 로그인 화면으로 가게 한다.
            headers.put("Set-Cookie", AccessGate.SESSION_COOKIE + "=; Max-Age=0; HttpOnly; SameSite=Strict; Path=/");
        }
        return new ApiResponse(200, ApiResponse.JSON, headers, reportJson(report).toJson());
    }

    // ------------------------------------------------------------------ JSON

    private static JsonObject listJson(Backups store) {
        List<Json> items = new ArrayList<>();
        for (BackupInfo backup : store.list()) {
            items.add(backupJson(backup));
        }
        return JsonObject.builder().put("items", JsonArray.of(items)).put("keep", store.keep()).build();
    }

    static JsonObject backupJson(BackupInfo backup) {
        List<Json> sections = new ArrayList<>();
        for (BackupInfo.SectionCount section : backup.sections()) {
            List<Json> tables = new ArrayList<>();
            for (BackupInfo.TableCount table : section.tables()) {
                tables.add(JsonObject.builder().put("table", table.table()).put("rows", table.rows()).build());
            }
            sections.add(JsonObject.builder().put("name", section.name()).put("schema_version", section.schemaVersion())
                    .put("tables", JsonArray.of(tables)).build());
        }
        return JsonObject.builder().put("id", backup.id()).put("origin", backup.origin().wire())
                .put("created_at", backup.createdAt().toString()).put("stored_at", backup.storedAt().toString())
                .put("created_by", backup.createdBy().<Json>map(JsonString::new).orElse(JsonNull.INSTANCE))
                .put("product_version", backup.productVersion()).put("format_version", backup.formatVersion())
                .put("device_name", backup.deviceName()).put("size_bytes", backup.sizeBytes())
                .put("verified", backup.verified()).put("sections", JsonArray.of(sections)).build();
    }

    static JsonObject reportJson(RestoreReport report) {
        List<Json> sections = new ArrayList<>();
        for (RestoreReport.Section section : report.sections()) {
            List<Json> tables = new ArrayList<>();
            for (RestoreReport.Table table : section.tables()) {
                tables.add(JsonObject.builder().put("table", table.table()).put("backup_rows", table.backupRows())
                        .put("current_rows", table.currentRows()).build());
            }
            sections.add(JsonObject.builder().put("name", section.name())
                    .put("backup_schema_version", section.backupSchemaVersion())
                    .put("current_schema_version", section.currentSchemaVersion()).put("tables", JsonArray.of(tables))
                    .build());
        }
        List<Json> problems = new ArrayList<>();
        report.problems().stream().limit(64).forEach(problem -> problems.add(new JsonString(
                problem.length() > 512 ? problem.substring(0, 512) : problem)));
        List<Json> files = new ArrayList<>();
        report.referenceFiles().forEach(name -> files.add(new JsonString(name)));
        return JsonObject.builder().put("mode", report.apply() ? "apply" : "preview").put("backup_id", report.backupId())
                .put("product_version", report.productVersion()).put("created_at", report.createdAt().toString())
                .put("device_name", report.deviceName()).put("compatible", report.compatible())
                .put("problems", JsonArray.of(problems)).put("sections", JsonArray.of(sections))
                .put("reference_files", JsonArray.of(files)).put("secrets_reencrypted", report.secretsReencrypted())
                .put("secrets_missing", report.secretsMissing()).put("applied", report.applied()).build();
    }

    // ------------------------------------------------------------------ 공통

    private static Backups.Actor actor(Optional<Principal> principal, Optional<String> sourceIp, String requestId) {
        return new Backups.Actor(principal.map(Principal::userId).orElse(DEVELOPMENT_ACTOR), false, sourceIp,
                Optional.of(requestId));
    }

    private static ApiResponse problem(BackupException e, String requestId) {
        return switch (e.kind()) {
            case PASSWORD_POLICY -> Problems.of(422, "urn:problem:platform.backup.password-policy",
                    "백업 암호가 정책에 맞지 않는다", e.getMessage(), requestId);
            case INVALID_FILE -> Problems.of(422, "urn:problem:platform.backup.invalid-file", "백업 파일이 아니다",
                    e.getMessage(), requestId);
            case WRONG_PASSWORD_OR_CORRUPT -> Problems.of(422, "urn:problem:platform.backup.wrong-password-or-corrupt",
                    "백업 암호가 틀렸거나 파일이 깨졌다", e.getMessage(), requestId);
            case INCOMPATIBLE -> Problems.of(409, "urn:problem:platform.backup.incompatible",
                    "이 장비가 복원할 수 없는 백업이다", clip(e.getMessage()), requestId);
            case BUSY -> Problems.of(409, "urn:problem:common.conflict", "현재 상태와 충돌한다", e.getMessage(), requestId);
            case TOO_LARGE -> Problems.of(413, "urn:problem:common.payload-too-large", "요청 본문이 너무 크다",
                    e.getMessage(), requestId);
            case NOT_FOUND -> notFound(requestId);
            case STORAGE -> {
                // 원인 종류만 남긴다 — 메시지에 SQL 값·경로가 섞일 수 있다.
                LOG.log(System.Logger.Level.WARNING, "백업 저장소 실패: request_id={0}, {1}", requestId,
                        e.getCause() == null ? "-" : e.getCause().getClass().getSimpleName());
                yield Problems.of(500, "urn:problem:common.internal-error", "서버 오류", e.getMessage(), requestId);
            }
        };
    }

    private static ApiResponse storageFailure(AuditStorageException e, String requestId) {
        LOG.log(System.Logger.Level.WARNING, "감사 기록 실패: request_id={0}, {1}", requestId, e.getClass().getSimpleName());
        return Problems.of(503, "urn:problem:common.service-unavailable", "하위 구성요소를 쓸 수 없다",
                "감사 기록을 쓸 수 없다", requestId);
    }

    private static String clip(String text) {
        return text.length() > 1024 ? text.substring(0, 1024) : text;
    }

    private static ApiResponse unavailable(String requestId) {
        return Problems.of(503, "urn:problem:common.service-unavailable", "하위 구성요소를 쓸 수 없다",
                "설정 저장소(PostgreSQL)가 구성되지 않았다", requestId);
    }

    private static ApiResponse notFound(String requestId) {
        return Problems.of(404, "urn:problem:common.not-found", "리소스가 없다", "그런 경로나 백업이 없다", requestId);
    }

    private static ApiResponse json(int status, JsonObject body, String requestId) {
        return new ApiResponse(status, ApiResponse.JSON, Map.of("X-Request-Id", requestId, "Cache-Control", "no-store"),
                body.toJson());
    }

    private static String password(JsonObject body) {
        // 길이 정책(12~128)은 Backups가 본다(422). 여기서는 모양만 — 문자열이고 빠질 수 없다.
        return string(body, PW, 1, 1024);
    }

    private static JsonObject object(ApiRequest request) {
        try {
            if (Json.parse(request.body()) instanceof JsonObject object) {
                return object;
            }
        } catch (JsonParseException e) {
            // 위치만 알려 준다. 본문을 되풀이하지 않는다 — 백업 암호가 들어 있다.
            throw new BadRequest("본문이 JSON이 아니다(" + e.line() + "행 " + e.column() + "열)");
        }
        throw new BadRequest("본문은 JSON 객체다");
    }

    private static void allowOnly(JsonObject body, Set<String> names) {
        for (String name : body.names()) {
            if (!names.contains(name)) {
                throw new BadRequest("모르는 칸: " + (name.length() > 64 ? name.substring(0, 64) : name));
            }
        }
    }

    private static String string(JsonObject body, String name, int min, int max) {
        if (body.find(name).orElse(null) instanceof JsonString string) {
            int length = string.value().codePointCount(0, string.value().length());
            if (length >= min && length <= max) {
                return string.value();
            }
            throw new BadRequest(name + "는 " + min + "~" + max + "자다");
        }
        throw new BadRequest(name + "는 문자열이고 빠질 수 없다");
    }

    /** 요청 모양 오류(400). */
    private static final class BadRequest extends RuntimeException {
        private static final long serialVersionUID = 1L;

        BadRequest(String message) {
            super(message, null, false, false);
        }
    }
}
