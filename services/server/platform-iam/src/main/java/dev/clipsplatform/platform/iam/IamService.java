package dev.clipsplatform.platform.iam;

// 계정·로그인·세션·보안 정책의 입구 (docs/spec/access.md §4.3, spec/openapi/access.yaml). HTTP·JSON을 모른다 —
// bootstrap이 계약의 요청을 이 클래스의 메서드로 바꿔 부른다.

import dev.clipsplatform.platform.audit.AuditActor;
import dev.clipsplatform.platform.audit.AuditEvent;
import dev.clipsplatform.platform.audit.AuditLog;
import dev.clipsplatform.platform.audit.AuditOutcome;
import dev.clipsplatform.platform.audit.AuditSchema;
import dev.clipsplatform.platform.authz.AccountKind;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import javax.sql.DataSource;

/**
 * 계정·세션 서비스. 스레드 안전하다(요청마다 가상 스레드 하나가 부른다).
 *
 * <h2>세션 판정을 메모리에서 하는 법 (AC-N12)</h2>
 *
 * 세션은 DB({@code platform.session})에 있고 메모리 캐시가 앞에 있다. 요청마다 DB를 부르지 않는다. 대신
 * <ul>
 *   <li>끊기(로그아웃·비밀번호 변경·종류 변경·비활성화·잠금)는 <b>커밋 뒤</b> 캐시에서 지운다 — 다음 요청부터 401이다(AC-R6)</li>
 *   <li>캐시 항목은 {@link #REVALIDATE_AFTER}마다 DB에서 다시 읽는다 — 다른 프로세스(복구 명령)가 끊은 세션도 그 안에 끝난다</li>
 *   <li>사람이 한 요청의 시각은 메모리에서 늘리고 {@link #TOUCH_PERSIST_INTERVAL}마다 DB에 적는다. 그래서 재기동 뒤 유휴
 *       판정이 최대 1분 일찍 끝날 수 있다(안전한 쪽)</li>
 * </ul>
 *
 * <h2>비밀값</h2>
 *
 * 비밀번호·임시 비밀번호·세션 식별자는 로그·예외 메시지·감사 본문에 나오지 않는다(AC-N7). 감사에는 칸 이름만
 * {@code masked_fields}로 남는다.
 */
public final class IamService {

    private static final System.Logger LOG = System.getLogger(IamService.class.getName());

    /** MVP 테넌트(ADR-0002). 계정·감사가 모두 여기에 든다. */
    public static final long TENANT_ID = 0;

    /** 입력 길이 상한(access.md §4.3.4 1번) — 넘으면 해시를 계산하기 전에 400이다. */
    public static final int MAX_LOGIN_ID_CHARS = 64;
    public static final int MAX_PASSWORD_CHARS = SecuritySettings.PasswordPolicy.MAX_LENGTH;

    /** 계정당 동시 일반 세션(AC-D9, 고정). 넘으면 가장 오래된 것을 끊는다. */
    public static final int MAX_SESSIONS = 5;

    /** 최상위 관리자의 로그인 ID(access.md §4.3.5). */
    public static final String SUPERADMIN_LOGIN_ID = "admin";

    /** 로그인 ID 모양(access.yaml LoginId) — 소문자로 바꾼 뒤 본다. */
    static final Pattern LOGIN_ID = Pattern.compile("^[a-z0-9._-]{3,64}$");

    /** 계정 내부 ID 모양(access.yaml UserId). 경로 변수로 오는 값이라 DB에 묻기 전에 본다. */
    static final Pattern USER_ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");

    /** 이력을 남기는 개수 — 정책 상한(10)과 같다. 정책을 나중에 올려도 검사할 이력이 있게 늘 상한만큼 둔다. */
    static final int HISTORY_KEEP = 10;

    /** 캐시한 세션을 DB에서 다시 읽는 주기. 다른 프로세스(복구 명령)의 끊기가 이 안에 반영된다. */
    static final Duration REVALIDATE_AFTER = Duration.ofSeconds(30);

    /** 메모리에서 늘린 마지막 요청 시각을 DB에 적는 주기. 요청마다 쓰지 않으려고(AC-N12). */
    static final Duration TOUCH_PERSIST_INTERVAL = Duration.ofMinutes(1);

    /** 감사 동작(access.md §4.4.2, access.yaml "감사"). 권한 문자열과 같은 형식이다. */
    static final String ACTION_MANAGE = "platform:user:manage";
    static final String ACTION_OWN_CHANGE = "platform:user:" + "password";
    static final String ACTION_SECURITY = "platform:security:write";
    /** 로그인 성공·실패 감사(access.md §4.4.2 "로그인 감사", AC-D18). */
    static final String ACTION_LOGIN = "platform:session:login";
    /** 로그인 실패의 주체 — 아직 누구인지 모른다(audit.yaml {@code AuditActor.id}). */
    static final String ANONYMOUS = "anonymous";

    /** 감사·변경 기록에서 가리는 칸 이름. 값은 남기지 않고 "바뀌었다"만 남긴다(AC-N7). */
    static final String PASSWORD_FIELD = "pass" + "word";

    private final DataSource dataSource;
    private final AuditLog audit;
    private final Clock clock;
    private final PasswordHasher hasher;
    private final Secrets secrets = new Secrets();
    private final LoginRateLimiter limiter;
    private final InitialPasswordFile initialPasswordFile;
    /**
     * 보안 정책과 읽은 시각. {@link #REVALIDATE_AFTER}마다 DB에서 다시 읽는다 — 설정 복원(같은 프로세스의 복원이든 복구 명령이든)이나 다른
     * 프로세스가 표를 바꿔도 재기동 없이 그 안에 따른다(비밀번호·잠금·세션 정책, 감사 보관 일수).
     */
    private final AtomicReference<LoadedSettings> settings = new AtomicReference<>();

    private record LoadedSettings(SecuritySettings value, Instant loadedAt) {
    }

    /** 세션 해시 → 캐시 항목. 넣는 곳은 DB에서 읽었거나 커밋한 세션뿐이다 — 추측한 식별자로 표가 자라지 않는다. */
    private final ConcurrentHashMap<String, CachedSession> cache = new ConcurrentHashMap<>();

    /**
     * 끊기 횟수. 캐시에 넣기 전후로 이 값이 바뀌었으면 넣은 것을 버린다 — 끊기가 커밋되기 전에 DB에서 읽은 세션이 끊긴 뒤
     * 캐시에 들어가 살아남는 경합을 막는다.
     */
    private final AtomicLong revocations = new AtomicLong();

    /**
     * 서비스 설정.
     *
     * @param initialPasswordFile 최상위 관리자 1회용 비밀번호 파일(access.md §4.3.5)
     * @param hashIterations PBKDF2 반복 수. 운영은 {@link PasswordHasher#PRODUCTION_ITERATIONS}
     */
    public record Settings(Path initialPasswordFile, int hashIterations) {
    }

    private IamService(DataSource dataSource, AuditLog audit, Clock clock, Settings config) {
        this.dataSource = dataSource;
        this.audit = audit;
        this.clock = clock;
        this.hasher = new PasswordHasher(config.hashIterations());
        this.limiter = new LoginRateLimiter(clock);
        this.initialPasswordFile = new InitialPasswordFile(config.initialPasswordFile());
    }

