package dev.clipsplatform.data.ingestconfig;

// 사용자 정의 장비 유형 등록·수정 본문 (spec/openapi/device-registry.yaml DeviceTypeSpec).

import java.util.List;
import java.util.Optional;

/**
 * 사용자가 적는 칸만. {@code code}·{@code origin}·{@code retired}는 server가 정한다. 불변이다.
 *
 * @param name 장비 유형 ID(소문자도 받는다 — 대문자로 바꿔 검사한다)
 * @param displayName 화면 이름
 * @param ocsfDeviceTypeId OCSF {@code device.type_id}
 * @param defaultLogTypeId <b>이관 중 옛 칸</b>. 주면 {@code log_type_ids: [이 값]}으로 바꿔 저장한다
 * @param logTypeIds (v3) 이 장비 유형에 붙일 사용자 유형. 비면 보내지 않았다 — 수정이면 그대로, 등록이면 빈 목록
 */
public record DeviceTypeSpec(String name, String displayName, Optional<Long> ocsfDeviceTypeId,
        Optional<String> defaultLogTypeId, Optional<List<String>> logTypeIds) {

    public DeviceTypeSpec {
        logTypeIds = logTypeIds.map(List::copyOf);
    }

    /** 옛 모양(목록 칸 없음). */
    public DeviceTypeSpec(String name, String displayName, Optional<Long> ocsfDeviceTypeId,
            Optional<String> defaultLogTypeId) {
        this(name, displayName, ocsfDeviceTypeId, defaultLogTypeId, Optional.empty());
    }
}
