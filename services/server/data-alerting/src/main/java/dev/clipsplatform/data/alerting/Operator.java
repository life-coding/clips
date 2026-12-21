package dev.clipsplatform.data.alerting;

// 알람을 보고 처리하는 사람 (사용자 결정 2026-12-21: 계정은 최상위 관리자 + 일반 관리자 + 읽기 관리자).
//
// 세밀한 권한(ADR-0003 x-permission)은 MVP에서 빼고 2단계로 미뤘다. 지금은 "읽기 관리자가 아니면 바꿀 수 있다" 한 줄만
// 본다. 인증이 아직 없으므로 bootstrap은 개발용 사용자({@link #development()})를 넘긴다 —
// TODO(H30-후속): access 명세(docs/spec/access.md)가 확정되면 로그인한 사용자로 바꾸고 x-permission을 검사한다.

import java.util.Optional;
import java.util.regex.Pattern;

/**
 * 요청한 사람.
 *
 * @param tenantId 테넌트(ADR-0002). 요청 본문으로 받지 않는다
 * @param id 사용자 ID(활동·담당·감사에 남는다)
 * @param displayName 화면 이름. 모르면 빈 값
 * @param role 역할
 */
public record Operator(long tenantId, String id, Optional<String> displayName, Role role) {

    /** 사용자 ID 모양(alerting.yaml Actor.id 상한 128). 활동·감사에 그대로 남으므로 줄바꿈·제어 문자를 받지 않는다. */
    static final Pattern ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._@-]{0,127}$");

    /** 인증 전 개발용 사용자 ID. 감사에 이 이름이 남는다(수신 설정 API의 Caller.DEVELOPMENT_ACTOR와 같다). */
    public static final String DEVELOPMENT_ID = "development";

    /** 계정 역할(사용자 결정 2026-12-21). */
    public enum Role {
        /** 최상위 관리자. */
        SUPER_ADMIN,
        /** 일반 관리자 — 관리할 수 있다. */
        ADMIN,
        /** 읽기 관리자 — 보기만 한다. */
        READ_ONLY
    }

    public Operator {
        if (tenantId < 0 || id == null || !ID.matcher(id).matches() || displayName == null || role == null) {
            throw new IllegalArgumentException("사용자 칸이 틀렸다");
        }
    }

    /** 알람 처리·룰·채널 변경을 할 수 있나. 읽기 관리자만 못 한다. */
    public boolean canChange() {
        return role != Role.READ_ONLY;
    }

    /** 인증 전 개발용 사용자: 온프레미스 기본 테넌트(0)의 관리자. */
    public static Operator development() {
        return new Operator(0, DEVELOPMENT_ID, Optional.empty(), Role.ADMIN);
    }
}
