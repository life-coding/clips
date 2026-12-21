package dev.clipsplatform.platform.iam;

// 세션 식별자·내부 ID·임시 비밀번호 만들기와 세션 해시 (docs/spec/access.md AC-N2, docs/coding-rules.md §3.6 암호학적 난수).

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.regex.Pattern;

/** 난수 값을 만든다. 스레드 안전하다({@link SecureRandom}은 스레드 안전하다). */
final class Secrets {

    /** 세션 식별자 256비트(AC-N2). */
    private static final int TOKEN_BYTES = 32;

    /** base64url(패딩 없음) 32바이트 = 43자. 쿠키 값 모양 검사에 쓴다. */
    static final Pattern TOKEN = Pattern.compile("^[A-Za-z0-9_-]{43}$");

    /** 내부 ID 128비트 — 추측할 수 없고 겹치지 않는다. */
    private static final int ID_BYTES = 16;

    /** 1회용·임시 비밀번호 길이(access.md §4.3.5 "무작위 20자"). */
    static final int TEMPORARY_PASSWORD_LENGTH = 20;

    /**
     * 임시 비밀번호 글자. 헷갈리는 글자(0·O·1·l·I)를 뺐다 — 사람이 화면·파일에서 읽어 옮겨 적는다.
     * 특수 문자는 셸·URL에서 말썽이 적은 것만 둔다.
     */
    private static final String UPPER = "ABCDEFGHJKLMNPQRSTUVWXYZ";
    private static final String LOWER = "abcdefghijkmnopqrstuvwxyz";
    private static final String DIGIT = "23456789";
    private static final String SPECIAL = "-_.!@#%+=";
    private static final String ALL = UPPER + LOWER + DIGIT + SPECIAL;

    private final SecureRandom random = new SecureRandom();

    /** 새 세션 식별자. */
    String token() {
        return encode(TOKEN_BYTES);
    }

    /** 새 내부 ID(계정·세션 표시용). */
    String id() {
        // 영숫자로 시작하게 접두어를 붙인다 — base64url 첫 글자가 "-"·"_"이면 다른 모듈의 ID 규칙(예: 알람 Operator.ID)이
        // 받지 않는다.
        return "u" + encode(ID_BYTES);
    }

    /**
     * 새 임시 비밀번호. 네 문자 종류를 모두 넣는다 — 정책의 문자 종류 하한을 4까지 올려도 통과하게. 같은 문자 연속(4번)과
     * 로그인 ID 포함은 정책이 막으므로 그런 값이 나오면 다시 만든다.
     *
     * @param loginId 이 비밀번호를 쓸 계정의 로그인 ID(소문자)
     */
    String temporaryPassword(String loginId, SecuritySettings.PasswordPolicy policy) {
        while (true) {
            char[] chars = new char[TEMPORARY_PASSWORD_LENGTH];
            chars[0] = pick(UPPER);
            chars[1] = pick(LOWER);
            chars[2] = pick(DIGIT);
            chars[3] = pick(SPECIAL);
            for (int i = 4; i < chars.length; i++) {
                chars[i] = pick(ALL);
            }
            // 종류별 첫 글자가 늘 앞 네 칸에 있지 않게 섞는다(Fisher–Yates).
            for (int i = chars.length - 1; i > 0; i--) {
                int j = random.nextInt(i + 1);
                char swap = chars[i];
                chars[i] = chars[j];
                chars[j] = swap;
            }
            String candidate = new String(chars);
            if (policy.violations(candidate, loginId).isEmpty()) {
                return candidate;
            }
        }
    }

    private char pick(String alphabet) {
        return alphabet.charAt(random.nextInt(alphabet.length()));
    }

    private String encode(int bytes) {
        byte[] buffer = new byte[bytes];
        random.nextBytes(buffer);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(buffer);
    }

    /**
     * 세션 식별자의 저장용 해시(SHA-256, 16진수 소문자 64자). 식별자가 256비트 난수라 솔트·느린 해시가 필요 없다 —
     * 무차별 대입할 공간이 없다.
     */
    static String sessionHash(String token) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII));
            return HexFormat.of().formatHex(digest).toLowerCase(Locale.ROOT);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256을 쓸 수 없다", e);
        }
    }
}
