package dev.clipsplatform.device.registry;

// 장비 목록 한 쪽 (spec/openapi/device-registry.yaml DeviceListResponse).

import java.util.List;
import java.util.Optional;

/**
 * 장비 목록 한 쪽. 불변이다.
 *
 * @param devices 장비(이름 오름차순, 같으면 번호 오름차순)
 * @param nextCursor 다음 쪽 커서. 더 없으면 빈 값
 * @param revision 이 목록을 읽은 설정 리비전
 */
public record DevicePage(List<Device> devices, Optional<String> nextCursor, long revision) {

    public DevicePage {
        devices = List.copyOf(devices);
    }
}
