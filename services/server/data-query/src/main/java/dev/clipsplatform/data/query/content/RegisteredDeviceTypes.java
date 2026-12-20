package dev.clipsplatform.data.query.content;

// 테넌트에 등록된 장비 유형 (작업 H14, SC-D4). 콘텐츠 화면의 enabled를 정한다.
//
// 왜 인터페이스인가: 장비 대장(device-registry)은 PostgreSQL에 있고 data-query는 DB를 모른다. 조립(bootstrap)이
// 대장을 이 모양으로 감싸 넘긴다. 설정 저장소를 구성하지 않은 server(엔진만 띄운 개발·측정)는 대장이 없으므로
// UNKNOWN을 넘기고, 그때는 화면을 흐리지 않는다 — 대장이 없다는 것은 "장비가 없다"가 아니라 "모른다"이기 때문이다.

import java.util.Optional;
import java.util.Set;

/** 테넌트의 등록 장비 유형 코드를 알려 준다. 구현은 스레드 안전해야 한다(요청마다 불린다). */
@FunctionalInterface
public interface RegisteredDeviceTypes {

    /** 장비 대장이 없다. 모든 화면이 enabled다. */
    RegisteredDeviceTypes UNKNOWN = tenantId -> Optional.empty();

    /**
     * 삭제되지 않은 등록 장비의 장비 유형 코드.
     *
     * @param tenantId 호출자 테넌트(요청 본문이 아니라 호출자 범위에서 온다, ADR-0002)
     * @return 코드 집합. 장비 대장이 없으면 빈 값
     */
    Optional<Set<Long>> codes(long tenantId);
}
