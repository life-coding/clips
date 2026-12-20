package dev.clipsplatform.device.registry;

// HTTP 수집 토큰의 공개 정보 (spec/openapi/device-registry.yaml DeviceToken). 원문은 담지 않는다(IC-N6).

import java.time.Instant;
import java.util.Optional;

/**
 * 활성 토큰 하나. 불변이다.
 *
 * @param id 토큰 번호(불투명, 원문이 아니다)
 * @param label 사람이 붙인 이름
 * @param createdAt 발급 시각
 * @param lastUsedAt ingest가 이 토큰으로 마지막으로 받은 시각. 아직 모으지 않으면 빈 값
 */
public record DeviceToken(String id, Optional<String> label, Instant createdAt, Optional<Instant> lastUsedAt) {
}
