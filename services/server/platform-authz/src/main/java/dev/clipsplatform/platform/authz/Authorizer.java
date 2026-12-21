package dev.clipsplatform.platform.authz;

// 굵은 판정 allows(주체, 분류) (docs/spec/access.md §4.5.3 3단계). MVP 다음에는 check(주체, 권한 문자열, 범위)가 된다.

import java.util.Set;

/**
 * 판정. 상태가 없고 스레드 안전하다.
 *
 * <p>요청마다 DB를 부르지 않는다(AC-N12) — 주체가 들고 온 권한 집합만 본다.
 */
public final class Authorizer {

    private Authorizer() {
    }

    /** 판정 대상 주체. 인증을 마친 쪽이 만든다. */
    public interface Subject {

        /**
         * 권한 집합. MVP 값은 굵은 권한 이름({@code view}·{@code change}·{@code export}·{@code account})이다.
         * 모르는 값은 무시된다(access.yaml {@code Permission} — 열거로 닫지 않는다).
         */
        Set<String> permissions();
    }

    /**
     * 인증된 주체가 이 분류의 경로를 부를 수 있나.
     *
     * <p>{@link AccessClass#PUBLIC}·{@link AccessClass#AUTHENTICATED}는 권한 집합을 보지 않는다 — 인증을 마쳤다는 것이
     * 조건의 전부다. 인증 전 요청은 이 메서드에 오지 않는다(필터가 먼저 401로 막는다).
     *
     * @param subject 인증된 주체
     * @param accessClass 경로의 분류
     * @return 허용하면 {@code true}
     */
    public static boolean allows(Subject subject, AccessClass accessClass) {
        return switch (accessClass) {
            case PUBLIC, AUTHENTICATED -> true;
            case VIEW, CHANGE, EXPORT, ACCOUNT -> subject.permissions().contains(accessClass.wire());
        };
    }
}
