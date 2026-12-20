package dev.clipsplatform.device.registry;

// 저장된 장비 (spec/openapi/device-registry.yaml Device).

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 저장된 장비 하나. 불변이다.
 *
 * @param id 장비 번호(레코드의 {@code device_id}). 다시 쓰지 않는다
 * @param tenantId 테넌트(ADR-0002). 호출자 범위에서 정한다
 * @param siteId 사이트
 * @param name 화면 이름
 * @param deviceTypeCode 장비 유형 코드
 * @param deviceTypeName 장비 유형 ID(예 {@code NGFW}). 사전에 없으면 빈 값
 * @param identMode 식별 방법
 * @param match 정규화한 식별 키. 삭제된 장비는 비어 있다(키가 풀렸다)
 * @param logTypeId 장비에 직접 정한 로그 유형
 * @param effectiveLogTypeId 실제로 쓰는 로그 유형(장비 → 장비 유형 기본)
 * @param timezone IANA 시간대
 * @param enabled 사용 여부
 * @param tokens 활성 토큰(원문 없음)
 * @param deletedAt 삭제됨으로 표시한 시각(IC-R19)
 * @param createdAt 등록 시각
 * @param updatedAt 마지막 변경 시각
 * @param revision 이 장비를 마지막으로 바꾼 설정 리비전
 */
public record Device(long id, long tenantId, long siteId, String name, long deviceTypeCode,
        Optional<String> deviceTypeName, IdentMode identMode, MatchKeys match, Optional<String> logTypeId,
        Optional<String> effectiveLogTypeId, Optional<String> timezone, boolean enabled, List<DeviceToken> tokens,
        Optional<Instant> deletedAt, Instant createdAt, Instant updatedAt, long revision) {

    public Device {
        tokens = List.copyOf(tokens);
    }

    /** 삭제됨으로 표시되지 않았다. */
    public boolean live() {
        return deletedAt.isEmpty();
    }
}
