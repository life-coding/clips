package dev.clipsplatform.data.query;

import java.time.Duration;
import java.util.Set;

/**
 * 질의에 담을 수 없고 실행 계층이 주입하는 값.
 *
 * <p><b>테넌트를 IR에 넣지 않는 이유가 이것이다.</b> 질의를 만드는 쪽이 테넌트를 고를 수 없게 하고,
 * 엔진이 이 객체에서만 읽게 한다 (ADR-0002, docs/architecture.md §5.2).
 *
 * @param tenantId 데이터 격리 단위. 온프레미스 기본값은 0 (ADR-0002)
 * @param siteIds 이 요청이 볼 수 있는 사이트. 비어 있으면 테넌트 전체다. 권한 모델(ADR-0003)이 채운다
 * @param maxRows 돌려줄 수 있는 최대 행 수. 질의의 limit보다 작으면 이 값이 이긴다
 * @param maxScannedRows 훑을 수 있는 최대 행 수. 넘으면 거절한다. 0이면 제한 없음
 * @param maxBytes 쓸 수 있는 메모리 상한(바이트). 0이면 엔진 기본값
 * @param timeout 실행 시간 상한. 넘으면 거절한다
 * @param requestId 요청 추적 ID (ADR-0008). 엔진은 저장소에 전달해 느린 질의를 잇는다
 */
public record ExecutionContext(
        int tenantId,
        Set<Integer> siteIds,
        long maxRows,
        long maxScannedRows,
        long maxBytes,
        Duration timeout,
        String requestId) {

    public ExecutionContext {
        siteIds = Set.copyOf(siteIds);
    }
}
