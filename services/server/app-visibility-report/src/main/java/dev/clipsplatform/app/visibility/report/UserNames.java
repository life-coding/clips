package dev.clipsplatform.app.visibility.report;

import java.util.Optional;

/**
 * 계정 ID → 지금 이름 (reports.yaml {@code Run.trigger.user_name}). 보고서 이력이 "만든 주체"를 ID 대신 이름으로 보이게 한다.
 *
 * <p>왜 자리만 두나: 이 모듈은 계정 저장소(platform-iam)를 모른다 — 조립(bootstrap)이 잇는다. 구현은 스레드 안전해야 하고, 못 찾거나
 * 저장소가 실패하면 빈 값을 준다(이름이 없다고 이력을 못 보이면 안 된다).
 */
@FunctionalInterface
public interface UserNames {

    /**
     * @param tenantId 테넌트
     * @param userId 계정 ID
     * @return 이름. 모르면 빈 값
     */
    Optional<String> nameOf(long tenantId, String userId);

    /** 이름을 모른다(조립 전·시험). */
    static UserNames unknown() {
        return (tenantId, userId) -> Optional.empty();
    }
}
