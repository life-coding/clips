package dev.clipsplatform.data.alerting;

// 채널 비밀 값(SMTP 비밀번호, Webhook 서명 키·추가 헤더 값)의 저장 암호화 (AL-N9 "암호화 저장").
//
// AES-256-GCM. 키는 설정(환경 변수)으로 받는다 — DB 백업만 새어도 비밀 값은 읽을 수 없게. 키를 잃으면 비밀 값을 다시 넣어야
// 한다(복호화 실패는 "비밀 값 없음"으로 다뤄 발송이 auth_failed 등으로 실패한다 — 조용히 틀린 키로 보내지 않는다).

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Optional;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** 비밀 값 상자. 스레드 안전하다(요청마다 Cipher를 새로 만든다). */
public final class SecretBox {

    /** AES-256 키 길이(바이트). */
    public static final int KEY_BYTES = 32;

    /** GCM 권장 IV 길이(NIST SP 800-38D §8.2). */
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    /** 저장 형식의 판. 방식을 바꾸면 v2로 올리고 읽기는 둘 다 한다. */
    private static final String PREFIX = "v1:";

    private final SecretKeySpec key;
    private final SecureRandom random = new SecureRandom();

    private SecretBox(byte[] key) {
        this.key = new SecretKeySpec(key, "AES");
    }

    /**
     * @param base64Key Base64로 적은 32바이트 키
     * @throws IllegalArgumentException 키가 Base64가 아니거나 32바이트가 아니다(키 값은 메시지에 넣지 않는다)
     */
    public static SecretBox of(String base64Key) {
        byte[] key;
        try {
            key = Base64.getDecoder().decode(base64Key.strip());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("비밀 값 암호화 키가 Base64가 아니다");
        }
        if (key.length != KEY_BYTES) {
            throw new IllegalArgumentException("비밀 값 암호화 키는 32바이트(AES-256)다");
        }
        return new SecretBox(key);
    }

    /** 프로세스가 살아 있는 동안만 쓰는 임의 키. 키를 설정하지 않은 개발 실행용 — 재기동하면 비밀 값을 다시 넣어야 한다. */
    public static SecretBox ephemeral() {
        try {
            KeyGenerator generator = KeyGenerator.getInstance("AES");
            generator.init(KEY_BYTES * 8);
            return new SecretBox(generator.generateKey().getEncoded());
        } catch (NoSuchAlgorithmException e) {
            // 모든 JDK가 AES를 갖는다. 없으면 실행 환경이 깨진 것이다.
            throw new IllegalStateException("AES 키 생성 실패", e);
        }
    }

    /** 암호화(AES-GCM, 매번 새 IV). 전송 규칙의 클라이언트 개인 키(data-forwarding, FW-D9)도 같은 방식으로 둔다. */
    public String seal(String plain) {
        try {
            byte[] iv = new byte[IV_BYTES];
            random.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            byte[] sealed = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            return PREFIX + Base64.getEncoder().encodeToString(ByteBuffer.allocate(iv.length + sealed.length).put(iv)
                    .put(sealed).array());
        } catch (GeneralSecurityException e) {
            // 모든 JDK가 AES/GCM을 갖는다. 없으면 실행 환경이 깨진 것이다.
            throw new IllegalStateException("AES/GCM 암호화 실패", e);
        }
    }

    /** 복호화. 형식이 틀렸거나 키가 다르면(인증 태그 불일치) 빈 값. */
    public Optional<String> open(String sealed) {
        if (!sealed.startsWith(PREFIX)) {
            return Optional.empty();
        }
        try {
            byte[] bytes = Base64.getDecoder().decode(sealed.substring(PREFIX.length()));
            if (bytes.length <= IV_BYTES) {
                return Optional.empty();
            }
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, bytes, 0, IV_BYTES));
            return Optional.of(new String(cipher.doFinal(bytes, IV_BYTES, bytes.length - IV_BYTES),
                    StandardCharsets.UTF_8));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            // 키가 바뀌었거나 값이 깨졌다. 비밀 값이 없는 것으로 다룬다(위 머리 주석).
            return Optional.empty();
        }
    }
}