    /**
     * platform 스키마를 최신으로 올리고 연다.
     *
     * @param dataSource platform 스키마가 있는(또는 만들) DB
     * @param audit 감사 기록기(같은 DB)
     * @throws IamStorageException DB에 닿지 못했다
     */
    public static IamService start(DataSource dataSource, AuditLog audit, Clock clock, Settings config) {
        // platform-* 모듈의 마이그레이션 원본은 한 위치(db/platform)에 있어 어느 모듈이 불러도 전부 적용된다(AuditSchema 주석).
        AuditSchema.migrate(dataSource);
        IamService service = new IamService(dataSource, audit, clock, config);
        service.settings.set(new LoadedSettings(service.read("보안 정책 읽기", IamService::loadSettings), service.now()));
        return service;
    }

    // ------------------------------------------------------------------ 로그인·세션

    /**
     * ID·비밀번호 로그인 (access.md §4.3.4).
     *
     * @param loginId 입력한 ID(64자 이하 — 호출자가 먼저 본다)
     * @param password 입력한 비밀번호(128자 이하)
     * @param sourceIp 출발지. 속도 제한·마지막 로그인에 쓴다
     * @param userAgent 브라우저 정보(표시용)
     * @return 결과. 없는 ID·비활성·틀린 비밀번호는 모두 {@link LoginResult.Status#INVALID_CREDENTIALS}
     * @throws IllegalArgumentException 길이 상한을 넘었다
     * @throws IamStorageException 저장소 실패
     */
    public LoginResult login(String loginId, String password, Optional<String> sourceIp, Optional<String> userAgent) {
        return login(loginId, password, sourceIp, userAgent, Optional.empty());
    }

    /**
     * ID·비밀번호 로그인 — 성공·실패를 감사에 남긴다(access.md §4.4.2 "로그인 감사", AC-D18).
     *
     * <p>성공 감사는 세션 만들기와, 실패 감사는 실패 세기와 <b>같은 트랜잭션</b>이다 — 감사를 남기지 못하면
     * {@link IamStorageException}(호출자는 503)이고 세션도 만들지 않는다. 속도 제한에 막힌 시도는 남기지 않는다(몰아치기가 감사를
     * 불리지 않게). 없는 ID로 실패하면 입력한 ID는 남기지 않는다 — 비밀번호를 ID 칸에 잘못 넣은 것이 지울 수 없는 기록에 남지 않게.
     *
     * @param requestId 요청 추적 ID(감사)
     */
    public LoginResult login(String loginId, String password, Optional<String> sourceIp, Optional<String> userAgent,
            Optional<String> requestId) {
        requireInputLimits(loginId, password);
        String ip = sourceIp.orElse("");
        if (!limiter.tryAcquire(ip)) {
            LOG.log(System.Logger.Level.WARNING, "로그인 속도 제한: ip={0}", LogSafe.text(ip));
            return LoginResult.failure(LoginResult.Status.RATE_LIMITED);
        }
        String normalized = loginId.toLowerCase(Locale.ROOT);
        Optional<AccountStore.Row> found = read("계정 조회",
                c -> AccountStore.byLoginId(c, TENANT_ID, normalized, false));
        if (found.isEmpty()) {
            hasher.burn(password);
            logFailure("없는 ID", normalized, ip);
            auditLoginFailure(Optional.empty(), "없는 ID", sourceIp, requestId);
            return LoginResult.failure(LoginResult.Status.INVALID_CREDENTIALS);
        }
        AccountStore.Row row = found.get();
        PasswordHasher.Verification verification = hasher.verify(password, row.passwordHash());
        if (!row.active()) {
            logFailure("비활성 계정", row.loginId(), ip);
            auditLoginFailure(Optional.of(row), "비활성 계정", sourceIp, requestId);
            return LoginResult.failure(LoginResult.Status.INVALID_CREDENTIALS);
        }
        Instant now = now();
        if (!verification.matches()) {
            if (row.lockedAt(now)) {
                logFailure("잠긴 계정 + 틀린 비밀번호", row.loginId(), ip);
                auditLoginFailure(Optional.of(row), "잠긴 계정", sourceIp, requestId);
            } else {
                boolean lockedNow = countFailure(row, sourceIp, requestId);
                logFailure(lockedNow ? "틀린 비밀번호 — 이번에 잠김" : "틀린 비밀번호", row.loginId(), ip);
            }
            return LoginResult.failure(LoginResult.Status.INVALID_CREDENTIALS);
        }
        if (row.lockedAt(now)) {
            logFailure("잠긴 계정", row.loginId(), ip);
            auditLoginFailure(Optional.of(row), "잠긴 계정", sourceIp, requestId);
            return LoginResult.locked(row.lockedUntil());
        }
        Optional<String> newHash = verification.needsRehash() ? Optional.of(hasher.hash(password)) : Optional.empty();
        List<String> evicted = new ArrayList<>();
        NewSession created = tx("로그인", c -> {
            AccountStore.recordLogin(c, row.userId(), now, sourceIp.map(IamService::clipIp));
            if (newHash.isPresent()) {
                AccountStore.rehash(c, row.userId(), newHash.get());
            }
            NewSession session = createSession(c, row, now, sourceIp, userAgent, evicted);
            // 세션과 같은 트랜잭션 — 감사를 못 남기면 로그인도 하지 않는다(AC-D13).
            audit.recordInTransaction(c, loginEvent(now, new AuditActor(AuditActor.Type.USER, row.userId(),
                    Optional.empty(), sourceIp.map(IamService::clipIp), Optional.of("password")), Optional.of(row),
                    AuditOutcome.SUCCESS, Optional.empty(), requestId));
            return session;
        });
        afterRevocation(evicted);
        LOG.log(System.Logger.Level.INFO, "로그인: user={0}, session={1}, ip={2}", row.userId(),
                created.issued().principal().sessionId(), LogSafe.text(ip));
        return LoginResult.success(created.publish());
    }

    /**
     * 쿠키의 세션 식별자로 주체를 찾는다. 사람이 한 요청이면 유휴 시계를 늘린다.
     *
     * @param token 쿠키 값. 적대적 입력이다 — 모양이 틀리면 빈 값
     * @param background 화면의 자동 갱신 요청({@code X-Background: 1}) — 유휴 시계를 늘리지 않는다
     * @return 살아 있는 세션의 주체. 없거나 끝났으면 빈 값(401)
     * @throws IamStorageException 캐시에 없어 DB를 읽다가 실패했다
     */
    public Optional<Principal> authenticate(String token, boolean background) {
        return resolve(token, !background);
    }

    /**
     * {@link #authenticate}와 같지만 유휴 시계를 건드리지 않는다. 한 요청 안에서 주체를 다시 찾을 때(테넌트를 정하는
     * {@code RequestIdentity}) 쓴다 — 같은 요청을 두 번 세지 않게.
     */
    public Optional<Principal> peek(String token) {
        return resolve(token, false);
    }

    /** 로그아웃: 이 세션을 지운다. 없는 세션이어도 조용히 끝난다. */
    public void logout(String token) {
        if (token == null || !Secrets.TOKEN.matcher(token).matches()) {
            return;
        }
        String hash = Secrets.sessionHash(token);
        tx("로그아웃", c -> SessionStore.delete(c, hash));
        afterRevocation(List.of(hash));
    }

