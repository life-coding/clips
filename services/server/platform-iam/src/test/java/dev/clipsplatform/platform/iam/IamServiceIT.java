package dev.clipsplatform.platform.iam;

// 공유 PostgreSQL(deploy/compose)의 clips_p3에 붙는 통합 테스트 (AGENTS.md §6). 작업 P3 완료 기준:
// 로그인·잠금·세션 만료, 세션 끊기, 감사(가림·실패 시 거부), 비밀번호·세션 식별자가 로그에 찍히지 않음.
// 비밀번호는 모두 실행 중에 만든다(TestPasswords, 1회용 비밀번호 파일).

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.platform.audit.AuditLog;
import dev.clipsplatform.platform.audit.AuditStorageException;
import dev.clipsplatform.platform.authz.AccountKind;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ds.PGSimpleDataSource;

@Tag("postgres")
class IamServiceIT {

    /** 이 시험의 DB. 수정 작업마다 {@code IAM_IT_DATABASE}로 자기 DB를 줄 수 있다(AGENTS.md §6). */
    static final String DATABASE = System.getenv().getOrDefault("IAM_IT_DATABASE", "clips_p3");
    private static final Optional<String> IP = Optional.of("192.0.2.10");
    private static final Optional<String> AGENT = Optional.of("test-agent");

    @TempDir
    Path dir;

    private DataSource dataSource;
    private MutableClock clock;
    private IamService iam;
    private final CapturingHandler logs = new CapturingHandler();
    private final Logger root = Logger.getLogger("dev.clipsplatform");

