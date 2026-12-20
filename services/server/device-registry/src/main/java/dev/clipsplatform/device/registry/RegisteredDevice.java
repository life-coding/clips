package dev.clipsplatform.device.registry;

// 스냅샷 한 행: 장비와 그 활성 토큰 해시 (spec/openapi/ingest-config.yaml SnapshotDevice).

import java.util.List;

/**
 * 설정 스냅샷에 들어가는 장비 하나. 불변이다.
 *
 * @param device 장비(삭제되지 않은 것)
 * @param tokenHashes 활성 토큰 해시
 */
public record RegisteredDevice(Device device, List<TokenDigest> tokenHashes) {

    public RegisteredDevice {
        tokenHashes = List.copyOf(tokenHashes);
    }
}
