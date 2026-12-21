package dev.clipsplatform.platform.authz;

// 계정 종류 3개와 종류가 정하는 굵은 권한 묶음 — platform-authz의 고정 표 (docs/spec/access.md §4.2, AC-D2·D15).

import java.util.List;
import java.util.Optional;

/**
 * 계정 종류.
 *
 * <p>MVP에서 권한 집합은 <b>종류가 정하고 편집하지 않는다</b>(AC-D15). 계정 표에 집합을 따로 저장하는 이유는
 * MVP 다음에 값이 권한 문자열로 바뀌어도 세션·판정 구조가 그대로이게 하려는 것이다(access.md §4.3.1).
 */
public enum AccountKind {
    /** 최상위 관리자. 하나뿐이고 설치 때만 생긴다(AC-R1·R10). */
    SUPERADMIN("superadmin", List.of(AccessClass.VIEW, AccessClass.CHANGE, AccessClass.EXPORT, AccessClass.ACCOUNT)),
    /** 일반 관리자. 계정 관리 말고 다 한다. */
    ADMIN("admin", List.of(AccessClass.VIEW, AccessClass.CHANGE, AccessClass.EXPORT)),
    /** 읽기 관리자. 원본 로그를 포함해 보기만 한다(AC-D1). */
    READONLY("readonly", List.of(AccessClass.VIEW));

    private final String wire;
    private final List<String> permissions;

    AccountKind(String wire, List<AccessClass> grants) {
        this.wire = wire;
        // List.copyOf를 생성자에서 직접 부른다 — 정적 분석(EI_EXPOSE_REP)이 불변임을 보게.
        this.permissions = List.copyOf(grants.stream().map(AccessClass::wire).toList());
    }

    /** 계약(access.yaml {@code AccountKind})과 DB에 쓰는 이름. */
    public String wire() {
        return wire;
    }

    /** 이 종류의 권한 집합(굵은 권한 이름). 불변이다. */
    public List<String> permissions() {
        return permissions;
    }

    /**
     * 이름으로 찾는다.
     *
     * @return 모르는 이름이면 빈 값
     */
    public static Optional<AccountKind> of(String wire) {
        for (AccountKind value : values()) {
            if (value.wire.equals(wire)) {
                return Optional.of(value);
            }
        }
        return Optional.empty();
    }
}
