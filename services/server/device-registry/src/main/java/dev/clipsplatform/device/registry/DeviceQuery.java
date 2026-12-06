package dev.clipsplatform.device.registry;

// 장비 목록 조건 (spec/openapi/device-registry.yaml listDevices).

import java.util.Optional;

/**
 * 장비 목록 조건. 불변이다.
 *
 * @param includeDeleted 삭제된 장비도 담는가
 * @param deviceTypeCode 이 장비 유형만
 * @param siteId 이 사이트만
 * @param text 이름 또는 식별 키에 이 글자가 들어간 장비(대소문자 무시)
 * @param cursor 앞 쪽의 {@link DevicePage#nextCursor()}
 * @param limit 쪽 크기(1~1000)
 */
public record DeviceQuery(boolean includeDeleted, Optional<Long> deviceTypeCode, Optional<Long> siteId,
        Optional<String> text, Optional<String> cursor, int limit) {

    /** spec common.yaml Limit. */
    public static final int MAX_LIMIT = 1000;

    public DeviceQuery {
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new IllegalArgumentException("limit은 1~" + MAX_LIMIT + "이다: " + limit);
        }
    }
}
