package dev.clipsplatform.app.visibility.ops;

// 수신 설정 API를 부른 주체 (ADR-0002 테넌트, ADR-0003 권한).
//
// 인증·권한은 단계 2 platform 흐름이다(common.yaml §5: 스킴은 선언만). 지금은 검색 API와 같은 개발 주체
// (RequestIdentity.development(), tenant_id = 0)를 쓰고 권한(spec의 x-permission)은 아직 검사하지 않는다
// (TODO(H9-후속): platform 권한 검사가 생기면 이 자리에서 연산의 x-permission을 검사한다 — 없으면 403 common.forbidden).

import dev.clipsplatform.app.visibility.search.ApiRequest;
import dev.clipsplatform.app.visibility.search.RequestIdentity;

/**
 * 요청 하나의 주체.
 *
 * @param tenantId 테넌트(호출자 범위에서 온다. 요청 본문으로 받지 않는다)
 * @param actor 감사·리비전 기록의 이름
 * @param requestId 요청 추적 ID
 */
record Caller(int tenantId, String actor, String requestId) {

    /** 인증 전의 주체 이름(감사에 남는다). */
    static final String DEVELOPMENT_ACTOR = "development";

    /** server가 스스로 하는 일(실시간 원본 수집 등)의 주체. 온프레미스 기본 테넌트다(ADR-0002). */
    static Caller system(String requestId) {
        return new Caller(0, "system", requestId);
    }

    static Caller of(RequestIdentity identity, ApiRequest request, String requestId) {
        return new Caller(identity.callerOf(request, requestId).tenantId(), DEVELOPMENT_ACTOR, requestId);
    }
}
