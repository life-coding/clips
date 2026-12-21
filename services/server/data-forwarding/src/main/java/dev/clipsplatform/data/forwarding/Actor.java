package dev.clipsplatform.data.forwarding;

// 요청한 사람 (access.md 확정 v1 AC-D2: 전송 규칙 관리는 일반 관리자 이상, 조회는 세 계정 종류 모두).
//
// 권한 판정은 bootstrap의 인증·권한 필터가 계약의 x-permission으로 이미 했다(platform-authz). 여기서는 같은 규칙을 한 번 더
// 본다(canChange) — 필터를 거치지 않는 호출(테스트·조립 실수)이 읽기 관리자로 바꾸지 못하게.

import java.util.regex.Pattern;

/**
 * 요청한 사람.
 *
 * @param tenantId 테넌트(ADR-0002). 요청 본문으로 받지 않는다 — 세션의 주체에서만 온다
 * @param id 사용자 ID(감사·created_by에 남는다)
 * @param canChange 바꿀 수 있나(읽기 관리자가 아니다)
 */
public record Actor(long tenantId, String id, boolean canChange) {

    /** 감사·화면에 그대로 남으므로 줄바꿈·제어 문자를 받지 않는다(alerting Operator.ID와 같은 모양). */
    static final Pattern ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._@-]{0,127}$");

    public Actor {
        if (tenantId < 0 || tenantId > 4_294_967_295L || id == null || !ID.matcher(id).matches()) {
            throw new IllegalArgumentException("사용자 칸이 틀렸다");
        }
    }
}
