package dev.clipsplatform.data.ingestconfig;

// 사용자 정의 장비 유형 등록·수정 본문 (spec/openapi/device-registry.yaml DeviceTypeSpec).

import java.util.Optional;

/**
 * 사용자가 적는 칸만. {@code code}·{@code origin}·{@code retired}는 server가 정한다. 불변이다.
 *
 * @param name 장비 유형 ID(소문자도 받는다 — 대문자로 바꿔 검사한다)
 * @param displayName 화면 이름
 * @param ocsfDeviceTypeId OCSF {@code device.type_id}
 * @param defaultLogTypeId 기본 로그 유형
 */
public record DeviceTypeSpec(String name, String displayName, Optional<Long> ocsfDeviceTypeId,
        Optional<String> defaultLogTypeId) {
}
