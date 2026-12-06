package dev.clipsplatform.device.registry;

// 바꾸기 전후 (감사 이벤트의 변경 전후, ADR-0006, IC-N6).

/**
 * 수정 한 번의 앞뒤. 불변이다.
 *
 * @param before 바꾸기 전
 * @param after 바꾼 뒤
 */
public record DeviceChange(Device before, Device after) {
}
