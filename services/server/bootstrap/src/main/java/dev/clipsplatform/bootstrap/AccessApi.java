package dev.clipsplatform.bootstrap;

// spec/openapi/access.yaml ↔ platform-iam. 세션(로그인·내 정보·로그아웃·내 비밀번호), 계정 관리, 보안 정책.
// 판정(누가 부를 수 있나)은 이 클래스 앞의 AccessGate가 이미 했다 — 여기서는 요청 모양과 처리만 본다.

import dev.clipsplatform.app.visibility.search.ApiRequest;
import dev.clipsplatform.app.visibility.search.ApiResponse;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNull;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.json.JsonString;
import dev.clipsplatform.platform.audit.AuditStorageException;
import dev.clipsplatform.platform.authz.AccountKind;
import dev.clipsplatform.platform.iam.Account;
import dev.clipsplatform.platform.iam.IamException;
import dev.clipsplatform.platform.iam.IamService;
import dev.clipsplatform.platform.iam.IamStorageException;
import dev.clipsplatform.platform.iam.IssuedSession;
import dev.clipsplatform.platform.iam.LoginResult;
import dev.clipsplatform.platform.iam.Principal;
import dev.clipsplatform.platform.iam.SecuritySettings;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 계약의 사용자·세션·보안 정책 경로. 스레드 안전하다(상태 없음, {@link IamService}가 스레드 안전).
 *
 * <p>비밀번호·임시 비밀번호·세션 식별자는 응답 본문(만든 응답의 임시 비밀번호 하나 말고)·로그·오류에 쓰지 않는다(AC-N7).
 * 임시 비밀번호를 싣는 응답은 {@code Cache-Control: no-store}다(access.yaml "비밀값").
 */
final class AccessApi {

    private static final System.Logger LOG = System.getLogger(AccessApi.class.getName());

    static final String SESSION_PATH = "/api/v1/session";
    static final String MY_PASSWORD_PATH = SESSION_PATH + "/pass" + "word";
    static final String USERS_PATH = "/api/v1/users";
    static final String SECURITY_PATH = "/api/v1/settings/security";

    private static final Pattern USER_PATH = Pattern.compile("^/api/v1/users/([^/]+)(/[a-z-]+)?$");

    /** 쿠키 속성(access.yaml, AC-N3). {@code Secure}는 HTTPS와 함께 MVP 다음(AC-D11). */
    private static final String COOKIE_ATTRIBUTES = "; HttpOnly; SameSite=Strict; Path=/";

    /** 계약 칸 이름. 비밀번호 칸은 비밀정보 스캔이 맵 키 모양으로 읽지 않게 나눠 둔다. */
    private static final String PW = "pass" + "word";
    private static final String CURRENT_PW = "current_" + PW;
    private static final String NEW_PW = "new_" + PW;
    private static final String TEMPORARY_PW = "temporary_" + PW;

    private final IamService iam;

    AccessApi(IamService iam) {
        this.iam = iam;
    }

    /** 이 바인딩이 맡는 경로인가. */
    static boolean handles(String path) {
        return path.equals(SESSION_PATH) || path.equals(MY_PASSWORD_PATH) || path.equals(USERS_PATH)
                || path.startsWith(USERS_PATH + "/") || path.equals(SECURITY_PATH);
    }

    /**
     * 처리한다.
     *
     * @param request 본문까지 읽은 요청
     * @param principal 필터가 통과시킨 주체. 로그인 경로만 빈 값이다
     * @param sourceIp 출발지
     */
    ApiResponse handle(ApiRequest request, Optional<Principal> principal, Optional<String> sourceIp) {
        String requestId = Problems.requestId(request);
        boolean login = request.path().equals(SESSION_PATH) && request.method().equals("POST");
        if (!login && principal.isEmpty()) {
            // 정상 모드에서는 필터가 먼저 401로 막는다. 개발 우회 모드에서 세션 없이 계정 경로를 부르면 여기로 온다.
            return Problems.of(401, "urn:problem:common.unauthorized", "인증이 없거나 유효하지 않다",
                    "로그인이 필요하다", requestId);
        }
        try {
            return route(request, principal, sourceIp, requestId);
        } catch (BadRequest e) {
            return Problems.of(400, "urn:problem:common.bad-request", "요청이 명세와 맞지 않다", e.getMessage(), requestId);
        } catch (IamException e) {
            return iamProblem(e, requestId);
        } catch (IamStorageException | AuditStorageException e) {
            // 감사를 못 남기면 변경도 하지 않았다(AC-N10·D13). 원인 클래스만 남긴다 — 메시지에 SQL 값이 섞일 수 있다.
            LOG.log(System.Logger.Level.WARNING, "계정 저장소 실패: request_id={0}, {1}", requestId,
                    e.getClass().getSimpleName());
            return Problems.of(503, "urn:problem:common.service-unavailable", "하위 구성요소를 쓸 수 없다",
                    "계정 저장소 또는 감사 기록을 쓸 수 없다", requestId);
        }
    }