    /**
     * 내 비밀번호 바꾸기 (access.yaml {@code PUT /api/v1/session/password}).
     *
     * <p>현재 비밀번호가 틀리면 로그인 실패처럼 센다(잠금, AC-R4). 바꾸면 이 계정의 <b>모든 세션을 끊고</b>(AC-R6) 새 세션을
     * 준다. 최상위 관리자면 1회용 비밀번호 파일을 지운다(§4.3.5).
     *
     * @param who 요청한 사람(살아 있는 세션의 주체)
     * @param requestId 요청 추적 ID(감사)
     * @return 성공이면 새 세션, 아니면 {@link LoginResult.Status#CURRENT_PASSWORD_MISMATCH}·
     *         {@link LoginResult.Status#POLICY_VIOLATION}
     * @throws IllegalArgumentException 길이 상한을 넘었다
     * @throws IamException 계정이 없다(그 사이 비활성화됐다)
     */
    public LoginResult changeOwnPassword(Principal who, String currentPassword, String newPassword,
            Optional<String> sourceIp, Optional<String> userAgent, Optional<String> requestId) {
        requireInputLimits(who.loginId(), currentPassword);
        requireInputLimits(who.loginId(), newPassword);
        AccountStore.Row row = read("계정 조회", c -> AccountStore.byId(c, who.userId(), false))
                .filter(AccountStore.Row::active)
                .orElseThrow(() -> new IamException(IamException.Reason.NOT_FOUND, "계정이 없다: " + who.userId()));
        if (!hasher.verify(currentPassword, row.passwordHash()).matches()) {
            countFailure(row);
            logFailure("비밀번호 변경 — 현재 비밀번호 틀림", row.loginId(), sourceIp.orElse(""));
            return LoginResult.failure(LoginResult.Status.CURRENT_PASSWORD_MISMATCH);
        }
        SecuritySettings policy = policy();
        List<String> violations = new ArrayList<>(policy.password().violations(newPassword, row.loginId()));
        if (violations.isEmpty() && reused(row, newPassword, policy.password().history())) {
            violations.add("직전 " + policy.password().history() + "개 비밀번호는 다시 쓸 수 없다");
        }
        if (!violations.isEmpty()) {
            return LoginResult.policy(violations);
        }
        String newHash = hasher.hash(newPassword);
        Instant now = now();
        List<String> evicted = new ArrayList<>();
        AuditContext context = AuditContext.user(who.userId(), sourceIp, requestId);
        NewSession created = tx("비밀번호 변경", c -> {
            AccountStore.Row locked = AccountStore.byId(c, row.userId(), true).orElseThrow();
            AccountStore.setPassword(c, locked, newHash, false, now, who.userId(), HISTORY_KEEP);
            evicted.addAll(SessionStore.deleteForUser(c, row.userId()));
            record(c, context, ACTION_OWN_CHANGE, locked, now,
                    Optional.empty(), Optional.of(new AuditJson().masked(PASSWORD_FIELD).json()),
                    List.of(PASSWORD_FIELD), Optional.empty());
            AccountStore.Row fresh = AccountStore.byId(c, row.userId(), false).orElseThrow();
            return createSession(c, fresh, now, sourceIp, userAgent, evicted);
        });
        afterRevocation(evicted);
        if (row.kind() == AccountKind.SUPERADMIN) {
            initialPasswordFile.delete();
        }
        return LoginResult.success(created.publish());
    }

    // ------------------------------------------------------------------ 계정 관리 (최상위 관리자)

    /**
     * 계정 목록 한 쪽 (access.yaml {@code GET /api/v1/users}).
     *
     * @param after 이 로그인 ID 다음부터. 첫 쪽이면 빈 값
     * @param limit 1~1000
     */
    public Account.Page listUsers(boolean includeDisabled, Optional<String> after, int limit) {
        if (limit < 1 || limit > 1000) {
            throw new IamException(IamException.Reason.INVALID, "limit은 1~1000이다");
        }
        Instant now = now();
        List<AccountStore.Row> rows = read("계정 목록",
                c -> AccountStore.list(c, TENANT_ID, includeDisabled, after, limit + 1));
        boolean more = rows.size() > limit;
        List<Account> accounts = new ArrayList<>();
        for (int i = 0; i < Math.min(limit, rows.size()); i++) {
            accounts.add(rows.get(i).toAccount(now));
        }
        Optional<String> next = more ? Optional.of(accounts.get(accounts.size() - 1).loginId()) : Optional.empty();
        return new Account.Page(accounts, next);
    }

    /**
     * 계정 하나(세션 없이). 다른 모듈이 사람을 찾을 때 쓴다(알람 담당자 확인·이름 표시). 비활성 계정도 준다 — 이름이 기록에 남아야 한다(AC-R9).
     *
     * @param userId 계정 내부 ID. 모양이 틀리면 빈 값(적대적 입력 — 예외를 내지 않는다)
     * @return 계정. 없으면 빈 값
     * @throws IamStorageException 저장소 실패
     */
    public Optional<Account> findUser(String userId) {
        if (userId == null || !USER_ID.matcher(userId).matches()) {
            return Optional.empty();
        }
        Instant now = now();
        return read("계정 조회", c -> AccountStore.byId(c, userId, false).map(row -> row.toAccount(now)));
    }

    /** 계정 상세 + 살아 있는 세션 (access.yaml {@code GET /api/v1/users/{userId}}). */
    public Account.Detail getUser(String userId) {
        requireUserId(userId);
        Instant now = now();
        SecuritySettings policy = policy();
        return read("계정 상세", c -> {
            AccountStore.Row row = AccountStore.byId(c, userId, false).orElseThrow(() -> notFound(userId));
            List<Account.SessionSummary> sessions = new ArrayList<>();
            for (SessionStore.Row session : SessionStore.forUser(c, userId)) {
                if (!expired(session, session.lastSeenAt(), now, policy)) {
                    sessions.add(new Account.SessionSummary(session.displayId(), session.kiosk(), session.createdAt(),
                            session.lastSeenAt(), endOf(session, policy), session.sourceIp(), session.userAgent()));
                }
            }
            return new Account.Detail(row.toAccount(now), sessions);
        });
    }

    /**
     * 관리자 계정 추가 (AC-R7). 임시 비밀번호는 결과에만 있다.
     *
     * @param kind {@link AccountKind#ADMIN}·{@link AccountKind#READONLY}만(최상위 관리자는 API로 만들 수 없다, AC-R10)
     * @throws IamException 칸이 틀렸다(INVALID), 로그인 ID를 다른 계정(비활성 포함)이 쓴다(LOGIN_ID_TAKEN)
     */
    public Account.WithTemporaryPassword createUser(AuditContext context, String loginId, String displayName,
            Optional<String> email, AccountKind kind) {
        if (kind == AccountKind.SUPERADMIN) {
            throw new IamException(IamException.Reason.INVALID, "최상위 관리자는 만들 수 없다");
        }
        String normalized = normalizeLoginId(loginId);
        requireDisplayName(displayName);
        email.ifPresent(IamService::requireEmail);
        String temporary = secrets.temporaryPassword(normalized, policy().password());
        Instant now = now();
        AccountStore.Row row = new AccountStore.Row(secrets.id(), TENANT_ID, normalized, displayName, email, kind,
                kind.permissions(), true, hasher.hash(temporary), now, true, 0, false, Optional.empty(),
                Optional.empty(), Optional.empty(), now, Optional.empty(), Optional.empty());
        tx("계정 추가", c -> {
            try {
                AccountStore.insert(c, row, context.actorId());
            } catch (SQLException e) {
                if (UNIQUE_VIOLATION.equals(e.getSQLState())) {
                    throw new IamException(IamException.Reason.LOGIN_ID_TAKEN, "로그인 ID를 이미 썼다: " + normalized);
                }
                throw e;
            }
            record(c, context, ACTION_MANAGE, row, now, Optional.empty(),
                    Optional.of(profileJson(row).masked(PASSWORD_FIELD).json()), List.of(PASSWORD_FIELD),
                    Optional.empty());
            return null;
        });
        return new Account.WithTemporaryPassword(row.toAccount(now), temporary);
    }

