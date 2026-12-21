package dev.clipsplatform.platform.iam;

// 인증된 주체 (docs/spec/access.md §4.1 "세션 ──▶ 주체"). 세션에 붙은 계정 종류·권한 집합으로 메모리에서 판정한다(AC-N12).

import dev.clipsplatform.platform.authz.AccountKind;
import dev.clipsplatform.platform.authz.Authorizer;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;

/**
 * 요청 하나의 주체. 불변이다. <b>세션 식별자를 담지 않는다</b> — 로그·오류에 주체를 찍어도 세션이 새지 않게(AC-N7).
 *
 * @param userId 계정 내부 ID(감사 actor.id)
 * @param tenantId 테넌트. MVP는 0(ADR-0002)
 * @param loginId 로그인 ID
 * @param displayName 이름
 * @param email 메일
 * @param kind 계정 종류
 * @param permissions 권한 집합(access.md §4.3.1 — 저장된 값)
 * @param mustChangePassword 비밀번호를 바꿔야 한다(1회용·임시 비밀번호이거나 변경 주기가 지났다, AC-R3)
 * @param passwordExpiresAt 변경 주기로 만료되는 시각. 주기를 껐으면 빈 값
 * @param kiosk 벽걸이 세션
 * @param sessionId 세션 표시용 ID(쿠키로 쓸 수 없다)
 * @param expiresAt 세션이 늦어도 끝나는 시각
 * @param idleTimeout 유휴 만료 길이. 벽걸이면 빈 값
 */
public record Principal(String userId, long tenantId, String loginId, String displayName, Optional<String> email,
        AccountKind kind, Set<String> permissions, boolean mustChangePassword, Optional<Instant> passwordExpiresAt,
        boolean kiosk, String sessionId, Instant expiresAt, Optional<Duration> idleTimeout)
        implements Authorizer.Subject {

    public Principal {
        permissions = Set.copyOf(permissions);
        java.util.Objects.requireNonNull(email, "email");
        java.util.Objects.requireNonNull(passwordExpiresAt, "passwordExpiresAt");
        java.util.Objects.requireNonNull(idleTimeout, "idleTimeout");
    }
}
