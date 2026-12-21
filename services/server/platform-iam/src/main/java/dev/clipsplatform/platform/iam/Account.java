package dev.clipsplatform.platform.iam;

// 계정 하나 — 최상위 관리자가 보는 모양 (spec/openapi/access.yaml User, docs/spec/access.md §4.3.1). 비밀번호 해시를 담지 않는다.

import dev.clipsplatform.platform.authz.AccountKind;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 계정. 불변이다.
 *
 * @param userId 내부 ID
 * @param tenantId 테넌트
 * @param loginId 로그인 ID(소문자)
 * @param displayName 이름
 * @param email 메일
 * @param kind 종류
 * @param permissions 권한 집합(저장된 값)
 * @param active {@code state = active}
 * @param mustChangePassword 다음 로그인에 변경 강제
 * @param failedCount 연속 로그인 실패 수
 * @param locked 지금 잠겼나(자동 해제 시각이 지났으면 {@code false})
 * @param lockedUntil 잠긴 동안 자동으로 풀리는 시각. 안 잠겼거나 무기한이면 빈 값
 * @param lastLoginAt 마지막 로그인
 * @param lastLoginIp 마지막 로그인 출발지
 * @param passwordChangedAt 비밀번호를 바꾼 시각
 * @param createdAt 만든 시각
 * @param updatedAt 바꾼 시각
 * @param disabledAt 비활성화한 시각
 */
public record Account(String userId, long tenantId, String loginId, String displayName, Optional<String> email,
        AccountKind kind, List<String> permissions, boolean active, boolean mustChangePassword, int failedCount,
        boolean locked, Optional<Instant> lockedUntil, Optional<Instant> lastLoginAt, Optional<String> lastLoginIp,
        Optional<Instant> passwordChangedAt, Instant createdAt, Optional<Instant> updatedAt,
        Optional<Instant> disabledAt) {

    public Account {
        permissions = List.copyOf(permissions);
    }

    /**
     * 세션 하나 — 계정 상세의 목록 (access.yaml SessionSummary). <b>세션 식별자를 담지 않는다</b>(AC-N2·N7).
     *
     * @param id 표시용 ID
     * @param kiosk 벽걸이
     * @param createdAt 만든 시각
     * @param lastSeenAt 사람이 한 마지막 요청
     * @param expiresAt 늦어도 끝나는 시각(지금 정책으로 계산)
     * @param sourceIp 출발지
     * @param userAgent 표시용 브라우저 정보(256자에서 자름)
     */
    public record SessionSummary(String id, boolean kiosk, Instant createdAt, Instant lastSeenAt, Instant expiresAt,
            Optional<String> sourceIp, Optional<String> userAgent) {
    }

    /**
     * 계정 + 살아 있는 세션 (access.yaml UserDetail).
     *
     * @param account 계정
     * @param sessions 최근 순
     */
    public record Detail(Account account, List<SessionSummary> sessions) {

        public Detail {
            sessions = List.copyOf(sessions);
        }
    }

    /**
     * 계정 + 임시 비밀번호 (access.yaml UserWithTemporaryPassword). 임시 비밀번호는 <b>이 값에만</b> 있다(AC-R7).
     *
     * @param account 계정
     * @param temporaryPassword 임시 비밀번호. 로그·감사에 쓰지 않는다(AC-N7)
     */
    public record WithTemporaryPassword(Account account, String temporaryPassword) {

        /** 임시 비밀번호를 담지 않는다(이 값을 통째로 찍어도 새지 않게). */
        @Override
        public String toString() {
            return "WithTemporaryPassword[account=" + account.userId() + ", temporaryPassword=***]";
        }
    }

    /**
     * 목록 한 쪽.
     *
     * @param accounts 로그인 ID 순
     * @param nextAfter 다음 쪽의 시작(이 로그인 ID 다음). 더 없으면 빈 값
     */
    public record Page(List<Account> accounts, Optional<String> nextAfter) {

        public Page {
            accounts = List.copyOf(accounts);
        }
    }
}
