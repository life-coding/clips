package dev.clipsplatform.device.registry;

// 장비 등록·수정 본문 (spec/openapi/device-registry.yaml DeviceSpec). JSON 모양 검사는 위 계층이 하고 여기서는 값을 받는다.

import java.util.Objects;
import java.util.Optional;

/**
 * 장비 등록·수정에 쓰는 값. 불변이다. 수정은 본문 전체로 바꿔 쓴다(빠진 선택 칸은 기본값). 로그 유형 칸만 예외다 —
 * 보내지 않으면 그대로 둔다({@link LogTypeRequest#keep()}, spec: "생략하면 바꾸지 않는다(수정)").
 *
 * @param name 화면 이름(앞뒤 공백은 저장할 때 지운다)
 * @param deviceTypeCode 장비 유형 코드
 * @param siteId 사이트 번호. 생략하면 0
 * @param identMode 식별 방법
 * @param match 식별 키(정규화 전 글자)
 * @param logTypes 로그 유형 목록 칸(v3) 또는 옛 칸
 * @param timezone IANA 시간대. 비면 어플라이언스 시간대
 * @param enabled 사용 여부(lead 결정 2026-12-07: {@code false}여도 식별·저장은 하고 끊김 알림만 끈다)
 */
public record DeviceSpec(String name, long deviceTypeCode, long siteId, IdentMode identMode, MatchKeys match,
        LogTypeRequest logTypes, Optional<String> timezone, boolean enabled) {

    public DeviceSpec {
        Objects.requireNonNull(logTypes, "logTypes");
    }

    /**
     * 옛 모양(이관 중): 로그 유형 하나. 비면 "보내지 않음"과 같다 — 씨앗(IC-D10)과 옛 호출자가 쓴다.
     *
     * @param logTypeId 장비에 직접 정한 로그 유형. 비면 장비 유형 목록만
     */
    public DeviceSpec(String name, long deviceTypeCode, long siteId, IdentMode identMode, MatchKeys match,
            Optional<String> logTypeId, Optional<String> timezone, boolean enabled) {
        this(name, deviceTypeCode, siteId, identMode, match,
                logTypeId.isPresent() ? LogTypeRequest.legacy(logTypeId) : LogTypeRequest.keep(), timezone, enabled);
    }
}
