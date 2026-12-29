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
 * @param logTypeId <b>이관 중 옛 칸</b>: 장비 유형 목록을 쓰지 않는 장비의 첫 유형(ingest-config.md §4.16의 거꾸로). 그 밖에는 빈 값
 * @param effectiveLogTypeId <b>이관 중 옛 칸</b>: 유효 목록의 첫 유형
 * @param useDeviceTypeLogTypes 장비 유형 목록을 쓰나
 * @param logTypeIds 그 장비에만 붙인 유형(붙인 순)
 * @param effectiveLogTypes 유효 목록(server가 푼 것, ingest가 줄마다 보는 순서)
 * @param logKinds 유효 목록의 종류 수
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
        Optional<String> effectiveLogTypeId, boolean useDeviceTypeLogTypes, List<String> logTypeIds,
        List<LogTypeEntry> effectiveLogTypes, LogKinds logKinds, Optional<String> timezone, boolean enabled,
        List<DeviceToken> tokens, Optional<Instant> deletedAt, Instant createdAt, Instant updatedAt, long revision) {

    public Device {
        logTypeIds = List.copyOf(logTypeIds);
        effectiveLogTypes = List.copyOf(effectiveLogTypes);
        tokens = List.copyOf(tokens);
    }

    /** 삭제됨으로 표시되지 않았다. */
    public boolean live() {
        return deletedAt.isEmpty();
    }

    /** 유효 목록의 ID(순서 그대로). 스냅샷 {@code SnapshotDevice.log_type_ids}. */
    public List<String> effectiveLogTypeIds() {
        return effectiveLogTypes.stream().map(LogTypeEntry::logTypeId).toList();
    }
}
