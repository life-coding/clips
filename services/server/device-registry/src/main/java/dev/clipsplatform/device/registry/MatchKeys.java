package dev.clipsplatform.device.registry;

// 식별 키와 허용 출발지 (spec/openapi/device-registry.yaml MatchKeys, docs/spec/ingest-config.md §4.2).

import java.util.List;

/**
 * 장비 하나의 식별 키. 불변이다. 등록 요청에서 온 값이면 아직 정규화하지 않은 글자이고, {@link Device}에 든 값이면
 * 정규화한 값이다(IP 축약, CIDR 네트워크 주소. 호스트 이름·헤더 ID는 등록한 글자 그대로).
 *
 * @param sourceIps 출발지 IP. 테넌트 안에서 장비 하나에만 속한다
 * @param hostnames syslog HOSTNAME. 비교는 대소문자 무시
 * @param headerIds 로그 헤더의 장비 ID. 비교는 대소문자 무시
 * @param allowedSources 호스트 이름·헤더 ID로 맞출 때 출발지가 들어 있어야 하는 IP·CIDR
 */
public record MatchKeys(List<String> sourceIps, List<String> hostnames, List<String> headerIds,
        List<String> allowedSources) {

    /** spec MatchKeys: 네 배열 합계 상한(IC-N3). */
    public static final int MAX_KEYS = 32;

    public MatchKeys {
        sourceIps = List.copyOf(sourceIps);
        hostnames = List.copyOf(hostnames);
        headerIds = List.copyOf(headerIds);
        allowedSources = List.copyOf(allowedSources);
    }

    /** 키가 하나도 없다. */
    public static MatchKeys none() {
        return new MatchKeys(List.of(), List.of(), List.of(), List.of());
    }

    /** 네 배열의 합계. */
    public int total() {
        return sourceIps.size() + hostnames.size() + headerIds.size() + allowedSources.size();
    }
}
