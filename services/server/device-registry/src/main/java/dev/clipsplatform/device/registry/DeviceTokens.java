package dev.clipsplatform.device.registry;

// HTTP 수집 토큰 만들기와 해시 (spec/openapi/device-registry.yaml issueDeviceToken "규칙").

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

/** 토큰 원문·번호·해시. 스레드 안전하다(SecureRandom은 스레드 안전하다). */
final class DeviceTokens {

    /** spec: 원문은 32바이트 난수. base64url(패딩 없음)로 43자. */
    static final int TOKEN_BYTES = 32;

    /** 토큰 번호(불투명). 16바이트면 22자이고 겹칠 걱정이 없다. 원문과 무관한 따로 뽑은 난수다. */
    private static final int ID_BYTES = 16;

    /** 토큰·번호는 추측할 수 없어야 한다(docs/coding-rules.md §3.6). */
    private final SecureRandom random = new SecureRandom();

    /** 새 원문. 43자 base64url. */
    String newToken() {
        return encode(TOKEN_BYTES);
    }

    /** 새 토큰 번호. */
    String newId() {
        return encode(ID_BYTES);
    }

    /** spec: 저장은 {@code SHA-256(원문)}의 소문자 16진수. */
    static String sha256Hex(String token) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(token.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException e) {
            // 모든 JDK가 SHA-256을 갖는다(java.security.MessageDigest 명세). 없으면 실행 환경이 깨진 것이다.
            throw new IllegalStateException("SHA-256이 없는 JDK", e);
        }
    }

    private String encode(int bytes) {
        byte[] value = new byte[bytes];
        random.nextBytes(value);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }
}