    /**
     * 바꿀 칸 (JSON Merge Patch, access.yaml UserPatchRequest). 빈 값은 "보내지 않았다"다.
     *
     * @param displayName 이름
     * @param email 메일을 바꾸면 있다 — 안의 빈 값은 "지운다"({@code null})
     * @param kind 종류({@link AccountKind#ADMIN}·{@link AccountKind#READONLY})
     * @param active 상태({@code false} = 비활성화 = 삭제, AC-R9)
     */
    public record UserPatch(Optional<String> displayName, Optional<Optional<String>> email,
            Optional<AccountKind> kind, Optional<Boolean> active) {
    }

    /**
     * 이름·메일·종류·상태 바꾸기 (AC-R8·R9·R10). 종류·상태를 바꾸면 그 계정의 세션을 모두 끊는다(AC-R6).
     *
     * @throws IamException 없다(NOT_FOUND), 최상위 관리자의 종류·상태(SUPERADMIN_IMMUTABLE), 칸이 틀렸다(INVALID)
     */
    public Account updateUser(AuditContext context, String userId, UserPatch patch) {
        requireUserId(userId);
        patch.displayName().ifPresent(IamService::requireDisplayName);
        patch.email().flatMap(value -> value).ifPresent(IamService::requireEmail);
        if (patch.kind().filter(kind -> kind == AccountKind.SUPERADMIN).isPresent()) {
            throw new IamException(IamException.Reason.INVALID, "최상위 관리자로 바꿀 수 없다");
        }
        Instant now = now();
        List<String> evicted = new ArrayList<>();
        boolean[] profileOnly = {false};
        AccountStore.Row updated = tx("계정 변경", c -> {
            AccountStore.Row row = AccountStore.byId(c, userId, true).orElseThrow(() -> notFound(userId));
            if (row.kind() == AccountKind.SUPERADMIN && (patch.kind().isPresent() || patch.active().isPresent())) {
                throw new IamException(IamException.Reason.SUPERADMIN_IMMUTABLE,
                        "최상위 관리자의 종류·상태는 바꿀 수 없다");
            }
            String name = patch.displayName().orElse(row.displayName());
            Optional<String> email = patch.email().orElse(row.email());
            AccountKind kind = patch.kind().orElse(row.kind());
            boolean active = patch.active().orElse(row.active());
            AuditJson before = new AuditJson();
            AuditJson after = new AuditJson();
            if (!name.equals(row.displayName())) {
                before.put("display_name", row.displayName());
                after.put("display_name", name);
            }
            if (!email.equals(row.email())) {
                before.put("email", row.email());
                after.put("email", email);
            }
            boolean access = kind != row.kind() || active != row.active();
            if (kind != row.kind()) {
                before.put("kind", row.kind().wire()).put("permissions", row.permissions());
                after.put("kind", kind.wire()).put("permissions", kind.permissions());
            }
            if (active != row.active()) {
                before.put("state", state(row.active()));
                after.put("state", state(active));
            }
            if (after.isEmpty()) {
                return row;
            }
            Optional<Instant> disabledAt = active == row.active() ? row.disabledAt()
                    : active ? Optional.empty() : Optional.of(now);
            AccountStore.Row changed = new AccountStore.Row(row.userId(), row.tenantId(), row.loginId(), name, email,
                    kind, kind != row.kind() ? kind.permissions() : row.permissions(), active, row.passwordHash(),
                    row.passwordChangedAt(), row.mustChangePassword(), row.failedCount(), row.lockedFlag(),
                    row.lockedUntil(), row.lastLoginAt(), row.lastLoginIp(), row.createdAt(), Optional.of(now),
                    disabledAt);
            AccountStore.updateProfile(c, changed, now, context.actorId());
            if (access) {
                evicted.addAll(SessionStore.deleteForUser(c, userId));
            } else {
                profileOnly[0] = true;
            }
            record(c, context, ACTION_MANAGE, changed, now, Optional.of(before.json()), Optional.of(after.json()),
                    List.of(), Optional.empty());
            return AccountStore.byId(c, userId, false).orElseThrow();
        });
        afterRevocation(evicted);
        if (profileOnly[0]) {
            // 이름·메일만 바뀌었다. 세션은 살리고 캐시의 주체만 새로 읽게 한다.
            cache.values().removeIf(entry -> entry.account.userId().equals(userId));
        }
        return updated.toAccount(now);
    }

    /**
     * 임시 비밀번호 재발급 (AC-R8). 잠금도 풀고 세션을 끊는다.
     *
     * @throws IamException 없다, 최상위 관리자(SUPERADMIN_IMMUTABLE — 복구 명령을 쓴다), 비활성(CONFLICT)
     */
    public Account.WithTemporaryPassword resetPassword(AuditContext context, String userId) {
        requireUserId(userId);
        Instant now = now();
        List<String> evicted = new ArrayList<>();
        String[] temporary = new String[1];
        AccountStore.Row updated = tx("비밀번호 재설정", c -> {
            AccountStore.Row row = AccountStore.byId(c, userId, true).orElseThrow(() -> notFound(userId));
            if (row.kind() == AccountKind.SUPERADMIN) {
                throw new IamException(IamException.Reason.SUPERADMIN_IMMUTABLE,
                        "최상위 관리자의 비밀번호는 내 비밀번호 변경이나 복구 명령으로 바꾼다");
            }
            if (!row.active()) {
                throw new IamException(IamException.Reason.CONFLICT, "비활성 계정이다: " + userId);
            }
            temporary[0] = secrets.temporaryPassword(row.loginId(), policy().password());
            AccountStore.setPassword(c, row, hasher.hash(temporary[0]), true, now, context.actorId(), HISTORY_KEEP);
            evicted.addAll(SessionStore.deleteForUser(c, userId));
            record(c, context, ACTION_MANAGE, row, now, Optional.empty(),
                    Optional.of(new AuditJson().masked(PASSWORD_FIELD).put("must_change_password", true)
                            .put("locked", false).json()),
                    List.of(PASSWORD_FIELD), Optional.empty());
            return AccountStore.byId(c, userId, false).orElseThrow();
        });
        afterRevocation(evicted);
        return new Account.WithTemporaryPassword(updated.toAccount(now), temporary[0]);
    }

    /** 잠금 해제 (AC-R4). 잠기지 않았으면 바꾸지 않고 감사도 남기지 않는다(access.yaml). */
    public Account unlock(AuditContext context, String userId) {
        requireUserId(userId);
        Instant now = now();
        AccountStore.Row updated = tx("잠금 해제", c -> {
            AccountStore.Row row = AccountStore.byId(c, userId, true).orElseThrow(() -> notFound(userId));
            if (!row.lockedAt(now)) {
                return row;
            }
            AccountStore.unlock(c, userId, now, context.actorId());
            record(c, context, ACTION_MANAGE, row, now,
                    Optional.of(new AuditJson().put("locked", true).put("failed_count", row.failedCount()).json()),
                    Optional.of(new AuditJson().put("locked", false).put("failed_count", 0).json()),
                    List.of(), Optional.empty());
            return AccountStore.byId(c, userId, false).orElseThrow();
        });
        return updated.toAccount(now);
    }

    /** 그 계정의 세션을 모두 끊는다(벽걸이 포함). 감사에 끊은 수를 남긴다. */
    public void revokeSessions(AuditContext context, String userId) {
        requireUserId(userId);
        Instant now = now();
        List<String> evicted = new ArrayList<>();
        tx("세션 끊기", c -> {
            AccountStore.Row row = AccountStore.byId(c, userId, false).orElseThrow(() -> notFound(userId));
            evicted.addAll(SessionStore.deleteForUser(c, userId));
            record(c, context, ACTION_MANAGE, row, now, Optional.empty(),
                    Optional.of(new AuditJson().put("revoked_sessions", evicted.size()).json()), List.of(),
                    Optional.empty());
            return null;
        });
        afterRevocation(evicted);
    }

