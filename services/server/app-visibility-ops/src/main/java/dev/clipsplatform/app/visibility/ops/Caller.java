package dev.clipsplatform.app.visibility.ops;

// 수신 설정 API를 부른 주체 (ADR-0002 테넌트, ADR-0003 권한).
//
// 테넌트는 RequestIdentity(세션)에서, 사람과 출발지 IP는 바인딩이 세션·연결에서 만든 OpsActor에서 온다.
// 권한 판정은 앞단의 인증·권한 필터가 이미 했다(access.md §4.5.3).

import dev.clipsplatform.app.visibility.search.ApiRequest;
import dev.clipsplatform.app.visibility.search.RequestIdentity;

/**
 * 요청 하나의 주체.
 *
 * @param tenantId 테넌트(호출자 범위에서 온다. 요청 본문으로 받지 않는다)
 * @param actor 감사·리비전 기록의 이름(계정 내부 ID)
 * @param sourceIp 출발지 IP. 시스템이거나 모르면 빈 값
 * @param requestId 요청 추적 ID
 */
record Caller(int tenantId, String actor, java.util.Optional<String> sourceIp, String requestId) {

    /** server가 스스로 하는 일(실시간 원본 수집 등)의 주체. 온프레미스 기본 테넌트다(ADR-0002). */
    static Caller system(String requestId) {
        return new Caller(0, "system", java.util.Optional.empty(), requestId);
    }

    static Caller of(RequestIdentity identity, ApiRequest request, String requestId, OpsActor who) {
        return new Caller(identity.callerOf(request, requestId).tenantId(), who.id(), who.sourceIp(), requestId);
    }

    /** 감사의 누가·어느 요청. */
    ChangeAudit.Who who() {
        return new ChangeAudit.Who(tenantId, actor, sourceIp, requestId);
    }
}
