package dev.clipsplatform.platform.iam;

// 보안 정책 (docs/spec/access.md §4.3.2·§4.3.3, spec/openapi/access.yaml SecuritySettings). 범위는 계약과 같다.

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * 보안 정책 전체(행 하나). 불변이다.
 *
 * @param password 비밀번호 정책
 * @param lockout 잠금 정책
 * @param session 세션 정책
 * @param auditRetentionDays 감사 보관 일수(183~3650, ADR-0006 §4)
 * @param updatedAt 마지막으로 바꾼 시각. 응답에만 쓴다
 */
public record SecuritySettings(PasswordPolicy password, LockoutPolicy lockout, SessionPolicy session,
        int auditRetentionDays, Optional<Instant> updatedAt) {

    /** 감사 보관 하한(6개월)·상한(입력 방어) — access.yaml AuditRetentionPolicy. */
    static final int MIN_RETENTION_DAYS = 183;
    static final int MAX_RETENTION_DAYS = 3650;

    public SecuritySettings {
        java.util.Objects.requireNonNull(password, "password");
        java.util.Objects.requireNonNull(lockout, "lockout");
        java.util.Objects.requireNonNull(session, "session");
        java.util.Objects.requireNonNull(updatedAt, "updatedAt");
        range("audit.retention_days", auditRetentionDays, MIN_RETENTION_DAYS, MAX_RETENTION_DAYS);
    }

    /** 계약의 기본값(AC-D6·D7·D8, 보관 365일). */
    public static SecuritySettings defaults() {
        return new SecuritySettings(new PasswordPolicy(10, 2, 2, OptionalInt.of(90)),
                new LockoutPolicy(5, OptionalInt.of(10)), new SessionPolicy(30, 12), 365, Optional.empty());
    }

    /**
     * 비밀번호 정책 (AC-D6). 고정 규칙(최대 128자, 로그인 ID 포함 금지, 같은 문자 4번 연속 금지)은 {@link #violations}가 본다.
     *
     * @param minLength 최소 길이 8~64
     * @param minCharClasses 영문 대·소, 숫자, 특수 중 몇 종 이상(1~4)
     * @param history 직전 몇 개를 다시 쓰지 못하나(0~10)
     * @param maxAgeDays 변경 주기(1~365일). 비었으면 끔
     */
    public record PasswordPolicy(int minLength, int minCharClasses, int history, OptionalInt maxAgeDays) {

        /** 최대 길이(고정) — 해시 비용 폭탄 방지(access.md §4.3.2). */
        public static final int MAX_LENGTH = 128;

        /** 같은 문자가 이만큼 이어지면 거절한다(고정). */
        static final int MAX_REPEAT = 4;

        public PasswordPolicy {
            range("password.min_length", minLength, 8, 64);
            range("password.min_char_classes", minCharClasses, 1, 4);
            range("password.history", history, 0, 10);
            java.util.Objects.requireNonNull(maxAgeDays, "maxAgeDays");
            if (maxAgeDays.isPresent()) {
                range("password.max_age_days", maxAgeDays.getAsInt(), 1, 365);
            }
        }

        /**
         * 이력과 상관없는 규칙을 본다. 재사용 검사는 해시를 맞춰 봐야 해서 {@link IamService}가 따로 한다.
         *
         * @param candidate 새 비밀번호
         * @param loginId 그 계정의 로그인 ID(소문자)
         * @return 어긴 규칙(access.yaml {@code errors[].reason}). 없으면 빈 목록. <b>비밀번호 자체를 담지 않는다</b>
         */
        public List<String> violations(String candidate, String loginId) {
            List<String> reasons = new ArrayList<>();
            int length = candidate.codePointCount(0, candidate.length());
            if (length < minLength) {
                reasons.add("최소 " + minLength + "자다");
            }
            if (length > MAX_LENGTH) {
                reasons.add("최대 " + MAX_LENGTH + "자다");
            }
            if (charClasses(candidate) < minCharClasses) {
                reasons.add("영문 대문자·소문자·숫자·특수 문자 중 " + minCharClasses + "종 이상을 섞는다");
            }
            if (!loginId.isEmpty() && candidate.toLowerCase(Locale.ROOT).contains(loginId)) {
                reasons.add("로그인 ID를 넣을 수 없다");
            }
            if (hasRepeat(candidate)) {
                reasons.add("같은 문자를 " + MAX_REPEAT + "번 이상 잇달아 쓸 수 없다");
            }
            return reasons;
        }

        private static int charClasses(String candidate) {
            boolean upper = false;
            boolean lower = false;
            boolean digit = false;
            boolean other = false;
            for (int i = 0; i < candidate.length(); i++) {
                char c = candidate.charAt(i);
                if (c >= 'A' && c <= 'Z') {
                    upper = true;
                } else if (c >= 'a' && c <= 'z') {
                    lower = true;
                } else if (c >= '0' && c <= '9') {
                    digit = true;
                } else {
                    other = true;
                }
            }
            return (upper ? 1 : 0) + (lower ? 1 : 0) + (digit ? 1 : 0) + (other ? 1 : 0);
        }

        private static boolean hasRepeat(String candidate) {
            int run = 1;
            for (int i = 1; i < candidate.length(); i++) {
                run = candidate.charAt(i) == candidate.charAt(i - 1) ? run + 1 : 1;
                if (run >= MAX_REPEAT) {
                    return true;
                }
            }
            return false;
        }
    }

    /**
     * 잠금 정책 (AC-D7). 출발지 IP 속도 제한은 고정이라 여기 없다({@link LoginRateLimiter}).
     *
     * @param threshold 연속 실패 몇 번에 잠그나(3~10)
     * @param durationMinutes 잠금 시간(1~10080분). 비었으면 무기한 — 최상위 관리자만 푼다
     */
    public record LockoutPolicy(int threshold, OptionalInt durationMinutes) {

        public LockoutPolicy {
            range("lockout.threshold", threshold, 3, 10);
            java.util.Objects.requireNonNull(durationMinutes, "durationMinutes");
            if (durationMinutes.isPresent()) {
                range("lockout.duration_minutes", durationMinutes.getAsInt(), 1, 10_080);
            }
        }

        /** 지금 잠그면 풀리는 시각. 무기한이면 빈 값. */
        Optional<Instant> until(Instant now) {
            return durationMinutes.isPresent()
                    ? Optional.of(now.plus(Duration.ofMinutes(durationMinutes.getAsInt()))) : Optional.empty();
        }
    }

    /**
     * 세션 정책 (AC-D8). 계정당 동시 세션 5개, 벽걸이 최대 7일은 고정이다.
     *
     * @param idleMinutes 유휴 만료(10~120분)
     * @param maxHours 최대 시간(1~24시간)
     */
    public record SessionPolicy(int idleMinutes, int maxHours) {

        public SessionPolicy {
            range("session.idle_minutes", idleMinutes, 10, 120);
            range("session.max_hours", maxHours, 1, 24);
        }

        Duration idle() {
            return Duration.ofMinutes(idleMinutes);
        }

        Duration max() {
            return Duration.ofHours(maxHours);
        }
    }

    private static void range(String name, int value, int min, int max) {
        if (value < min || value > max) {
            throw new IllegalArgumentException(name + "는 " + min + "~" + max + "다: " + value);
        }
    }
}