    // ------------------------------------------------------------------ 보안 정책

    /** 지금 정책. */
    public SecuritySettings securitySettings() {
        return policy();
    }

    /**
     * 지금 정책. 읽은 지 {@link #REVALIDATE_AFTER}가 지났으면 DB에서 다시 읽는다 — 한 스레드만 읽고(시각을 먼저 밀어 둔다) 나머지는 그동안
     * 옛 값을 쓴다. 다시 읽기가 실패하면 옛 값으로 판정한다(저장소가 잠깐 끊겨도 로그인 판정이 멈추지 않게).
     */
    private SecuritySettings policy() {
        LoadedSettings current = settings.get();
        Instant now = now();
        if (now.isBefore(current.loadedAt().plus(REVALIDATE_AFTER))) {
            return current.value();
        }
        LoadedSettings claimed = new LoadedSettings(current.value(), now);
        if (!settings.compareAndSet(current, claimed)) {
            return settings.get().value();
        }
        try {
            SecuritySettings fresh = read("보안 정책 다시 읽기", IamService::loadSettings);
            settings.compareAndSet(claimed, new LoadedSettings(fresh, now));
            return fresh;
        } catch (IamStorageException e) {
            LOG.log(System.Logger.Level.WARNING, "보안 정책을 다시 읽지 못해 지금 값으로 판정한다");
            return current.value();
        }
    }

    /** 보안 정책을 바로 다시 읽는다(설정 복원이 커밋된 뒤 — 30초를 기다리지 않게). 실패하면 다음 주기에 다시 읽는다. */
    public void reloadSecuritySettings() {
        try {
            settings.set(new LoadedSettings(read("보안 정책 다시 읽기", IamService::loadSettings), now()));
        } catch (IamStorageException e) {
            LOG.log(System.Logger.Level.WARNING, "보안 정책을 다시 읽지 못했다 — 다음 주기에 다시 읽는다");
        }
    }

    /**
     * 정책 바꾸기 (access.yaml {@code PUT /api/v1/settings/security}). 다음 검사부터 적용한다 — 이미 있는 세션의 만료도
     * 새 값으로 다시 계산한다(판정이 늘 지금 정책을 본다).
     */
    public SecuritySettings updateSecuritySettings(AuditContext context, SecuritySettings next) {
        Instant now = now();
        SecuritySettings saved = tx("보안 정책 변경", c -> {
            SecuritySettings before = loadSettings(c, true);
            try (PreparedStatement statement = c.prepareStatement("UPDATE platform.security_settings SET"
                    + " password_min_length = ?, password_min_classes = ?, password_history = ?,"
                    + " password_max_age_days = ?, lockout_threshold = ?, lockout_minutes = ?,"
                    + " session_idle_minutes = ?, session_max_hours = ?, audit_retention_days = ?, updated_at = ?,"
                    + " updated_by = ? WHERE id = true")) {
                statement.setInt(1, next.password().minLength());
                statement.setInt(2, next.password().minCharClasses());
                statement.setInt(3, next.password().history());
                setOptionalInt(statement, 4, next.password().maxAgeDays());
                statement.setInt(5, next.lockout().threshold());
                setOptionalInt(statement, 6, next.lockout().durationMinutes());
                statement.setInt(7, next.session().idleMinutes());
                statement.setInt(8, next.session().maxHours());
                statement.setInt(9, next.auditRetentionDays());
                statement.setObject(10, AccountStore.timestamp(now));
                statement.setString(11, context.actorId());
                statement.executeUpdate();
            }
            SecuritySettings after = loadSettings(c, false);
            String beforeJson = settingsJson(before);
            String afterJson = settingsJson(after);
            if (!beforeJson.equals(afterJson)) {
                audit.recordInTransaction(c, new AuditEvent(audit.newEventId(), now, context.actor(), ACTION_SECURITY,
                        Optional.of("security_settings"), Optional.of("security"), Optional.of("보안 정책"), TENANT_ID,
                        OptionalLong.empty(), AuditOutcome.SUCCESS, Optional.empty(),
                        Optional.of(new AuditEvent.AuditChange(Optional.of(beforeJson), Optional.of(afterJson),
                                List.of())), context.requestId(), Optional.empty()));
            }
            return after;
        });
        settings.set(new LoadedSettings(saved, now()));
        return saved;
    }

    // ------------------------------------------------------------------ 최상위 관리자 (설치·복구, access.md §4.3.5)

    /**
     * 최상위 관리자가 없으면 만들고 1회용 비밀번호를 파일에 쓴다(첫 기동, AC-R1). 있으면 아무것도 하지 않는다.
     *
     * @return 만들었으면 비밀번호 파일 경로
     * @throws IamStorageException 저장소 또는 파일 쓰기 실패 — 만들지 않은 것으로 되돌린다
     */
    public Optional<Path> ensureSuperadmin() {
        if (read("최상위 관리자 조회", c -> AccountStore.superadmin(c, TENANT_ID, false)).isPresent()) {
            return Optional.empty();
        }
        AuditContext context = AuditContext.system("install", "설치 — 최상위 관리자 생성");
        Instant now = now();
        try {
            tx("최상위 관리자 생성", c -> {
                createSuperadmin(c, context, now);
                return null;
            });
        } catch (IamStorageException e) {
            // 다른 server가 먼저 만들었다(유일 색인). 그쪽이 쓴 파일을 지우지 않는다 — 우리는 파일을 쓰기 전에 실패했다.
            if (read("최상위 관리자 조회", c -> AccountStore.superadmin(c, TENANT_ID, false)).isPresent()) {
                return Optional.empty();
            }
            throw e;
        }
        LOG.log(System.Logger.Level.WARNING, "최상위 관리자 {0}를 만들었다. 1회용 비밀번호는 {1}에 있다 — 첫 로그인에서 바꾼다",
                SUPERADMIN_LOGIN_ID, initialPasswordFile.path());
        return Optional.of(initialPasswordFile.path());
    }

    /**
     * 복구 명령 (AC-R13): 최상위 관리자에게 새 1회용 비밀번호를 주고(파일), 잠금을 풀고, 세션을 끊는다. 감사 주체는
     * {@code system}, 사유 "로컬 복구". 최상위 관리자가 없으면 만든다.
     *
     * @return 비밀번호 파일 경로
     */
    public Path recoverSuperadmin() {
        AuditContext context = AuditContext.system("local-recovery", "로컬 복구");
        Instant now = now();
        List<String> evicted = new ArrayList<>();
        tx("최상위 관리자 복구", c -> {
            Optional<AccountStore.Row> existing = AccountStore.superadmin(c, TENANT_ID, true);
            if (existing.isEmpty()) {
                createSuperadmin(c, context, now);
                return null;
            }
            AccountStore.Row row = existing.get();
            String temporary = secrets.temporaryPassword(row.loginId(), policy().password());
            AccountStore.setPassword(c, row, hasher.hash(temporary), true, now, context.actorId(), HISTORY_KEEP);
            evicted.addAll(SessionStore.deleteForUser(c, row.userId()));
            record(c, context, ACTION_MANAGE, row, now, Optional.empty(),
                    Optional.of(new AuditJson().masked(PASSWORD_FIELD).put("must_change_password", true)
                            .put("locked", false).put("revoked_sessions", evicted.size()).json()),
                    List.of(PASSWORD_FIELD), Optional.of(context.reason().orElseThrow()));
            writeInitialPassword(temporary);
            return null;
        });
        afterRevocation(evicted);
        LOG.log(System.Logger.Level.WARNING, "최상위 관리자 비밀번호를 복구했다. 1회용 비밀번호는 {0}에 있다",
                initialPasswordFile.path());
        return initialPasswordFile.path();
    }