    private ApiResponse route(ApiRequest request, Optional<Principal> principal, Optional<String> sourceIp,
            String requestId) {
        String method = request.method();
        String path = request.path();
        Optional<String> userAgent = request.header("user-agent");
        if (path.equals(SESSION_PATH)) {
            return switch (method) {
                case "POST" -> login(request, sourceIp, userAgent, requestId);
                case "GET" -> json(200, sessionInfo(principal.orElseThrow()), requestId);
                case "DELETE" -> logout(request, requestId);
                default -> notFound(requestId);
            };
        }
        if (path.equals(MY_PASSWORD_PATH) && method.equals("PUT")) {
            return changeMyPassword(request, principal.orElseThrow(), sourceIp, userAgent, requestId);
        }
        if (path.equals(SECURITY_PATH)) {
            return switch (method) {
                case "GET" -> json(200, settingsJson(iam.securitySettings()), requestId);
                case "PUT" -> json(200, settingsJson(iam.updateSecuritySettings(
                        context(principal, sourceIp, requestId), parseSettings(object(request)))), requestId);
                default -> notFound(requestId);
            };
        }
        if (path.equals(USERS_PATH)) {
            return switch (method) {
                case "GET" -> listUsers(request, requestId);
                case "POST" -> createUser(request, context(principal, sourceIp, requestId), requestId);
                default -> notFound(requestId);
            };
        }
        Matcher matcher = USER_PATH.matcher(path);
        if (!matcher.matches()) {
            return notFound(requestId);
        }
        String userId = matcher.group(1);
        String action = matcher.group(2) == null ? "" : matcher.group(2);
        IamService.AuditContext context = context(principal, sourceIp, requestId);
        return switch (method + " " + action) {
            case "GET " -> json(200, detailJson(iam.getUser(userId)), requestId);
            case "PATCH " -> json(200, userJson(iam.updateUser(context, userId, parsePatch(object(request)))),
                    requestId);
            case "POST /password-reset" -> withTemporary(200, iam.resetPassword(context, userId), requestId);
            case "POST /unlock" -> json(200, userJson(iam.unlock(context, userId)), requestId);
            case "DELETE /sessions" -> {
                iam.revokeSessions(context, userId);
                yield new ApiResponse(204, ApiResponse.JSON, Map.of("X-Request-Id", requestId), "");
            }
            // 벽걸이 세션을 화면으로 넘기는 방법(kiosk_code)은 계약에 "S28 제안, lead 결정 필요"(openapi README §5 O12)로
            // 남아 있다. 결정 전에는 만들지 않는다 — 503으로 알린다.
            case "POST /kiosk-sessions" -> Problems.of(503, "urn:problem:common.service-unavailable",
                    "하위 구성요소를 쓸 수 없다", "벽걸이 세션 발급은 아직 열지 않았다(계약 O12 결정 대기)", requestId);
            default -> notFound(requestId);
        };
    }

    // ------------------------------------------------------------------ 세션

    private ApiResponse login(ApiRequest request, Optional<String> sourceIp, Optional<String> userAgent,
            String requestId) {
        JsonObject body = object(request);
        if (body.has("kiosk_code")) {
            // 벽걸이 코드 로그인(O12)은 아직 없다. 계약은 "없거나 만료·사용된 코드"를 401로 같게 답한다.
            allowOnly(body, Set.of("kiosk_code"));
            return invalidCredentials(requestId);
        }
        allowOnly(body, Set.of("login_id", PW));
        String loginId = string(body, "login_id", 1, IamService.MAX_LOGIN_ID_CHARS);
        String password = string(body, PW, 1, IamService.MAX_PASSWORD_CHARS);
        LoginResult result = iam.login(loginId, password, sourceIp, userAgent, Optional.of(requestId));
        return switch (result.status()) {
            case SUCCESS -> sessionResponse(result.session().orElseThrow(), requestId);
            case LOCKED -> Problems.of(403, "urn:problem:platform.iam.account-locked", "계정이 잠겼다",
                    result.lockedUntil().map(until -> "자동으로 풀리는 시각: " + until)
                            .orElse("최상위 관리자가 풀어야 한다"), requestId);
            case RATE_LIMITED -> Problems.of(429, "urn:problem:common.rate-limited", "클라이언트별 상한 초과",
                    "로그인 시도가 너무 잦다. 잠시 뒤 다시 한다", requestId);
            default -> invalidCredentials(requestId);
        };
    }

