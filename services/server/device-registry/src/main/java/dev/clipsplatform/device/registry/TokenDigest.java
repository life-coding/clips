package dev.clipsplatform.device.registry;

// 스냅샷에 싣는 토큰 해시 (spec/openapi/ingest-config.yaml SnapshotDevice.token_hashes).

/**
 * 활성 토큰 하나의 번호와 {@code SHA-256(원문)} 16진수. ingest가 받은 토큰을 해시해 상수 시간으로 비교한다.
 *
 * @param id 토큰 번호
 * @param sha256 소문자 16진수 64자
 */
public record TokenDigest(String id, String sha256) {
}