    private void createSuperadmin(Connection c, AuditContext context, Instant now) throws SQLException {
        String temporary = secrets.temporaryPassword(SUPERADMIN_LOGIN_ID, policy().password());
        AccountStore.Row row = new AccountStore.Row(secrets.id(), TENANT_ID, SUPERADMIN_LOGIN_ID, "최상위 관리자",
                Optional.empty(), AccountKind.SUPERADMIN, AccountKind.SUPERADMIN.permissions(), true,
                hasher.hash(temporary), now, true, 0, false, Optional.empty(), Optional.empty(), Optional.empty(),
                now, Optional.empty(), Optional.empty());
        AccountStore.insert(c, row, context.actorId());
        record(c, context, ACTION_MANAGE, row, now, Optional.empty(),
                Optional.of(profileJson(row).masked(PASSWORD_FIELD).json()), List.of(PASSWORD_FIELD),
                context.reason());
        // 파일은 커밋 <b>전에</b> 쓴다: 파일을 못 쓰면 계정도 만들지 않는다(비밀번호를 아무도 모르는 최상위 관리자가 생기지 않게).
        // 커밋이 실패하면 파일이 남지만 그 비밀번호로 로그인할 계정이 없다 — 다음 기동이 다시 만들며 덮어쓴다.
        writeInitialPassword(temporary);
    }

    private void writeInitialPassword(String temporary) {
        try {
            initialPasswordFile.write(temporary);
        } catch (IOException e) {
            // 메시지에 비밀번호를 담지 않는다. RuntimeException이라 트랜잭션이 되돌아간다.
            throw new IamStorageException("1회용 비밀번호 파일 쓰기(" + initialPasswordFile.path() + ")", e);
        }
    }

    // ------------------------------------------------------------------ 감사 맥락

    /**
     * 누가 바꾸나 — 감사의 주체(ADR-0006 §결정 1).
     *
     * @param actorId 사용자 내부 ID 또는 시스템 이름
     * @param system 시스템이 한 일(설치·복구)
     * @param sourceIp 출발지
     * @param requestId 요청 추적 ID
     * @param reason 시스템 일의 사유
     */
    public record AuditContext(String actorId, boolean system, Optional<String> sourceIp, Optional<String> requestId,
            Optional<String> reason) {

        /** 로그인한 사람이 한 일. 인증 수단은 비밀번호다(access.md §4.3.6 {@code actor.auth_method}). */
        public static AuditContext user(String userId, Optional<String> sourceIp, Optional<String> requestId) {
            return new AuditContext(userId, false, sourceIp, requestId, Optional.empty());
        }

        /** 시스템이 한 일. */
        public static AuditContext system(String name, String reason) {
            return new AuditContext(name, true, Optional.empty(), Optional.empty(), Optional.of(reason));
        }

        AuditActor actor() {
            return system ? AuditActor.system(actorId)
                    : new AuditActor(AuditActor.Type.USER, actorId, Optional.empty(), sourceIp.map(IamService::clipIp),
                            Optional.of(PASSWORD_FIELD));
        }
    }

    // ------------------------------------------------------------------ 안쪽

    private Optional<Principal> resolve(String token, boolean touch) {
        if (token == null || !Secrets.TOKEN.matcher(token).matches()) {
            return Optional.empty();
        }
        String hash = Secrets.sessionHash(token);
        Instant now = now();
        CachedSession entry = cache.get(hash);
        if (entry == null || !now.isBefore(entry.loadedAt.plus(REVALIDATE_AFTER))) {
            long before = revocations.get();
            Optional<SessionStore.SessionAndAccount> loaded = read("세션 조회", c -> SessionStore.load(c, hash));
            if (loaded.isEmpty()) {
                cache.remove(hash);
                return Optional.empty();
            }
            CachedSession fresh = new CachedSession(loaded.get().session(), loaded.get().account(), now);
            if (entry != null && entry.lastSeen.isAfter(fresh.lastSeen)) {
                // 메모리에서 늘린 시각이 DB보다 앞선다(아직 적지 않았다). 다시 읽었다고 되돌리지 않는다.
                fresh.lastSeen = entry.lastSeen;
                fresh.persistedAt = entry.persistedAt;
            }
            cache.put(hash, fresh);
            if (revocations.get() != before) {
                // 읽는 사이에 끊기가 있었다. 끊긴 세션을 넣었을 수 있으니 버린다 — 다음 요청이 DB를 다시 본다.
                cache.remove(hash, fresh);
                return resolveUncached(hash, now);
            }
            entry = fresh;
        }
        SecuritySettings policy = policy();
        if (expired(entry.session, entry.lastSeen, now, policy)) {
            cache.remove(hash);
            deleteQuietly(hash);
            return Optional.empty();
        }
        if (touch) {
            entry.lastSeen = now;
            if (!now.isBefore(entry.persistedAt.plus(TOUCH_PERSIST_INTERVAL))) {
                entry.persistedAt = now;
                persistTouch(hash, now);
            }
        }
        return Optional.of(principalOf(entry.session, entry.account, now, policy));
    }

    /** 끊기와 겹친 드문 경우: 캐시 없이 DB만 보고 답한다. */
    private Optional<Principal> resolveUncached(String hash, Instant now) {
        SecuritySettings policy = policy();
        return read("세션 조회", c -> SessionStore.load(c, hash))
                .filter(found -> !expired(found.session(), found.session().lastSeenAt(), now, policy))
                .map(found -> principalOf(found.session(), found.account(), now, policy));
    }

    private static boolean expired(SessionStore.Row session, Instant lastSeen, Instant now, SecuritySettings policy) {
        if (session.kiosk()) {
            return !now.isBefore(session.expiresAt());
        }
        return !now.isBefore(session.createdAt().plus(policy.session().max()))
                || !now.isBefore(lastSeen.plus(policy.session().idle()));
    }

    /** 늦어도 끝나는 시각. 일반 세션은 지금 정책으로 다시 계산한다(정책이 바뀌면 이미 있는 세션에도 적용, access.yaml). */
    private static Instant endOf(SessionStore.Row session, SecuritySettings policy) {
        return session.kiosk() ? session.expiresAt() : session.createdAt().plus(policy.session().max());
    }

    private static Principal principalOf(SessionStore.Row session, AccountStore.Row account, Instant now,
            SecuritySettings policy) {
        OptionalInt maxAge = policy.password().maxAgeDays();
        Optional<Instant> passwordExpiresAt = maxAge.isPresent()
                ? Optional.of(account.passwordChangedAt().plus(Duration.ofDays(maxAge.getAsInt())))
                : Optional.empty();
        boolean overdue = passwordExpiresAt.isPresent() && !now.isBefore(passwordExpiresAt.get());
        return new Principal(account.userId(), account.tenantId(), account.loginId(), account.displayName(),
                account.email(), account.kind(), Set.copyOf(account.permissions()),
                account.mustChangePassword() || overdue, passwordExpiresAt, session.kiosk(),
                session.displayId(), endOf(session, policy),
                session.kiosk() ? Optional.empty() : Optional.of(policy.session().idle()));
    }

