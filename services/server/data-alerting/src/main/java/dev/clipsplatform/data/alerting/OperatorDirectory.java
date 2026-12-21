package dev.clipsplatform.data.alerting;

// 담당자로 지정할 수 있는 사람을 찾는 자리 (alerting.yaml assign 422 data.alerting.invalid-assignee).
// 사용자 저장소가 아직 없다(access 명세 확정 뒤 platform 흐름). 그 전까지는 개발용 구현을 쓴다.

import java.util.Optional;

/** 사용자 찾기. 구현은 스레드 안전해야 한다. */
@FunctionalInterface
public interface OperatorDirectory {

    /**
     * @param tenantId 테넌트
     * @param userId 사용자 ID
     * @return 그 테넌트의 사용자. 없으면 빈 값
     */
    Optional<Operator> find(long tenantId, String userId);

    /**
     * 개발용: 모양이 맞는 ID는 모두 그 테넌트의 일반 관리자로 본다. 사용자 저장소가 없어 실제로 있는지 확인할 수 없다 —
     * TODO(H30-후속): 사용자 저장소가 생기면 그것을 읽는 구현으로 바꾼다(없는 사용자·읽기 관리자는 422).
     */
    static OperatorDirectory development() {
        return (tenantId, userId) -> Operator.ID.matcher(userId).matches()
                ? Optional.of(new Operator(tenantId, userId, Optional.empty(), Operator.Role.ADMIN))
                : Optional.empty();
    }
}