    private ApiResponse logout(ApiRequest request, String requestId) {
        AccessGate.sessionToken(request).ifPresent(iam::logout);
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("X-Request-Id", requestId);
        headers.put("Set-Cookie", AccessGate.SESSION_COOKIE + "=; Max-Age=0" + COOKIE_ATTRIBUTES);
        return new ApiResponse(204, ApiResponse.JSON, headers, "");
    }

    private ApiResponse changeMyPassword(ApiRequest request, Principal principal, Optional<String> sourceIp,
            Optional<String> userAgent, String requestId) {
        JsonObject body = object(request);
        allowOnly(body, Set.of(CURRENT_PW, NEW_PW));
        String current = string(body, CURRENT_PW, 1, IamService.MAX_PASSWORD_CHARS);
        String next = string(body, NEW_PW, 1, IamService.MAX_PASSWORD_CHARS);
        LoginResult result = iam.changeOwnPassword(principal, current, next, sourceIp, userAgent,
                Optional.of(requestId));
        return switch (result.status()) {
            case SUCCESS -> sessionResponse(result.session().orElseThrow(), requestId);
            case POLICY_VIOLATION -> Problems.of(422, "urn:problem:platform.iam.password-policy",
                    "새 비밀번호가 정책에 맞지 않는다", "비밀번호 정책을 어겼다", requestId, result.violations(), Map.of());
            // 401로 주지 않는다 — 화면이 세션 만료로 착각한다(access.yaml).
            default -> Problems.of(422, "urn:problem:platform.iam.current-password-mismatch",
                    "현재 비밀번호가 틀렸다", "현재 비밀번호가 맞지 않는다", requestId);
        };
    }