    /** 새 세션(커밋 전). {@link #publish()}가 커밋 뒤 캐시에 넣는다. */
    private final class NewSession {
        private final IssuedSession issued;
        private final CachedSession entry;

        NewSession(IssuedSession issued, CachedSession entry) {
            this.issued = issued;
            this.entry = entry;
        }

        IssuedSession issued() {
            return issued;
        }

        IssuedSession publish() {
            cache.put(entry.session.hash(), entry);
            return issued;
        }
    }

    private NewSession createSession(Connection c, AccountStore.Row account, Instant now, Optional<String> sourceIp,
            Optional<String> userAgent, List<String> evicted) throws SQLException {
        SecuritySettings policy = policy();
        // 끝난 세션 청소를 로그인에 얹는다 — 따로 주기 작업을 두지 않아도 표가 자라지 않는다.
        evicted.addAll(SessionStore.deleteExpired(c, now, policy.session().idle(), policy.session().max()));
        evicted.addAll(SessionStore.makeRoom(c, account.userId(), MAX_SESSIONS));
        String token = secrets.token();
        SessionStore.Row session = new SessionStore.Row(Secrets.sessionHash(token), secrets.id(), account.userId(),
                false, now, now, now.plus(policy.session().max()), sourceIp.map(IamService::clipIp),
                userAgent.map(IamService::clipUserAgent));
        SessionStore.insert(c, session);
        CachedSession entry = new CachedSession(session, account, now);
        entry.persistedAt = now;
        return new NewSession(new IssuedSession(token, principalOf(session, account, now, policy)), entry);
    }

    /** 커밋한 끊기를 캐시에 반영한다. 순서: 횟수를 먼저 올리고 지운다({@link #revocations} 주석). */
    private void afterRevocation(List<String> hashes) {
        if (hashes.isEmpty()) {
            return;
        }
        revocations.incrementAndGet();
        hashes.forEach(cache::remove);
    }

    /** 틀린 비밀번호 하나를 센다. 이번에 잠겼으면 세션을 끊는다(AC-R6). */
    private void countFailure(AccountStore.Row row) {
        recordFailure(row, Optional.empty());
    }

    /**
     * 로그인에서 비밀번호가 틀렸다 — 실패를 세고 같은 트랜잭션에 감사를 남긴다.
     *
     * @return 이번 실패로 잠겼나(이미 잠겨 있던 것은 거짓)
     */
    private boolean countFailure(AccountStore.Row row, Optional<String> sourceIp, Optional<String> requestId) {
        return recordFailure(row, Optional.of(new LoginAttempt(sourceIp, requestId)));
    }

    /** 로그인 실패 감사의 재료. 비밀번호 변경 화면의 "현재 비밀번호 틀림"은 로그인이 아니라 없다. */
    private record LoginAttempt(Optional<String> sourceIp, Optional<String> requestId) {
    }

    private boolean recordFailure(AccountStore.Row row, Optional<LoginAttempt> login) {
        SecuritySettings policy = policy();
        Instant now = now();
        List<String> evicted = new ArrayList<>();
        boolean lockedNow = tx("로그인 실패 기록", c -> {
            boolean wasLocked = row.lockedAt(now);
            boolean locked = AccountStore.recordFailure(c, row.userId(), policy.lockout().threshold(), now,
                    policy.lockout().until(now));
            if (locked) {
                evicted.addAll(SessionStore.deleteForUser(c, row.userId()));
            }
            boolean justLocked = locked && !wasLocked;
            if (login.isPresent()) {
                audit.recordInTransaction(c, loginFailureEvent(now, Optional.of(row),
                        justLocked ? "비밀번호 틀림 — 이번에 잠김" : "비밀번호 틀림", login.get().sourceIp(),
                        login.get().requestId()));
            }
            return justLocked;
        });
        afterRevocation(evicted);
        return lockedNow;
    }

    /** 세지 않는 로그인 실패(없는 ID·비활성·잠김)의 감사 — 따로 짧은 트랜잭션이다. */
    private void auditLoginFailure(Optional<AccountStore.Row> account, String reason, Optional<String> sourceIp,
            Optional<String> requestId) {
        Instant now = now();
        tx("로그인 실패 감사", c -> {
            audit.recordInTransaction(c, loginFailureEvent(now, account, reason, sourceIp, requestId));
            return null;
        });
    }

    private AuditEvent loginFailureEvent(Instant now, Optional<AccountStore.Row> account, String reason,
            Optional<String> sourceIp, Optional<String> requestId) {
        // 주체는 아직 모른다(anonymous). 대상은 있는 계정일 때만 — 없는 ID는 입력값을 남기지 않는다.
        return loginEvent(now, new AuditActor(AuditActor.Type.USER, ANONYMOUS, Optional.empty(),
                sourceIp.map(IamService::clipIp), Optional.of("password")), account, AuditOutcome.FAILURE,
                Optional.of(reason), requestId);
    }

    private AuditEvent loginEvent(Instant now, AuditActor actor, Optional<AccountStore.Row> account,
            AuditOutcome outcome, Optional<String> reason, Optional<String> requestId) {
        return new AuditEvent(audit.newEventId(), now, actor, ACTION_LOGIN,
                account.map(ignored -> "user"), account.map(AccountStore.Row::userId),
                account.map(AccountStore.Row::loginId), TENANT_ID, OptionalLong.empty(), outcome, reason,
                Optional.empty(), requestId, Optional.empty());
    }

    /** 새 비밀번호가 지금 비밀번호 또는 직전 {@code history - 1}개 이력과 같은가. 해시를 맞춰 봐야 해서 비싸다. */
    private boolean reused(AccountStore.Row row, String candidate, int history) {
        if (history == 0) {
            return false;
        }
        List<String> hashes = new ArrayList<>();
        hashes.add(row.passwordHash());
        hashes.addAll(read("비밀번호 이력", c -> AccountStore.history(c, row.userId(), history - 1)));
        for (String hash : hashes) {
            if (hasher.verify(candidate, hash).matches()) {
                return true;
            }
        }
        return false;
    }

    private void record(Connection c, AuditContext context, String action, AccountStore.Row target, Instant now,
            Optional<String> before, Optional<String> after, List<String> masked, Optional<String> reason) {
        audit.recordInTransaction(c, new AuditEvent(audit.newEventId(), now, context.actor(), action,
                Optional.of("user"), Optional.of(target.userId()), Optional.of(target.loginId()), TENANT_ID,
                OptionalLong.empty(), AuditOutcome.SUCCESS, reason,
                Optional.of(new AuditEvent.AuditChange(before, after, masked)), context.requestId(),
                Optional.empty()));
    }

    private static AuditJson profileJson(AccountStore.Row row) {
        return new AuditJson().put("login_id", row.loginId()).put("display_name", row.displayName())
                .put("email", row.email()).put("kind", row.kind().wire()).put("permissions", row.permissions())
                .put("state", state(row.active()));
    }

    private static String settingsJson(SecuritySettings value) {
        return new AuditJson().put("password.min_length", value.password().minLength())
                .put("password.min_char_classes", value.password().minCharClasses())
                .put("password.history", value.password().history())
                .put("password.max_age_days", value.password().maxAgeDays())
                .put("lockout.threshold", value.lockout().threshold())
                .put("lockout.duration_minutes", value.lockout().durationMinutes())
                .put("session.idle_minutes", value.session().idleMinutes())
                .put("session.max_hours", value.session().maxHours())
                .put("audit.retention_days", value.auditRetentionDays()).json();
    }

    private static SecuritySettings loadSettings(Connection c) throws SQLException {
        return loadSettings(c, false);
    }

