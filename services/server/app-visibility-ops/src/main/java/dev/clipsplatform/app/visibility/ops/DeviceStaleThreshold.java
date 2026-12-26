package dev.clipsplatform.app.visibility.ops;

import java.time.Duration;
import java.time.Instant;

/**
 * 장비 하나의 끊김 기준(device-registry.yaml "끊김 기준"). 화면의 수신 상태({@code /devices/status})와 끊김 기록
 * ({@code /devices/outages})이 같은 값을 써야 한다 — 알람 {@code sys.device_log_gap}과 다른 기준을 쓰면 같은 장비가
 * 화면·보고서·알람에서 서로 다르게 보인다. 조립(bootstrap)이 알람의 학습 문턱을 꽂고, 알람이 없으면 {@link #fixed()}다.
 */
@FunctionalInterface
public interface DeviceStaleThreshold {

    /**
     * 이 장비의 끊김 기준.
     *
     * @param tenantId 테넌트(ADR-0002)
     * @param deviceId 장비 ID
     * @param fallback 기본 기준(설정 {@code data.ingest.device_status.stale_after}). 학습 전 기준이자 학습 뒤 바닥값
     * @param now 지금 — 학습 기준은 요일·시각대마다 다르다
     * @return {@code fallback} 이상. 실패하면 구현이 {@code fallback}을 돌려준다(예외를 던지지 않는다)
     */
    Duration of(long tenantId, long deviceId, Duration fallback, Instant now);

    /**
     * {@code threshold}의 값을 바닥값·실패에 맞춰 쓴다 — 구현이 기본 기준보다 짧은 값이나 예외를 내도 화면·끊김 기록이 멈추지 않고
     * 기본 기준으로 판정한다(학습 값은 끊김을 늦출 수만 있고 앞당기지 않는다).
     */
    static Duration resolve(DeviceStaleThreshold threshold, long tenantId, long deviceId, Duration fallback, Instant now) {
        Duration value;
        try {
            value = threshold.of(tenantId, deviceId, fallback, now);
        } catch (RuntimeException e) {
            return fallback;
        }
        return value == null || value.compareTo(fallback) < 0 ? fallback : value;
    }

    /** 학습 없이 늘 기본 기준(알람 저장소가 없을 때). */
    static DeviceStaleThreshold fixed() {
        return (tenantId, deviceId, fallback, now) -> fallback;
    }
}
