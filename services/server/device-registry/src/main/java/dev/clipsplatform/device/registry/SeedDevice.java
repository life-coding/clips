package dev.clipsplatform.device.registry;

// 첫 기동 씨앗의 장비 한 대 (docs/spec/ingest-config.md IC-D10, §4.7 5단계).

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * ingest 설정 파일의 {@code devices[]} 한 행을 대장 모양으로 옮긴 것. 불변이다.
 *
 * @param id 장비 번호. 씨앗 파일이 정한 값을 그대로 쓴다 — 그 번호로 이미 저장된 로그가 있다
 * @param tenantId 테넌트
 * @param siteId 사이트
 * @param name 화면 이름
 * @param deviceTypeCode 장비 유형 코드
 * @param sourceIps 출발지 IP(정규화 전, 1개 이상). device-registry.yaml {@code DeviceSpec.match.source_ips}
 * @param timezone 장비 시간대(IANA 이름). 시간대 없는 시각을 보내는 장비의 로그를 이 시간대로 읽는다. 없으면 빈 값
 */
public record SeedDevice(long id, long tenantId, long siteId, String name, long deviceTypeCode, List<String> sourceIps,
        Optional<String> timezone) {

    public SeedDevice {
        sourceIps = List.copyOf(sourceIps);
        Objects.requireNonNull(timezone, "timezone");
        if (sourceIps.isEmpty()) {
            throw new IllegalArgumentException("씨앗 장비에 출발지 IP가 없다: " + id);
        }
    }
}
