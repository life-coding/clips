package dev.clipsplatform.device.registry;

// 장비 하나의 로그 유형 고르기(저장된 값) — data 계층이 영향받는 유효 목록을 찾을 때 쓴다(ingest-config.md §4.14 붙이는 곳 검사).

import java.util.List;

/**
 * 저장된 장비 목록 칸. 불변이다.
 *
 * @param deviceId 장비 번호
 * @param tenantId 테넌트
 * @param deviceTypeCode 장비 유형
 * @param useDeviceTypeLogTypes 장비 유형 목록을 쓰나
 * @param logTypeIds 그 장비에만 붙인 유형(붙인 순)
 */
public record DeviceLogTypes(long deviceId, long tenantId, long deviceTypeCode, boolean useDeviceTypeLogTypes,
        List<String> logTypeIds) {

    public DeviceLogTypes {
        logTypeIds = List.copyOf(logTypeIds);
    }
}
