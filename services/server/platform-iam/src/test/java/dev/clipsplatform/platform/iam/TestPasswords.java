package dev.clipsplatform.platform.iam;

// 테스트 비밀번호는 실행 중에 만든다 — 저장소에 비밀번호 상수를 두지 않는다(비밀정보 스캔, 작업 P3 완료 기준).

import java.security.SecureRandom;
import java.util.Base64;

final class TestPasswords {

    private static final SecureRandom RANDOM = new SecureRandom();

    private TestPasswords() {
    }

    /** 기본 정책(10자, 2종, 같은 문자 4연속 금지)을 지키는 새 값. 로그인 ID를 담지 않는다. */
    static String fresh() {
        SecuritySettings.PasswordPolicy policy = SecuritySettings.defaults().password();
        while (true) {
            byte[] bytes = new byte[12];
            RANDOM.nextBytes(bytes);
            String candidate = "Q" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes) + "7";
            if (policy.violations(candidate, "admin").isEmpty()) {
                return candidate;
            }
        }
    }
}
