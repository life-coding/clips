package dev.clipsplatform.data.ingestconfig;

// 장비 유형 (spec/openapi/device-registry.yaml DeviceType = data-query.yaml DeviceTypeDefinition + 기본 로그 유형·리비전
// + v3 로그 유형 목록).

import dev.clipsplatform.device.registry.LogKinds;
import dev.clipsplatform.device.registry.LogTypeEntry;
import java.util.List;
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
 * @param defaultLogTypeId <b>이관 중 옛 칸</b>(IC-R6 2단계). 내장은 콘텐츠의 기본, 사용자 정의는 붙인 첫 유형(§4.16의 거꾸로)
 * @param revision 사용자 정의 유형을 마지막으로 바꾼 설정 리비전. 내장은 빈 값
 * @param logTypes 장비 유형 목록(v3 §4.11: 기본 제공 묶음 + 붙인 사용자 유형). 목록을 풀지 않은 값(저장소 행)은 빈 목록
 */
public record DeviceType(long code, String name, String displayName, boolean builtin, Optional<Long> ocsfDeviceTypeId,
        boolean retired, Optional<String> defaultLogTypeId, OptionalLong revision, List<LogTypeEntry> logTypes) {

    public DeviceType {
        logTypes = List.copyOf(logTypes);
    }

    /** 목록을 풀기 전의 값(저장소 행·콘텐츠 사전). */
    public DeviceType(long code, String name, String displayName, boolean builtin, Optional<Long> ocsfDeviceTypeId,
            boolean retired, Optional<String> defaultLogTypeId, OptionalLong revision) {
        this(code, name, displayName, builtin, ocsfDeviceTypeId, retired, defaultLogTypeId, revision, List.of());
    }

    /** spec DeviceTypeDefinition.origin 값. */
    public String origin() {
        return builtin ? "builtin" : "custom";
    }

    /** 목록의 종류 수(spec DeviceType.log_kinds). */
    public LogKinds logKinds() {
        return LogKinds.of(logTypes);
    }

    /** 목록을 푼 값. 옛 칸 {@code default_log_type_id}도 목록에서 다시 정한다. */
    DeviceType withLists(LogTypeLists lists) {
        return new DeviceType(code, name, displayName, builtin, ocsfDeviceTypeId, retired, lists.legacyDefault(this),
                revision, lists.deviceType(code));
    }
}
