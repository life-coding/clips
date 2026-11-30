package dev.clipsplatform.data.query;

import java.util.Set;

/**
 * 질의를 요청한 주체. 인증 주체에서 끌어온 값만 담는다
 * (spec/interfaces/query-engine.md §1: "tenant_id·site_id 결정 → app-visibility-search").
 *
 * <p>질의(IR)에는 테넌트를 담을 수 없고, 엔진은 {@link ExecutionContext}에서만 테넌트를 읽는다.
 * 그 {@code ExecutionContext}를 만드는 곳은 {@link QueryExecutor} 한 곳이고, 재료가 이 객체다.
 * <b>테넌트를 주입하지 않고 질의를 실행할 방법이 없다</b>는 뜻이다 (ADR-0002).
 *
 * @param tenantId 데이터 격리 단위. 온프레미스 기본값은 0
 * @param siteIds 볼 수 있는 사이트. 비어 있으면 테넌트 전체다 (권한 모델 ADR-0003이 채운다)
 * @param requestId 요청 추적 ID (ADR-0008)
 */
public record QueryCaller(int tenantId, Set<Integer> siteIds, String requestId) {

    public QueryCaller {
        if (tenantId < 0) {
            throw new IllegalArgumentException("tenantId는 0 이상이다: " + tenantId);
        }
        siteIds = Set.copyOf(siteIds);
        if (requestId == null || requestId.isBlank()) {
            throw new IllegalArgumentException("requestId가 없다");
        }
    }
}
