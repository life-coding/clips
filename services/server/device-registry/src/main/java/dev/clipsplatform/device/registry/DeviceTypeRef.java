package dev.clipsplatform.device.registry;

// 장비가 가리키는 장비 유형의 요약 (내장은 콘텐츠 팩, 사용자 정의는 data.device_type).

import java.util.Optional;

/**
 * 장비 유형 하나. 불변이다.
 *
 * @param code 코드
 * @param name 장비 유형 ID(예 {@code NGFW})
 * @param retired 폐기됐는가
 * @param defaultLogTypeId 기본 로그 유형(IC-R6 2단계)
 */
public record DeviceTypeRef(long code, String name, boolean retired, Optional<String> defaultLogTypeId) {
}