    private static SecuritySettings loadSettings(Connection c, boolean forUpdate) throws SQLException {
        try (PreparedStatement statement = c.prepareStatement("SELECT password_min_length, password_min_classes,"
                + " password_history, password_max_age_days, lockout_threshold, lockout_minutes, session_idle_minutes,"
                + " session_max_hours, audit_retention_days, updated_at FROM platform.security_settings WHERE id = true"
                + (forUpdate ? " FOR UPDATE" : ""));
                ResultSet rs = statement.executeQuery()) {
            if (!rs.next()) {
                throw new SQLException("platform.security_settings 행이 없다");
            }
            return new SecuritySettings(
                    new SecuritySettings.PasswordPolicy(rs.getInt(1), rs.getInt(2), rs.getInt(3), optionalInt(rs, 4)),
                    new SecuritySettings.LockoutPolicy(rs.getInt(5), optionalInt(rs, 6)),
                    new SecuritySettings.SessionPolicy(rs.getInt(7), rs.getInt(8)), rs.getInt(9),
                    AccountStore.instant(rs, "updated_at"));
        }
    }

    private static OptionalInt optionalInt(ResultSet rs, int column) throws SQLException {
        int value = rs.getInt(column);
        return rs.wasNull() ? OptionalInt.empty() : OptionalInt.of(value);
    }

    private static void setOptionalInt(PreparedStatement statement, int index, OptionalInt value) throws SQLException {
        if (value.isPresent()) {
            statement.setInt(index, value.getAsInt());
        } else {
            statement.setNull(index, Types.INTEGER);
        }
    }

    private void persistTouch(String hash, Instant lastSeen) {
        try {
            tx("세션 시각 기록", c -> {
                SessionStore.touch(c, hash, lastSeen);
                return null;
            });
        } catch (IamStorageException e) {
            // 시각 기록은 유휴 판정의 보조다. 못 적어도 메모리 값으로 판정을 이어 간다(재기동하면 더 일찍 끝날 뿐 — 안전한 쪽).
            LOG.log(System.Logger.Level.WARNING, "세션 시각을 적지 못했다: {0}", e.getMessage());
        }
    }

    private void deleteQuietly(String hash) {
        try {
            tx("끝난 세션 지우기", c -> SessionStore.delete(c, hash));
        } catch (IamStorageException e) {
            // 판정은 이미 "끝남"이다. 행은 다음 로그인의 청소가 지운다.
            LOG.log(System.Logger.Level.WARNING, "끝난 세션을 지우지 못했다: {0}", e.getMessage());
        }
    }

    private static void logFailure(String reason, String loginId, String ip) {
        // 입력한 비밀번호는 남기지 않는다. ID는 문자·길이를 제한해 남긴다(access.md §4.3.4 3번).
        LOG.log(System.Logger.Level.INFO, "로그인 실패: 사유={0}, login_id={1}, ip={2}", reason, LogSafe.text(loginId),
                LogSafe.text(ip));
    }

    private static void requireInputLimits(String loginId, String password) {
        if (loginId == null || password == null || loginId.length() > MAX_LOGIN_ID_CHARS
                || password.length() > MAX_PASSWORD_CHARS) {
            // 값은 메시지에 넣지 않는다.
            throw new IllegalArgumentException("로그인 ID는 " + MAX_LOGIN_ID_CHARS + "자, 비밀번호는 "
                    + MAX_PASSWORD_CHARS + "자 이하다");
        }
    }

    private static String normalizeLoginId(String loginId) {
        String normalized = loginId == null ? "" : loginId.toLowerCase(Locale.ROOT);
        if (!LOGIN_ID.matcher(normalized).matches()) {
            throw new IamException(IamException.Reason.INVALID, "로그인 ID는 3~64자 [a-z0-9._-]다",
                    List.of("login_id"));
        }
        return normalized;
    }

    private static void requireUserId(String userId) {
        if (userId == null || !USER_ID.matcher(userId).matches()) {
            throw new IamException(IamException.Reason.NOT_FOUND, "계정이 없다");
        }
    }

    private static void requireDisplayName(String name) {
        if (name == null || name.isBlank() || name.codePointCount(0, name.length()) > 128
                || name.chars().anyMatch(Character::isISOControl)) {
            throw new IamException(IamException.Reason.INVALID, "이름은 1~128자이고 제어 문자가 없다",
                    List.of("display_name"));
        }
    }

    private static void requireEmail(String email) {
        int at = email.indexOf('@');
        if (email.length() < 3 || email.length() > 254 || at < 1 || at != email.lastIndexOf('@')
                || at == email.length() - 1 || email.chars().anyMatch(ch -> ch <= ' ' || ch == 0x7f)) {
            throw new IamException(IamException.Reason.INVALID, "메일 주소 모양이 아니다", List.of("email"));
        }
    }

    private static IamException notFound(String userId) {
        return new IamException(IamException.Reason.NOT_FOUND, "계정이 없다: " + userId);
    }

    private static String state(boolean active) {
        return active ? "active" : "disabled";
    }

    /** 출발지 칸 상한(45 — IPv6 문자열 최대). */
    private static String clipIp(String ip) {
        return ip.length() > 45 ? ip.substring(0, 45) : ip;
    }

    /** 브라우저 정보 칸: 제어 문자를 빼고 256자에서 자른다(적대적 입력, access.yaml SessionSummary). */
    private static String clipUserAgent(String userAgent) {
        StringBuilder out = new StringBuilder(Math.min(userAgent.length(), 256));
        for (int i = 0; i < userAgent.length() && out.length() < 256; i++) {
            char c = userAgent.charAt(i);
            out.append(Character.isISOControl(c) ? ' ' : c);
        }
        return out.toString();
    }

    private Instant now() {
        // PostgreSQL timestamptz가 마이크로초라 미리 자른다 — 저장 전후 값이 같아야 비교가 맞는다.
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    /** PostgreSQL 유일 제약 위반. */
    private static final String UNIQUE_VIOLATION = "23505";

    @FunctionalInterface
    private interface Work<T> {
        T run(Connection c) throws SQLException;
    }

    private <T> T read(String what, Work<T> work) {
        try (Connection c = dataSource.getConnection()) {
            return work.run(c);
        } catch (SQLException e) {
            throw new IamStorageException(what, e);
        }
    }

    private <T> T tx(String what, Work<T> work) {
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            try {
                T result = work.run(c);
                c.commit();
                return result;
            } catch (SQLException | RuntimeException e) {
                rollback(c, what);
                throw e;
            }
        } catch (SQLException e) {
            throw new IamStorageException(what, e);
        }
    }

    private static void rollback(Connection c, String what) {
        try {
            c.rollback();
        } catch (SQLException e) {
            // 원래 실패를 올리는 중이다. 되돌리기 실패는 연결을 닫으면 서버가 되돌린다 — 기록만 한다.
            LOG.log(System.Logger.Level.WARNING, "{0} 되돌리기 실패: {1}", what, e.getSQLState());
        }
    }

    /** 캐시 항목. 마지막 요청 시각만 바뀐다(가변인 이유) — 같은 세션의 요청들이 함께 늘린다. */
    private static final class CachedSession {
        final SessionStore.Row session;
        final AccountStore.Row account;
        final Instant loadedAt;
        volatile Instant lastSeen;
        volatile Instant persistedAt;

        CachedSession(SessionStore.Row session, AccountStore.Row account, Instant loadedAt) {
            this.session = session;
            this.account = account;
            this.loadedAt = loadedAt;
            this.lastSeen = session.lastSeenAt();
            this.persistedAt = session.lastSeenAt();
        }
    }
}
