package dev.clipsplatform.data.ingestconfig;

// 장비 유형 (spec/openapi/device-registry.yaml DeviceType = data-query.yaml DeviceTypeDefinition + 기본 로그 유형·리비전).

import java.util.Optional;
import java.util.OptionalLong;

/**
 * 장비 유형 하나. 불변이다.
 *
 * @param code 코드(내장 1~999, 사용자 정의 1000+)
 * @param name 장비 유형 ID(대문자)
 * @param displayName 화면 이름
 * @param builtin 콘텐츠 팩의 것인가({@code origin: builtin})
 * @param ocsfDeviceTypeId OCSF {@code device.type_id}
 * @param retired 폐기됐는가
 * @param defaultLogTypeId 기본 로그 유형(IC-R6 2단계)
 * @param revision 사용자 정의 유형을 마지막으로 바꾼 설정 리비전. 내장은 빈 값
 */
public record DeviceType(long code, String name, String displayName, boolean builtin, Optional<Long> ocsfDeviceTypeId,
        boolean retired, Optional<String> defaultLogTypeId, OptionalLong revision) {

    /** spec DeviceTypeDefinition.origin 값. */
    public String origin() {
        return builtin ? "builtin" : "custom";
    }
}
