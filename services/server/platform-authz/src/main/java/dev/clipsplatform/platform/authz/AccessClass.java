package dev.clipsplatform.platform.authz;

// 경로 하나의 판정 분류와 그 분류를 정하는 규칙 (spec/openapi/common.yaml §5, docs/spec/access.md §4.5.3).
// 규칙은 이 파일 한 곳에만 있다 — 빌드 때 생성기(generator 소스셋)와 테스트가 같은 메서드를 부른다.

import java.util.Optional;

/**
 * 판정 분류. 요청이 들어오면 경로의 분류가 주체의 권한 집합에 있는지만 본다(MVP 굵은 판정, AC-D15).
 */
public enum AccessClass {
    /** 인증 전. 허용 목록은 {@code POST /api/v1/session} 하나다(계약의 {@code security: []}). */
    PUBLIC("public"),
    /** 로그인만 — 권한 집합을 보지 않는다(내 정보·로그아웃·내 비밀번호, 주인을 처리기가 따로 보는 작업 취소). */
    AUTHENTICATED("authenticated"),
    /** 보기. 원본 로그·감사 검색 포함(AC-D1). */
    VIEW("view"),
    /** 설정 변경·알람 처리·자기 작업물 만들기. */
    CHANGE("change"),
    /** 원본·검색 결과 내보내기, 감사 CSV. */
    EXPORT("export"),
    /** 계정 관리·보안 정책·감사 보관 기간. */
    ACCOUNT("account");

    private final String wire;

    AccessClass(String wire) {
        this.wire = wire;
    }

    /** 계약({@code x-access-class})과 권한 집합에 쓰는 이름. */
    public String wire() {
        return wire;
    }

    /**
     * 이름으로 찾는다.
     *
     * @return 모르는 이름이면 빈 값
     */
    public static Optional<AccessClass> of(String wire) {
        for (AccessClass value : values()) {
            if (value.wire.equals(wire)) {
                return Optional.of(value);
            }
        }
        return Optional.empty();
    }

    /**
     * 연산의 표기에서 분류를 정한다 (common.yaml §5 "분류 규칙" 표, 순서대로).
     *
     * <ol>
     *   <li>{@code x-access-class}가 있으면 그 값 — 예외는 계약에 적고 코드에 두지 않는다</li>
     *   <li>권한 문자열이 {@code platform:user:*}·{@code platform:security:*}면 {@link #ACCOUNT}</li>
     *   <li>동작(셋째 칸)이 {@code read}면 {@link #VIEW}</li>
     *   <li>{@code export}면 {@link #EXPORT}</li>
     *   <li>그 밖({@code write}·{@code manage}·{@code test}·{@code cancel} …)은 {@link #CHANGE}</li>
     * </ol>
     *
     * @param permission {@code x-permission} (ADR-0003 {@code <도메인>:<리소스>:<동작>})
     * @param accessClass {@code x-access-class}
     * @return 분류. 둘 다 없거나 모양이 틀렸으면 빈 값 — 호출자는 그 경로를 <b>거부</b>한다(기본 거부, AC-N5)
     */
    public static Optional<AccessClass> classify(Optional<String> permission, Optional<String> accessClass) {
        if (accessClass.isPresent()) {
            return of(accessClass.get());
        }
        if (permission.isEmpty()) {
            return Optional.empty();
        }
        String[] parts = permission.get().split(":", -1);
        if (parts.length != 3 || parts[0].isEmpty() || parts[1].isEmpty() || parts[2].isEmpty()) {
            return Optional.empty();
        }
        if ("platform".equals(parts[0]) && ("user".equals(parts[1]) || "security".equals(parts[1]))) {
            return Optional.of(ACCOUNT);
        }
        return switch (parts[2]) {
            case "read" -> Optional.of(VIEW);
            case "export" -> Optional.of(EXPORT);
            default -> Optional.of(CHANGE);
        };
    }
}
