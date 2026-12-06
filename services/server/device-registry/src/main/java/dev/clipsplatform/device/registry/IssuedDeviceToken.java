package dev.clipsplatform.device.registry;

// 발급한 토큰 (spec/openapi/device-registry.yaml IssuedDeviceToken). 원문은 이 값에만 있다.

import java.time.Instant;
import java.util.Optional;

/**
 * 막 발급한 토큰. 원문({@link #token()})은 이 응답에만 쓰고 로그·감사·다른 응답에 넣지 않는다(IC-N6).
 * {@link #toString()}은 원문을 가린다 — 실수로 로그에 찍혀도 새지 않게.
 *
 * @param id 토큰 번호
 * @param deviceId 장비 번호
 * @param token 원문(43자 base64url)
 * @param label 사람이 붙인 이름
 * @param createdAt 발급 시각
 * @param revision 이 발급으로 오른 설정 리비전
 */
public record IssuedDeviceToken(String id, long deviceId, String token, Optional<String> label, Instant createdAt,
        long revision) {

    @Override
    public String toString() {
        return "IssuedDeviceToken[id=" + id + ", deviceId=" + deviceId + ", token=<가림>, revision=" + revision + "]";
    }
}