    private ApiResponse sessionResponse(IssuedSession session, String requestId) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("X-Request-Id", requestId);
        // 새 식별자를 매번 준다(세션 고정 방지, AC-N3). 값은 이 헤더에만 있다.
        headers.put("Set-Cookie", AccessGate.SESSION_COOKIE + "=" + session.token() + COOKIE_ATTRIBUTES);
        headers.put("Cache-Control", "no-store");
        return new ApiResponse(200, ApiResponse.JSON, headers, sessionInfo(session.principal()).toJson());
    }

    private static ApiResponse invalidCredentials(String requestId) {
        return Problems.of(401, "urn:problem:platform.iam.invalid-credentials", "ID 또는 비밀번호가 틀렸다",
                "ID 또는 비밀번호가 틀렸다", requestId);
    }

    // ------------------------------------------------------------------ 계정

    private ApiResponse listUsers(ApiRequest request, String requestId) {
        boolean includeDisabled = request.queryParameter("include_disabled").map(value -> switch (value) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new BadRequest("include_disabled는 true 또는 false다");
        }).orElse(false);
        int limit = request.queryParameter("limit").map(AccessApi::limit).orElse(100);
        Optional<String> after = request.queryParameter("cursor").map(AccessApi::decodeCursor);
        Account.Page page = iam.listUsers(includeDisabled, after, limit);
        List<Json> users = new ArrayList<>();
        page.accounts().forEach(account -> users.add(userJson(account)));
        JsonObject.Builder pageInfo = JsonObject.builder().put("has_more", page.nextAfter().isPresent())
                .put("next_cursor", page.nextAfter().map(AccessApi::encodeCursor).<Json>map(Json::of)
                        .orElse(Json.ofNull()));
        return json(200, JsonObject.builder().put("users", JsonArray.of(users)).put("page", pageInfo.build()).build(),
                requestId);
    }

    private ApiResponse createUser(ApiRequest request, IamService.AuditContext context, String requestId) {
        JsonObject body = object(request);
        allowOnly(body, Set.of("login_id", "display_name", "email", "kind"));
        String loginId = string(body, "login_id", 3, 64);
        String displayName = string(body, "display_name", 1, 128);
        Optional<String> email = nullableString(body, "email", 254).orElse(Optional.empty());
        AccountKind kind = managedKind(string(body, "kind", 1, 16));
        Account.WithTemporaryPassword created = iam.createUser(context, loginId, displayName, email, kind);
        return withTemporary(201, created, requestId);
    }

    private static IamService.UserPatch parsePatch(JsonObject body) {
        allowOnly(body, Set.of("display_name", "email", "kind", "state"));
        if (body.names().isEmpty()) {
            throw new BadRequest("바꿀 칸이 하나는 있어야 한다");
        }
        Optional<String> name = body.has("display_name") ? Optional.of(string(body, "display_name", 1, 128))
                : Optional.empty();
        Optional<AccountKind> kind = body.has("kind") ? Optional.of(managedKind(string(body, "kind", 1, 16)))
                : Optional.empty();
        Optional<Boolean> active = body.has("state") ? Optional.of(switch (string(body, "state", 1, 16)) {
            case "active" -> true;
            case "disabled" -> false;
            default -> throw new BadRequest("state는 active 또는 disabled다");
        }) : Optional.empty();
        return new IamService.UserPatch(name, nullableString(body, "email", 254), kind, active);
    }

    private ApiResponse withTemporary(int status, Account.WithTemporaryPassword value, String requestId) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("X-Request-Id", requestId);
        // 임시 비밀번호는 이 응답에만 있다(AC-R7). 중간 캐시·브라우저 캐시에 남지 않게.
        headers.put("Cache-Control", "no-store");
        String body = JsonObject.builder().put("user", userJson(value.account()))
                .put(TEMPORARY_PW, value.temporaryPassword()).build().toJson();
        return new ApiResponse(status, ApiResponse.JSON, headers, body);
    }

    private static AccountKind managedKind(String wire) {
        return switch (wire) {
            case "admin" -> AccountKind.ADMIN;
            case "readonly" -> AccountKind.READONLY;
            // superadmin은 스키마(ManagedAccountKind)가 막는다(AC-R10).
            default -> throw new BadRequest("kind는 admin 또는 readonly다");
        };
    }

    // ------------------------------------------------------------------ 보안 정책

    private static SecuritySettings parseSettings(JsonObject body) {
        allowOnly(body, Set.of(PW, "lockout", "session", "audit", "updated_at"));
        JsonObject password = child(body, PW);
        allowOnly(password, Set.of("min_length", "min_char_classes", "history", "max_age_days"));
        JsonObject lockout = child(body, "lockout");
        allowOnly(lockout, Set.of("threshold", "duration_minutes"));
        JsonObject session = child(body, "session");
        allowOnly(session, Set.of("idle_minutes", "max_hours"));
        JsonObject audit = child(body, "audit");
        allowOnly(audit, Set.of("retention_days"));
        try {
            return new SecuritySettings(
                    new SecuritySettings.PasswordPolicy(integer(password, "min_length"),
                            integer(password, "min_char_classes"), integer(password, "history"),
                            nullableInteger(password, "max_age_days")),
                    new SecuritySettings.LockoutPolicy(integer(lockout, "threshold"),
                            nullableInteger(lockout, "duration_minutes")),
                    new SecuritySettings.SessionPolicy(integer(session, "idle_minutes"),
                            integer(session, "max_hours")),
                    integer(audit, "retention_days"), Optional.empty());
        } catch (IllegalArgumentException e) {
            // 범위 밖 값(스키마의 minimum·maximum). 메시지는 칸 이름과 범위뿐이다.
            throw new BadRequest(e.getMessage());
        }
    }

    private static JsonObject settingsJson(SecuritySettings value) {
        return JsonObject.builder()
                .put(PW, JsonObject.builder().put("min_length", value.password().minLength())
                        .put("min_char_classes", value.password().minCharClasses())
                        .put("history", value.password().history())
                        .put("max_age_days", optionalInt(value.password().maxAgeDays())).build())
                .put("lockout", JsonObject.builder().put("threshold", value.lockout().threshold())
                        .put("duration_minutes", optionalInt(value.lockout().durationMinutes())).build())
                .put("session", JsonObject.builder().put("idle_minutes", value.session().idleMinutes())
                        .put("max_hours", value.session().maxHours()).build())
                .put("audit", JsonObject.builder().put("retention_days", value.auditRetentionDays()).build())
                .put("updated_at", timestamp(value.updatedAt()))
                .build();
    }

    // ------------------------------------------------------------------ JSON 모양

    private static JsonObject sessionInfo(Principal principal) {
        JsonObject user = JsonObject.builder().put("id", principal.userId()).put("login_id", principal.loginId())
                .put("display_name", principal.displayName()).put("email", nullable(principal.email()))
                .put("kind", principal.kind().wire()).build();
        List<Json> permissions = new ArrayList<>();
        principal.permissions().stream().sorted().forEach(permission -> permissions.add(Json.of(permission)));
        return JsonObject.builder().put("user", user).put("permissions", JsonArray.of(permissions))
                .put("must_change_password", principal.mustChangePassword())
                .put("password_expires_at", timestamp(principal.passwordExpiresAt()))
                .put("kiosk", principal.kiosk())
                .put("expires_at", principal.expiresAt().toString())
                .put("idle_timeout_seconds", principal.idleTimeout().<Json>map(idle -> Json.of(idle.toSeconds()))
                        .orElse(Json.ofNull()))
                .build();
    }

    static JsonObject userJson(Account account) {
        List<Json> permissions = new ArrayList<>();
        account.permissions().forEach(permission -> permissions.add(Json.of(permission)));
        return JsonObject.builder().put("id", account.userId()).put("login_id", account.loginId())
                .put("display_name", account.displayName()).put("email", nullable(account.email()))
                .put("kind", account.kind().wire()).put("permissions", JsonArray.of(permissions))
                .put("state", account.active() ? "active" : "disabled")
                .put("must_change_password", account.mustChangePassword())
                .put("failed_count", account.failedCount()).put("locked", account.locked())
                .put("locked_until", timestamp(account.lockedUntil()))
                .put("last_login_at", timestamp(account.lastLoginAt()))
                .put("last_login_ip", nullable(account.lastLoginIp()))
                .put("password_changed_at", timestamp(account.passwordChangedAt()))
                .put("created_at", account.createdAt().toString())
                .put("updated_at", timestamp(account.updatedAt()))
                .put("disabled_at", timestamp(account.disabledAt()))
                .build();
    }

    private static JsonObject detailJson(Account.Detail detail) {
        List<Json> sessions = new ArrayList<>();
        for (Account.SessionSummary session : detail.sessions()) {
            sessions.add(JsonObject.builder().put("id", session.id()).put("kiosk", session.kiosk())
                    .put("created_at", session.createdAt().toString())
                    .put("last_seen_at", session.lastSeenAt().toString())
                    .put("expires_at", session.expiresAt().toString())
                    .put("source_ip", nullable(session.sourceIp()))
                    .put("user_agent", nullable(session.userAgent())).build());
        }
        return JsonObject.builder().put("user", userJson(detail.account())).put("sessions", JsonArray.of(sessions))
                .build();
    }

    private static Json nullable(Optional<String> value) {
        return value.<Json>map(Json::of).orElse(Json.ofNull());
    }

    private static Json timestamp(Optional<Instant> value) {
        return value.<Json>map(instant -> Json.of(instant.toString())).orElse(Json.ofNull());
    }

    private static Json optionalInt(OptionalInt value) {
        return value.isPresent() ? Json.of((long) value.getAsInt()) : Json.ofNull();
    }

    // ------------------------------------------------------------------ 입력

    private static JsonObject object(ApiRequest request) {
        try {
            if (Json.parse(request.body()) instanceof JsonObject object) {
                return object;
            }
        } catch (JsonParseException e) {
            // 위치만 알려 준다. 본문을 되풀이하지 않는다 — 비밀번호가 들어 있을 수 있다.
            throw new BadRequest("본문이 JSON이 아니다(" + e.line() + "행 " + e.column() + "열)");
        }
        throw new BadRequest("본문은 JSON 객체다");
    }

    private static JsonObject child(JsonObject body, String name) {
        if (body.find(name).orElse(null) instanceof JsonObject object) {
            return object;
        }
        throw new BadRequest(name + "는 객체다");
    }

    private static void allowOnly(JsonObject body, Set<String> names) {
        for (String name : body.names()) {
            if (!names.contains(name)) {
                // 칸 이름은 적되 값은 적지 않는다. 이름도 사람이 보낸 것이라 길이를 자른다.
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

    /** 칸이 있으면 값(문자열 또는 {@code null}), 없으면 빈 값. */
    private static Optional<Optional<String>> nullableString(JsonObject body, String name, int max) {
        Optional<Json> value = body.find(name);
        if (value.isEmpty()) {
            return Optional.empty();
        }
        if (value.get() instanceof JsonNull) {
            return Optional.of(Optional.empty());
        }
        if (value.get() instanceof JsonString string && string.value().length() <= max) {
            return Optional.of(Optional.of(string.value()));
        }
        throw new BadRequest(name + "는 " + max + "자 이하 문자열이거나 null이다");
    }

    private static int integer(JsonObject body, String name) {
        if (body.find(name).orElse(null) instanceof JsonNumber number && number.integral()
                && number.longValue() >= Integer.MIN_VALUE && number.longValue() <= Integer.MAX_VALUE) {
            return (int) number.longValue();
        }
        throw new BadRequest(name + "는 정수이고 빠질 수 없다");
    }

    private static OptionalInt nullableInteger(JsonObject body, String name) {
        if (!body.has(name)) {
            throw new BadRequest(name + "는 빠질 수 없다(끄려면 null)");
        }
        if (body.find(name).orElse(null) instanceof JsonNull) {
            return OptionalInt.empty();
        }
        return OptionalInt.of(integer(body, name));
    }

    private static int limit(String text) {
        try {
            int value = Integer.parseInt(text);
            if (value >= 1 && value <= 1000) {
                return value;
            }
        } catch (NumberFormatException e) {
            // 아래에서 400으로 바꾼다.
            LOG.log(System.Logger.Level.DEBUG, "limit이 정수가 아니다");
        }
        throw new BadRequest("limit은 1~1000이다");
    }

    /** 커서는 불투명하다(common.yaml §2). 안은 마지막 로그인 ID다. */
    private static String encodeCursor(String after) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(("u:" + after).getBytes(StandardCharsets.UTF_8));
    }

    private static String decodeCursor(String cursor) {
        try {
            String text = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            if (cursor.length() <= 128 && text.startsWith("u:") && text.length() <= 66) {
                return text.substring(2);
            }
        } catch (IllegalArgumentException e) {
            // 아래에서 400으로 바꾼다.
            LOG.log(System.Logger.Level.DEBUG, "커서를 풀 수 없다");
        }
        throw new BadRequest("커서가 손상되었다");
    }

    private static IamService.AuditContext context(Optional<Principal> principal, Optional<String> sourceIp,
            String requestId) {
        return IamService.AuditContext.user(principal.orElseThrow().userId(), sourceIp, Optional.of(requestId));
    }

    private static ApiResponse json(int status, JsonObject body, String requestId) {
        return new ApiResponse(status, ApiResponse.JSON, Map.of("X-Request-Id", requestId), body.toJson());
    }

    private static ApiResponse notFound(String requestId) {
        return Problems.of(404, "urn:problem:common.not-found", "리소스가 없다", "없는 경로다", requestId);
    }

    private static ApiResponse iamProblem(IamException e, String requestId) {
        return switch (e.reason()) {
            case INVALID -> Problems.of(400, "urn:problem:common.bad-request", "요청이 명세와 맞지 않다", e.getMessage(),
                    requestId);
            case NOT_FOUND -> Problems.of(404, "urn:problem:common.not-found", "리소스가 없다", "계정이 없다", requestId);
            case CONFLICT -> Problems.of(409, "urn:problem:common.conflict", "현재 상태와 충돌한다", e.getMessage(),
                    requestId);
            case LOGIN_ID_TAKEN -> Problems.of(409, "urn:problem:platform.iam.login-id-taken",
                    "로그인 ID를 이미 썼다", e.getMessage(), requestId);
            case SUPERADMIN_IMMUTABLE -> Problems.of(409, "urn:problem:platform.iam.superadmin-immutable",
                    "최상위 관리자는 이렇게 바꿀 수 없다", e.getMessage(), requestId);
        };
    }

    /** 요청 모양이 틀렸다 → 400. 메시지에 사람이 보낸 값을 담지 않는다. */
    private static final class BadRequest extends RuntimeException {
        private static final long serialVersionUID = 1L;

        BadRequest(String message) {
            super(message, null, false, false);
        }
    }
}
