package dev.clipsplatform.app.visibility.search;

// 인증 주체에서 테넌트·사이트를 끌어오는 자리. 실제 인증·권한 구현은 단계 2 platform 흐름이다.

import dev.clipsplatform.data.query.QueryCaller;
import java.util.Set;

/**
 * 요청의 주체를 테넌트·사이트로 바꾼다.
 *
 * <p>왜 인터페이스인가: v0에는 인증이 없다(spec/openapi/common.yaml §5는 스킴만 선언한다). 그래도
 * <b>테넌트를 어디서 받는지가 코드에 분명히 있어야</b> 뒤에 세션·토큰 구현이 들어올 자리가 한 곳으로
 * 정해진다. 질의(IR)에는 테넌트를 담을 수 없으므로 (ADR-0002) 이 경로가 유일한 출처다.
 *
 * <p>구현은 스레드 안전해야 한다.
 */
public interface RequestIdentity {

    /**
     * 이 요청을 실행할 주체.
     *
     * @param request 들어온 요청. 세션 쿠키·Bearer 토큰이 여기 있다
     * @param requestId 요청 추적 ID
     * @return 테넌트·사이트·요청 ID
     */
    QueryCaller callerOf(ApiRequest request, String requestId);

    /**
     * 개발·PoC용 주체. 온프레미스 기본값인 {@code tenant_id = 0}을 쓰고 사이트를 제한하지 않는다
     * (ADR-0002).
     *
     * <p><b>하드코딩된 개발용 값은 이 한 곳에만 둔다.</b> 단계 2에서 세션·토큰 구현으로 교체한다.
     */
    static RequestIdentity development() {
        return (request, requestId) -> new QueryCaller(DEVELOPMENT_TENANT_ID, Set.of(), requestId);
    }

    /** 온프레미스 기본 테넌트 (ADR-0002). */
    int DEVELOPMENT_TENANT_ID = 0;
}