    @BeforeEach
    void setUp() throws SQLException {
        dataSource = connect();
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            if (!DATABASE.equals(connection.getCatalog())) {
                throw new IllegalStateException("통합 테스트는 " + DATABASE + "에만 붙는다: " + connection.getCatalog());
            }
            statement.execute("DROP SCHEMA IF EXISTS platform CASCADE");
        }
        clock = new MutableClock();
        iam = IamService.start(dataSource, new AuditLog(dataSource), clock,
                new IamService.Settings(dir.resolve("initial-admin-password"), PasswordHasher.MIN_ITERATIONS));
        root.setLevel(Level.ALL);
        root.addHandler(logs);
    }

    @AfterEach
    void tearDown() {
        root.removeHandler(logs);
    }

    @Test
    void superadminFirstLoginMustChangeThenAllowsEverything() throws IOException {
        Path file = iam.ensureSuperadmin().orElseThrow();
        assertTrue(iam.ensureSuperadmin().isEmpty(), "두 번째 기동은 만들지 않는다");
        String oneTime = Files.readString(file, StandardCharsets.UTF_8).strip();
        LoginResult first = iam.login("ADMIN", oneTime, IP, AGENT);
        assertEquals(LoginResult.Status.SUCCESS, first.status(), "로그인 ID는 소문자로 정규화한다");
        Principal admin = first.session().orElseThrow().principal();
        assertTrue(admin.mustChangePassword(), "1회용 비밀번호면 변경 강제(AC-R3)");
        assertEquals(AccountKind.SUPERADMIN, admin.kind());

        String chosen = TestPasswords.fresh();
        LoginResult changed = iam.changeOwnPassword(admin, oneTime, chosen, IP, AGENT, Optional.of("req-1"));
        assertEquals(LoginResult.Status.SUCCESS, changed.status());
        assertFalse(Files.exists(file), "바꾸면 1회용 비밀번호 파일을 지운다(§4.3.5)");
        assertTrue(iam.authenticate(first.session().orElseThrow().token(), false).isEmpty(),
                "비밀번호를 바꾸면 이전 세션은 끊긴다(AC-R6)");
        Principal after = iam.authenticate(changed.session().orElseThrow().token(), false).orElseThrow();
        assertFalse(after.mustChangePassword());
        assertEquals(LoginResult.Status.POLICY_VIOLATION,
                iam.changeOwnPassword(after, chosen, chosen, IP, AGENT, Optional.empty()).status(),
                "직전 비밀번호는 다시 쓰지 못한다");
        assertNoSecretsLogged(oneTime, chosen, first.session().orElseThrow().token(),
                changed.session().orElseThrow().token());
    }

    @Test
    void wrongPasswordsLockTheAccountAndLockLiftsAfterTheDuration() {
        Account.WithTemporaryPassword user = createUser("operator", AccountKind.ADMIN);
        String right = user.temporaryPassword();
        LoginResult session = iam.login("operator", right, IP, AGENT);
        String token = session.session().orElseThrow().token();
        for (int i = 0; i < SecuritySettings.defaults().lockout().threshold(); i++) {
            assertEquals(LoginResult.Status.INVALID_CREDENTIALS,
                    iam.login("operator", TestPasswords.fresh(), IP, AGENT).status());
        }
        assertTrue(iam.authenticate(token, false).isEmpty(), "잠그면 세션을 끊는다(AC-R6)");
        assertEquals(LoginResult.Status.LOCKED, iam.login("operator", right, IP, AGENT).status(),
                "비밀번호가 맞을 때만 잠김을 알린다(AC-N6)");
        assertEquals(LoginResult.Status.INVALID_CREDENTIALS,
                iam.login("operator", TestPasswords.fresh(), IP, AGENT).status(), "틀리면 잠김을 알리지 않는다");
        assertEquals(LoginResult.Status.INVALID_CREDENTIALS,
                iam.login("nobody", TestPasswords.fresh(), IP, AGENT).status(), "없는 ID도 같은 응답");
        clock.advance(Duration.ofMinutes(10));
        assertEquals(LoginResult.Status.SUCCESS, iam.login("operator", right, IP, AGENT).status(),
                "잠금 시간(10분)이 지나면 풀린다");
        assertNoSecretsLogged(right, token);
    }

    // 로그인 성공·실패는 감사에 남는다(access.md §4.4.2 "로그인 감사", AC-D18). 실패 주체는 anonymous, 없는 ID는 입력값을 남기지 않는다.
    @Test
    void loginSuccessAndFailuresAreAudited() {
        Account.WithTemporaryPassword user = createUser("auditee", AccountKind.ADMIN);
        String userId = user.account().userId();
        String typo = "Not-An-Id-" + TestPasswords.fresh();
        assertEquals(LoginResult.Status.SUCCESS,
                iam.login("auditee", user.temporaryPassword(), IP, AGENT, Optional.of("req-ok")).status());
        iam.login("auditee", TestPasswords.fresh(), IP, AGENT, Optional.of("req-bad"));
        iam.login(typo.toLowerCase(java.util.Locale.ROOT).substring(0, 20), TestPasswords.fresh(), IP, AGENT,
                Optional.of("req-none"));

        List<List<String>> rows = loginRows();
        assertEquals(3, rows.size(), rows.toString());
        assertEquals(List.of(userId, "success", "", userId, "auditee", "192.0.2.10", "password", "req-ok"), rows.get(0));
        assertEquals(List.of("anonymous", "failure", "비밀번호 틀림", userId, "auditee", "192.0.2.10", "password",
                "req-bad"), rows.get(1));
        assertEquals(List.of("anonymous", "failure", "없는 ID", "", "", "192.0.2.10", "password", "req-none"),
                rows.get(2), "없는 ID는 입력값을 남기지 않는다");
        assertFalse(rows.toString().toLowerCase(java.util.Locale.ROOT).contains("not-an-id"));

        // 잠그는 실패에는 그 사실을, 잠긴 뒤 맞는 비밀번호에는 "잠긴 계정"을 남긴다.
        for (int i = 1; i < SecuritySettings.defaults().lockout().threshold(); i++) {
            iam.login("auditee", TestPasswords.fresh(), IP, AGENT, Optional.empty());
        }
        iam.login("auditee", user.temporaryPassword(), IP, AGENT, Optional.empty());
        List<List<String>> after = loginRows();
        assertTrue(after.stream().anyMatch(row -> row.get(2).equals("비밀번호 틀림 — 이번에 잠김")), after.toString());
        assertEquals("잠긴 계정", after.get(after.size() - 1).get(2));
    }

    @Test
    void loginIsRefusedWhenTheAuditCannotBeWritten() throws SQLException {
        Account.WithTemporaryPassword user = createUser("strict", AccountKind.ADMIN);
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE platform.audit_outbox ADD CONSTRAINT test_broken CHECK (false) NOT VALID");
        }
        assertThrows(AuditStorageException.class,
                () -> iam.login("strict", user.temporaryPassword(), IP, AGENT, Optional.empty()),
                "감사를 못 남기면 로그인하지 않는다(AC-D13)");
    }

    @Test
    void superadminUnlocksImmediately() {
        Principal superadmin = superadmin();
        Account.WithTemporaryPassword user = createUser("viewer", AccountKind.READONLY);
        for (int i = 0; i < 5; i++) {
            iam.login("viewer", TestPasswords.fresh(), IP, AGENT);
        }
        assertTrue(iam.getUser(user.account().userId()).account().locked());
        Account unlocked = iam.unlock(context(superadmin), user.account().userId());
        assertFalse(unlocked.locked());
        assertEquals(LoginResult.Status.SUCCESS,
                iam.login("viewer", user.temporaryPassword(), IP, AGENT).status());
    }

    @Test
    void sessionsExpireWhenIdleOrTooOld() {
        Account.WithTemporaryPassword user = createUser("watcher", AccountKind.READONLY);
        String token = iam.login("watcher", user.temporaryPassword(), IP, AGENT).session().orElseThrow().token();
        clock.advance(Duration.ofMinutes(20));
        assertTrue(iam.authenticate(token, true).isPresent(), "유휴 30분 전");
        clock.advance(Duration.ofMinutes(11));
        assertTrue(iam.authenticate(token, false).isEmpty(), "자동 갱신 요청은 유휴 시계를 늘리지 않는다 — 31분에 끝난다");

        String busy = iam.login("watcher", user.temporaryPassword(), IP, AGENT).session().orElseThrow().token();
        for (int i = 0; i < 12 * 3 - 1; i++) {
            clock.advance(Duration.ofMinutes(20));
            assertTrue(iam.authenticate(busy, false).isPresent(), "사람이 쓰면 유휴로 끝나지 않는다: " + i);
        }
        clock.advance(Duration.ofMinutes(20));
        assertTrue(iam.authenticate(busy, false).isEmpty(), "써도 최대 12시간이면 끝난다");
    }

    @Test
    void logoutEndsTheSessionAtOnce() {
        Account.WithTemporaryPassword user = createUser("leaver", AccountKind.ADMIN);
        String token = iam.login("leaver", user.temporaryPassword(), IP, AGENT).session().orElseThrow().token();
        assertTrue(iam.authenticate(token, false).isPresent());
        iam.logout(token);
        assertTrue(iam.authenticate(token, false).isEmpty());
    }

    @Test
    void sixthSessionEndsTheOldest() {
        Account.WithTemporaryPassword user = createUser("multi", AccountKind.ADMIN);
        List<String> tokens = new ArrayList<>();
        for (int i = 0; i <= IamService.MAX_SESSIONS; i++) {
            tokens.add(iam.login("multi", user.temporaryPassword(), IP, AGENT).session().orElseThrow().token());
            clock.advance(Duration.ofSeconds(1));
        }
        assertTrue(iam.authenticate(tokens.get(0), false).isEmpty(), "가장 오래된 것이 끊긴다(AC-D9)");
        for (int i = 1; i < tokens.size(); i++) {
            assertTrue(iam.authenticate(tokens.get(i), false).isPresent(), "세션 " + i);
        }
        assertEquals(IamService.MAX_SESSIONS, iam.getUser(user.account().userId()).sessions().size());
    }

    @Test
    void changingKindOrDisablingRevokesSessionsAndRewritesPermissions() {
        Principal superadmin = superadmin();
        Account.WithTemporaryPassword user = createUser("demoted", AccountKind.ADMIN);
        String token = iam.login("demoted", user.temporaryPassword(), IP, AGENT).session().orElseThrow().token();
        Account changed = iam.updateUser(context(superadmin), user.account().userId(), new IamService.UserPatch(
                Optional.empty(), Optional.empty(), Optional.of(AccountKind.READONLY), Optional.empty()));
        assertEquals(List.of("view"), changed.permissions(), "종류가 권한 집합을 정한다(AC-D15)");
        assertTrue(iam.authenticate(token, false).isEmpty(), "종류를 바꾸면 세션을 끊는다(AC-R6)");

        iam.updateUser(context(superadmin), user.account().userId(), new IamService.UserPatch(
                Optional.empty(), Optional.empty(), Optional.empty(), Optional.of(false)));
        assertEquals(LoginResult.Status.INVALID_CREDENTIALS,
                iam.login("demoted", user.temporaryPassword(), IP, AGENT).status(), "비활성 계정은 로그인 못 한다");
        IamException taken = assertThrows(IamException.class, () -> iam.createUser(context(superadmin), "Demoted",
                "다른 사람", Optional.empty(), AccountKind.ADMIN));
        assertEquals(IamException.Reason.LOGIN_ID_TAKEN, taken.reason(), "비활성 계정의 ID도 다시 쓰지 않는다(AC-R9)");
        assertTrue(iam.listUsers(false, Optional.empty(), 100).accounts().stream()
                .noneMatch(account -> account.loginId().equals("demoted")), "목록 기본은 비활성을 숨긴다");
    }

    @Test
    void superadminCannotBeDemotedOrResetThroughTheApi() {
        Principal superadmin = superadmin();
        IamException immutable = assertThrows(IamException.class, () -> iam.updateUser(context(superadmin),
                superadmin.userId(), new IamService.UserPatch(Optional.empty(), Optional.empty(), Optional.empty(),
                        Optional.of(false))));
        assertEquals(IamException.Reason.SUPERADMIN_IMMUTABLE, immutable.reason());
        assertEquals(IamException.Reason.SUPERADMIN_IMMUTABLE, assertThrows(IamException.class,
                () -> iam.resetPassword(context(superadmin), superadmin.userId())).reason());
        assertThrows(IamException.class, () -> iam.createUser(context(superadmin), "root2", "x", Optional.empty(),
                AccountKind.SUPERADMIN));
    }

    @Test
    void recoveryCommandIssuesANewOneTimePasswordAndEndsSessions() throws IOException {
        Principal superadmin = superadmin();
        String token = iam.login("admin", lastAdminPassword, IP, AGENT).session().orElseThrow().token();
        Path file = iam.recoverSuperadmin();
        String recovered = Files.readString(file, StandardCharsets.UTF_8).strip();
        assertTrue(iam.authenticate(token, false).isEmpty(), "복구는 세션을 끊는다");
        LoginResult again = iam.login("admin", recovered, IP, AGENT);
        assertEquals(LoginResult.Status.SUCCESS, again.status());
        assertTrue(again.session().orElseThrow().principal().mustChangePassword());
        assertEquals(superadmin.userId(), again.session().orElseThrow().principal().userId());
        assertTrue(auditRows("platform:user:manage").stream().anyMatch(row -> row.contains("local-recovery")),
                "복구는 감사에 남는다(주체 system)");
    }

    @Test
    void accountChangesAreAuditedWithTheSecretMasked() {
        Principal superadmin = superadmin();
        Account.WithTemporaryPassword user = createUser("audited", AccountKind.ADMIN);
        Account.WithTemporaryPassword reset = iam.resetPassword(context(superadmin), user.account().userId());
        List<String> rows = auditRows("platform:user:manage");
        assertTrue(rows.stream().anyMatch(row -> row.contains("audited") && row.contains("***")),
                "가린 칸은 ***로 남는다");
        for (String row : rows) {
            assertFalse(row.contains(user.temporaryPassword()), "임시 비밀번호가 감사에 없다(AC-N7)");
            assertFalse(row.contains(reset.temporaryPassword()));
        }
        iam.updateSecuritySettings(context(superadmin), new SecuritySettings(
                new SecuritySettings.PasswordPolicy(12, 3, 2, OptionalInt.empty()),
                SecuritySettings.defaults().lockout(), SecuritySettings.defaults().session(), 400, Optional.empty()));
        assertEquals(1, auditRows("platform:security:write").size(), "보안 정책 변경은 감사에 남는다");
        assertEquals(12, iam.securitySettings().password().minLength());
    }

    @Test
    void policyChangedUnderneathIsPickedUpWithoutRestart() throws SQLException {
        // 설정 복원(또는 복구 명령)이 표를 바꾸면, 떠 있는 server가 재기동 없이 새 정책·감사 보관 일수로 판정한다.
        assertEquals(365, iam.securitySettings().auditRetentionDays());
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("UPDATE platform.security_settings SET password_min_length = 14, audit_retention_days = 500");
        }
        assertEquals(365, iam.securitySettings().auditRetentionDays(), "다시 읽는 주기 안에서는 지금 값");
        clock.advance(IamService.REVALIDATE_AFTER.plusSeconds(1));
        assertEquals(500, iam.securitySettings().auditRetentionDays());
        assertEquals(14, iam.securitySettings().password().minLength());

        // 같은 프로세스의 복원은 커밋 뒤 바로 다시 읽는다(IamBackupSection.afterCommit).
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("UPDATE platform.security_settings SET audit_retention_days = 700");
        }
        new IamBackupSection(iam::reloadSecuritySettings).afterCommit();
        assertEquals(700, iam.securitySettings().auditRetentionDays());
    }

    @Test
    void auditFailureRejectsTheChange() throws SQLException {
        Principal superadmin = superadmin();
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            // 감사 쓰기를 망가뜨린다: 새 행이 늘 제약에 걸린다.
            statement.execute("ALTER TABLE platform.audit_outbox ADD CONSTRAINT test_broken CHECK (false) NOT VALID");
        }
        assertThrows(AuditStorageException.class, () -> iam.createUser(context(superadmin), "ghost", "유령",
                Optional.empty(), AccountKind.ADMIN));
        assertTrue(iam.listUsers(true, Optional.empty(), 100).accounts().stream()
                .noneMatch(account -> account.loginId().equals("ghost")), "감사를 못 남기면 변경도 없다(AC-N10)");
    }

    // ------------------------------------------------------------------ 도우미

    /** superadmin()이 마지막으로 정한 최상위 관리자 비밀번호. 실행 중에 만든 값이다. */
    private String lastAdminPassword;

    private Principal superadmin() {
        try {
            Path file = iam.ensureSuperadmin().orElseThrow();
            String oneTime = Files.readString(file, StandardCharsets.UTF_8).strip();
            Principal first = iam.login("admin", oneTime, IP, AGENT).session().orElseThrow().principal();
            lastAdminPassword = TestPasswords.fresh();
            return iam.changeOwnPassword(first, oneTime, lastAdminPassword, IP, AGENT, Optional.empty())
                    .session().orElseThrow().principal();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private Account.WithTemporaryPassword createUser(String loginId, AccountKind kind) {
        return iam.createUser(IamService.AuditContext.system("test", "테스트 준비"), loginId, loginId + " 이름",
                Optional.of(loginId + "@example.com"), kind);
    }

    private static IamService.AuditContext context(Principal who) {
        return IamService.AuditContext.user(who.userId(), IP, Optional.of("req-test"));
    }

    private List<String> auditRows(String action) {
        List<String> rows = new ArrayList<>();
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery("SELECT action, actor_id, coalesce(change_before::text, ''),"
                        + " coalesce(change_after::text, ''), array_to_string(masked_fields, ','),"
                        + " coalesce(resource_name, '') FROM platform.audit_outbox ORDER BY seq")) {
            while (rs.next()) {
                if (rs.getString(1).equals(action)) {
                    rows.add(rs.getString(2) + " " + rs.getString(3) + " " + rs.getString(4) + " " + rs.getString(5)
                            + " " + rs.getString(6));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        return rows;
    }

    /** 로그인 감사 줄: 주체, 결과, 사유, 대상 ID, 대상 이름, 출발지, 인증 수단, 요청 ID. */
    private List<List<String>> loginRows() {
        List<List<String>> rows = new ArrayList<>();
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery("SELECT actor_id, outcome, coalesce(reason, ''),"
                        + " coalesce(resource_id, ''), coalesce(resource_name, ''), coalesce(source_ip, ''),"
                        + " coalesce(auth_method, ''), coalesce(request_id, '') FROM platform.audit_outbox"
                        + " WHERE action = 'platform:session:login' ORDER BY seq")) {
            while (rs.next()) {
                List<String> row = new ArrayList<>();
                for (int i = 1; i <= 8; i++) {
                    row.add(rs.getString(i));
                }
                rows.add(row);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        return rows;
    }

    /** 잡은 로그(메시지·인자·예외 메시지)에 비밀값이 없다(AC-N7, 작업 P3 완료 기준). */
    private void assertNoSecretsLogged(String... secrets) {
        assertFalse(logs.records.isEmpty(), "로그를 잡지 못했다 — 검사가 헛돈다");
        for (LogRecord record : logs.records) {
            StringBuilder text = new StringBuilder(String.valueOf(record.getMessage()));
            if (record.getParameters() != null) {
                for (Object parameter : record.getParameters()) {
                    text.append(' ').append(parameter);
                }
            }
            for (Throwable t = record.getThrown(); t != null; t = t.getCause()) {
                text.append(' ').append(t.getMessage());
            }
            for (String secret : secrets) {
                assertFalse(text.toString().contains(secret), "로그에 비밀값이 찍혔다: " + record.getMessage());
            }
        }
    }

    static DataSource connect() {
        String url = System.getenv().getOrDefault("POSTGRES_URL", "jdbc:postgresql://127.0.0.1:15432/" + DATABASE);
        PGSimpleDataSource source = new PGSimpleDataSource();
        source.setUrl(url);
        String user = System.getenv("POSTGRES_USER");
        String secret = System.getenv("POSTGRES_PASSWORD");
        if (user != null) {
            source.setUser(user);
        }
        if (secret != null) {
            source.setPassword(secret);
        }
        return source;
    }

    private static final class CapturingHandler extends Handler {
        final List<LogRecord> records = java.util.Collections.synchronizedList(new ArrayList<>());

        @Override
        public void publish(LogRecord record) {
            records.add(record);
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    }
}
