package dev.clipsplatform.platform.iam;

// 로그인·비밀번호 변경의 결과 (docs/spec/access.md §4.3.4, access.yaml "로그인").

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 결과. 실패 사유는 <b>호출자에게 보일 만큼만</b> 가른다 — 없는 ID·틀린 비밀번호·비활성 계정은 모두
 * {@link Status#INVALID_CREDENTIALS}다(AC-N6). 세밀한 사유는 서버 운영 로그에만 남는다.
 *
 * @param status 결과
 * @param session 성공이면 새 세션
 * @param lockedUntil {@link Status#LOCKED}면 풀리는 시각. 무기한이면 빈 값
 * @param violations {@link Status#POLICY_VIOLATION}이면 어긴 규칙
 */
public record LoginResult(Status status, Optional<IssuedSession> session, Optional<Instant> lockedUntil,
        List<String> violations) {

    /** 결과 종류. */
    public enum Status {
        /** 성공. 새 세션이 있다. */
        SUCCESS,
        /** ID 또는 비밀번호가 틀렸다(없는 ID·비활성 포함) — 401. */
        INVALID_CREDENTIALS,
        /** 잠겼다. 비밀번호가 맞을 때만 — 403. */
        LOCKED,
        /** 출발지 IP 속도 제한 — 429. */
        RATE_LIMITED,
        /** 비밀번호 변경: 현재 비밀번호가 틀렸다 — 422. */
        CURRENT_PASSWORD_MISMATCH,
        /** 비밀번호 변경: 새 비밀번호가 정책에 맞지 않는다 — 422. */
        POLICY_VIOLATION
    }

    public LoginResult {
        violations = List.copyOf(violations);
        if ((status == Status.SUCCESS) != session.isPresent()) {
            throw new IllegalArgumentException("세션은 성공에만 있다");
        }
    }

    static LoginResult success(IssuedSession session) {
        return new LoginResult(Status.SUCCESS, Optional.of(session), Optional.empty(), List.of());
    }

    static LoginResult failure(Status status) {
        return new LoginResult(status, Optional.empty(), Optional.empty(), List.of());
    }

    static LoginResult locked(Optional<Instant> until) {
        return new LoginResult(Status.LOCKED, Optional.empty(), until, List.of());
    }

    static LoginResult policy(List<String> violations) {
        return new LoginResult(Status.POLICY_VIOLATION, Optional.empty(), Optional.empty(), violations);
    }
}
