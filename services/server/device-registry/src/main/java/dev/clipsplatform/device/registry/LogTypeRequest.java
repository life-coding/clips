package dev.clipsplatform.device.registry;

// 등록·수정 본문의 로그 유형 칸 (spec/openapi/device-registry.yaml DeviceSpec: log_type_ids·use_device_type_log_types, 이관 중 log_type_id).
//
// 왜 Optional 셋이 아니라 이 값인가: "보내지 않았다"(수정이면 그대로 둔다)와 "null로 보냈다"(옛 칸 — 장비 유형 기본)가 다른 뜻이다.
// 세 경우를 이름으로 가른다.

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 요청이 로그 유형에 대해 말한 것. 불변이다.
 *
 * @param legacySent 옛 칸 {@code log_type_id}를 보냈다(값이 null이어도)
 * @param legacyLogTypeId 옛 칸 값. 비면 "장비 유형 기본"
 * @param useDeviceTypeLogTypes 새 칸. 비면 보내지 않았다
 * @param logTypeIds 새 칸(장비에만 붙인 것). 비면 보내지 않았다
 */
public record LogTypeRequest(boolean legacySent, Optional<String> legacyLogTypeId,
        Optional<Boolean> useDeviceTypeLogTypes, Optional<List<String>> logTypeIds) {

    private static final LogTypeRequest KEEP = new LogTypeRequest(false, Optional.empty(), Optional.empty(),
            Optional.empty());

    public LogTypeRequest {
        Objects.requireNonNull(legacyLogTypeId, "legacyLogTypeId");
        Objects.requireNonNull(useDeviceTypeLogTypes, "useDeviceTypeLogTypes");
        logTypeIds = logTypeIds.map(List::copyOf);
        if (!legacySent && legacyLogTypeId.isPresent()) {
            throw new IllegalArgumentException("옛 칸을 보내지 않았는데 값이 있다");
        }
    }

    /** 아무것도 보내지 않았다: 등록이면 장비 유형 목록만, 수정이면 그대로. */
    public static LogTypeRequest keep() {
        return KEEP;
    }

    /** 옛 칸 {@code log_type_id}(이관 중). 비면 장비 유형 기본. */
    public static LogTypeRequest legacy(Optional<String> logTypeId) {
        return new LogTypeRequest(true, logTypeId, Optional.empty(), Optional.empty());
    }

    /** 새 칸. */
    public static LogTypeRequest list(Optional<Boolean> useDeviceTypeLogTypes, Optional<List<String>> logTypeIds) {
        return new LogTypeRequest(false, Optional.empty(), useDeviceTypeLogTypes, logTypeIds);
    }

    /** 새 칸을 하나라도 보냈다. */
    public boolean listSent() {
        return useDeviceTypeLogTypes.isPresent() || logTypeIds.isPresent();
    }
}
