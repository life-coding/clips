package dev.clipsplatform.device.registry;

// 첫 기동 씨앗의 장비 한 대 (docs/spec/ingest-config.md IC-D10, §4.7 5단계).
//
// 본문은 API 등록과 같은 DeviceSpec이다(H26). 전에는 출발지 IP만 담아 hostname_first·header_id_first 장비를 씨앗으로 넣을 수
// 없었다 — API로는 201인 장비를 씨앗만 거부했다. 같은 모양을 받아 insertSeed가 API와 같은 검사를 타게 한다.

import java.util.Objects;

/**
 * ingest 설정 파일의 {@code devices[]} 한 행을 대장 모양으로 옮긴 것. 불변이다.
 *
 * @param id 장비 번호. 씨앗 파일이 정한 값을 그대로 쓴다 — 그 번호로 이미 저장된 로그가 있다
 * @param tenantId 테넌트
 * @param spec 등록 본문(device-registry.yaml {@code DeviceSpec}). 모양·참조 검사는 {@link DeviceRegistry#insertSeed}가
 *     API 등록과 같은 규칙으로 한다
 */
public record SeedDevice(long id, long tenantId, DeviceSpec spec) {

    public SeedDevice {
        Objects.requireNonNull(spec, "spec");
        if (id < 1) {
            throw new IllegalArgumentException("씨앗 장비 번호는 1 이상이다: " + id);
        }
    }
}
