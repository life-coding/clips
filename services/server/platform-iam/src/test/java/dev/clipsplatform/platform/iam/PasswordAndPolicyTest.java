package dev.clipsplatform.platform.iam;

// 해시(AC-D5·AC-N1), 비밀번호 정책(AC-R2), IP 속도 제한(AC-N8), 임시 비밀번호, 로그용 값 정리. DB 없이 돈다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.OptionalInt;
import org.junit.jupiter.api.Test;

class PasswordAndPolicyTest {

    private static final int FAST = PasswordHasher.MIN_ITERATIONS;

    @Test
    void hashVerifiesOnlyTheSamePassword() {
        PasswordHasher hasher = new PasswordHasher(FAST);
        String password = TestPasswords.fresh();
        String stored = hasher.hash(password);
        assertTrue(stored.startsWith("pbkdf2-sha256$" + FAST + "$"), "형식에 알고리즘·반복 수가 있다");
        assertFalse(stored.contains(password), "원문이 저장값에 없다");
        assertTrue(hasher.verify(password, stored).matches());
        assertFalse(hasher.verify(TestPasswords.fresh(), stored).matches());
        assertNotEquals(stored, hasher.hash(password), "솔트가 계정·해시마다 다르다");
    }

    @Test
    void lowerStoredIterationsAskForRehash() {
        String password = TestPasswords.fresh();
        String weak = new PasswordHasher(FAST).hash(password);
        PasswordHasher stronger = new PasswordHasher(FAST * 2);
        assertTrue(stronger.verify(password, weak).needsRehash());
        assertFalse(stronger.verify(TestPasswords.fresh(), weak).needsRehash(), "틀렸으면 다시 해시하지 않는다");
    }

    @Test
    void malformedOrCheapStoredHashesNeverMatch() {
        PasswordHasher hasher = new PasswordHasher(FAST);
        String password = TestPasswords.fresh();
        String stored = hasher.hash(password);
        String[] parts = stored.split("\\$");
        // 반복 수를 하한 아래로 바꾼 저장값(공격자가 DB에 싼 해시를 넣는 경우)은 맞지 않음이다.
        String cheap = parts[0] + "$1$" + parts[2] + "$" + parts[3];
        for (String broken : List.of("", "plain", "pbkdf2-sha256$x$y$z", cheap, "md5$1000$aa$bb")) {
            assertFalse(hasher.verify(password, broken).matches(), broken);
        }
        assertThrows(IllegalArgumentException.class, () -> new PasswordHasher(10));
    }

    @Test
    void policyReportsEveryBrokenRuleWithoutEchoingThePassword() {
        SecuritySettings.PasswordPolicy policy = SecuritySettings.defaults().password();
        String shortOne = "Ab1";
        List<String> reasons = policy.violations(shortOne, "operator");
        assertTrue(reasons.stream().anyMatch(reason -> reason.contains("최소")));
        assertTrue(reasons.stream().noneMatch(reason -> reason.contains(shortOne)), "사유에 비밀번호를 담지 않는다");
        assertFalse(policy.violations("lowercaseonlyletters", "x1y").isEmpty(), "2종 미만");
        assertFalse(policy.violations("Xoperator" + "9z9z9", "operator").isEmpty(), "로그인 ID 포함");
        assertFalse(policy.violations("Abcd1" + "1111" + "xyz", "user").isEmpty(), "같은 문자 4연속");
        assertFalse(policy.violations("A1" + "b".repeat(130), "user").isEmpty(), "128자 초과");
        assertTrue(policy.violations(TestPasswords.fresh(), "user").isEmpty());
    }

    @Test
    void settingsRejectValuesOutsideTheContractRanges() {
        assertThrows(IllegalArgumentException.class, () -> new SecuritySettings.PasswordPolicy(7, 2, 2,
                OptionalInt.of(90)));
        assertThrows(IllegalArgumentException.class, () -> new SecuritySettings.LockoutPolicy(2, OptionalInt.of(10)));
        assertThrows(IllegalArgumentException.class, () -> new SecuritySettings.SessionPolicy(5, 12));
        assertThrows(IllegalArgumentException.class, () -> new SecuritySettings(
                SecuritySettings.defaults().password(), SecuritySettings.defaults().lockout(),
                SecuritySettings.defaults().session(), 182, java.util.Optional.empty()), "감사 보관 하한 183일");
    }

    @Test
    void rateLimiterAllowsTwentyPerMinutePerIp() {
        MutableClock clock = new MutableClock();
        LoginRateLimiter limiter = new LoginRateLimiter(clock);
        for (int i = 0; i < LoginRateLimiter.ATTEMPTS_PER_WINDOW; i++) {
            assertTrue(limiter.tryAcquire("192.0.2.1"), "시도 " + i);
        }
        assertFalse(limiter.tryAcquire("192.0.2.1"), "21번째는 거절");
        assertTrue(limiter.tryAcquire("192.0.2.2"), "다른 IP는 따로 센다");
        clock.advance(Duration.ofMinutes(1));
        assertTrue(limiter.tryAcquire("192.0.2.1"), "다음 창");
    }

    @Test
    void temporaryPasswordsSatisfyTheStrictestPolicy() {
        Secrets secrets = new Secrets();
        SecuritySettings.PasswordPolicy strictest = new SecuritySettings.PasswordPolicy(20, 4, 10, OptionalInt.empty());
        for (int i = 0; i < 200; i++) {
            String temporary = secrets.temporaryPassword("admin", strictest);
            assertEquals(Secrets.TEMPORARY_PASSWORD_LENGTH, temporary.length());
            assertTrue(strictest.violations(temporary, "admin").isEmpty());
        }
        assertTrue(Secrets.TOKEN.matcher(secrets.token()).matches(), "세션 식별자 256비트 base64url");
        assertEquals(64, Secrets.sessionHash(secrets.token()).length());
    }

    @Test
    void logValuesAreDefanged() {
        assertEquals("admin?evil", LogSafe.text("admin\nevil"));
        assertEquals("-", LogSafe.text(""));
        assertTrue(LogSafe.text("a".repeat(500)).length() <= LogSafe.MAX_CHARS + 1);
    }

    @Test
    void auditJsonEscapesHumanInput() {
        String json = new AuditJson().put("display_name", "a\"b\\c\nd\u0001").masked("secret").json();
        assertEquals("{\"display_name\":\"a\\\"b\\\\c\\nd\\u0001\",\"secret\":\"***\"}", json);
    }
}
