package dev.clipsplatform.platform.iam;

// 비밀번호 해시 (docs/spec/access.md §4.3.2 "해시", AC-D5·AC-N1). JDK 내장 PBKDF2-HMAC-SHA256이라 새 의존성이 없다.

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * 비밀번호를 해시하고 맞춰 본다. 스레드 안전하다.
 *
 * <p>저장 형식: {@code pbkdf2-sha256$<반복>$<솔트 base64>$<해시 base64>}. 알고리즘과 반복 수를 함께 적는 이유는 기준을
 * 올리거나(반복 수) 알고리즘을 바꿀 때(Argon2id) 로그인하면서 옮겨 가려는 것이다({@link Verification#needsRehash()}).
 */
public final class PasswordHasher {

    /** 운영 반복 수(AC-D5). 개발 PC에서 한 번에 수백 ms — 무차별 대입을 느리게 하는 것이 목적이다. */
    public static final int PRODUCTION_ITERATIONS = 600_000;

    /**
     * 받아 줄 반복 수 하한. 테스트가 빠르게 돌려고 낮추는 값의 바닥이기도 하다. 저장된 값이 이보다 작으면 손상으로 보고
     * 맞지 않음으로 답한다 — 공격자가 DB에 반복 1회짜리 해시를 넣어 검증을 싸게 만드는 길을 막는다.
     */
    static final int MIN_ITERATIONS = 1_000;

    /**
     * 받아 줄 반복 수 상한. 저장된 값이 이보다 크면 손상으로 본다 — 한 번의 로그인이 CPU를 몇 분씩 태우지 않게.
     */
    static final int MAX_ITERATIONS = 10_000_000;

    private static final String ALGORITHM = "PBKDF2WithHmacSHA256";
    private static final String PREFIX = "pbkdf2-sha256";
    /** 솔트 16바이트(AC-D5). */
    private static final int SALT_BYTES = 16;
    /** 해시 길이 256비트 — HMAC-SHA256 출력 하나다. 더 길게 뽑으면 공격자보다 방어자만 느려진다. */
    private static final int HASH_BITS = 256;

    private final int iterations;
    private final SecureRandom random = new SecureRandom();
    /** 없는 계정에도 같은 시간이 걸리게 맞춰 볼 해시(access.md §4.3.4 2번). 시작할 때 한 번 만든다. */
    private final String dummy;

    /**
     * @param iterations 새로 만드는 해시의 반복 수. 운영은 {@link #PRODUCTION_ITERATIONS}
     */
    public PasswordHasher(int iterations) {
        if (iterations < MIN_ITERATIONS || iterations > MAX_ITERATIONS) {
            throw new IllegalArgumentException("반복 수는 " + MIN_ITERATIONS + "~" + MAX_ITERATIONS + "다: " + iterations);
        }
        this.iterations = iterations;
        byte[] filler = new byte[24];
        random.nextBytes(filler);
        this.dummy = hash(Base64.getEncoder().encodeToString(filler));
    }

    /** 새 솔트로 해시한다. */
    public String hash(String password) {
        byte[] salt = new byte[SALT_BYTES];
        random.nextBytes(salt);
        byte[] derived = derive(password, salt, iterations);
        Base64.Encoder encoder = Base64.getEncoder().withoutPadding();
        return PREFIX + "$" + iterations + "$" + encoder.encodeToString(salt) + "$" + encoder.encodeToString(derived);
    }

    /**
     * 맞춰 본 결과.
     *
     * @param matches 맞다
     * @param needsRehash 맞았고, 저장된 반복 수가 지금 기준보다 낮다 — 호출자가 새 해시로 바꿔 적는다
     */
    public record Verification(boolean matches, boolean needsRehash) {
    }

    /**
     * 맞춰 본다. 비교는 상수 시간이다(AC-N1).
     *
     * @param password 입력한 비밀번호
     * @param stored 저장된 해시. 모양이 틀렸으면 맞지 않음이다(예외를 던지지 않는다 — 로그인 응답을 가르지 않게)
     */
    public Verification verify(String password, String stored) {
        String[] parts = stored.split("\\$", -1);
        if (parts.length != 4 || !PREFIX.equals(parts[0])) {
            return new Verification(false, false);
        }
        int storedIterations;
        byte[] salt;
        byte[] expected;
        try {
            storedIterations = Integer.parseInt(parts[1]);
            Base64.Decoder decoder = Base64.getDecoder();
            salt = decoder.decode(parts[2]);
            expected = decoder.decode(parts[3]);
        } catch (IllegalArgumentException e) {
            // 손상된 저장값. 맞지 않음으로 답하고 원인을 따로 알리지 않는다(값을 로그에 남기지 않는다).
            return new Verification(false, false);
        }
        if (storedIterations < MIN_ITERATIONS || storedIterations > MAX_ITERATIONS
                || salt.length == 0 || expected.length != HASH_BITS / 8) {
            return new Verification(false, false);
        }
        byte[] actual = derive(password, salt, storedIterations);
        boolean matches = MessageDigest.isEqual(actual, expected);
        Arrays.fill(actual, (byte) 0);
        return new Verification(matches, matches && storedIterations < iterations);
    }

    /**
     * 없는 계정·비활성 계정에도 해시 한 번만큼 시간을 쓴다. 응답 시간으로 ID가 있는지 알 수 없게(access.md §4.3.4 2번).
     */
    public void burn(String password) {
        verify(password, dummy);
    }

    private static byte[] derive(String password, byte[] salt, int iterations) {
        char[] chars = password.toCharArray();
        PBEKeySpec spec = new PBEKeySpec(chars, salt, iterations, HASH_BITS);
        try {
            return SecretKeyFactory.getInstance(ALGORITHM).generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException e) {
            // JDK에 늘 있는 알고리즘이다. 없으면 실행 환경이 깨졌다.
            throw new IllegalStateException(ALGORITHM + "를 쓸 수 없다", e);
        } finally {
            spec.clearPassword();
            Arrays.fill(chars, '\0');
        }
    }
}
