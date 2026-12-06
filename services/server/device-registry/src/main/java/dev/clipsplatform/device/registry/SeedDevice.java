package dev.clipsplatform.device.registry;

// 첫 기동 씨앗의 장비 한 대 (docs/spec/ingest-config.md IC-D10, §4.7 5단계).

/**
 * ingest 설정 파일의 {@code devices[]} 한 행을 대장 모양으로 옮긴 것. 불변이다.
 *
 * @param id 장비 번호. 씨앗 파일이 정한 값을 그대로 쓴다 — 그 번호로 이미 저장된 로그가 있다
 * @param tenantId 테넌트
 * @param siteId 사이트
 * @param name 화면 이름
 * @param deviceTypeCode 장비 유형 코드
 * @param sourceIp 출발지 IP(정규화 전)
 */
public record SeedDevice(long id, long tenantId, long siteId, String name, long deviceTypeCode, String sourceIp) {
}
