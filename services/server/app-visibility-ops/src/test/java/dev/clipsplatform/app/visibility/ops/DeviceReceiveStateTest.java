package dev.clipsplatform.app.visibility.ops;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** 수신 상태 판정(device-registry.yaml "state 판단"·"끊김 기준"): 장비별 끊김 기준, 받은 적 없음은 끊김이 아니다. */
class DeviceReceiveStateTest {

    private static final Instant NOW = Instant.parse("2026-12-26T00:00:00Z");
    private static final Duration DEFAULT = Duration.ofSeconds(300);

    @Test
    void stateUsesTheDevicesOwnThreshold() {
        Optional<Instant> tenMinutesAgo = Optional.of(NOW.minusSeconds(600));
        assertEquals("stale", DeviceEndpoints.state(false, tenMinutesAgo, Optional.empty(), DEFAULT, NOW),
                "기본 기준(5분)이면 10분 전 수신은 끊김");
        Duration learned = DeviceStaleThreshold.resolve((t, d, fallback, at) -> Duration.ofMinutes(20), 0, 1, DEFAULT, NOW);
        assertEquals("receiving", DeviceEndpoints.state(false, tenMinutesAgo, Optional.empty(), learned, NOW),
                "10분마다 보내는 장비(학습 기준 20분)는 수신 중 — 알람과 같은 판정");
    }

    @Test
    void neverAndUnknownAreNotStale() {
        assertEquals("never", DeviceEndpoints.state(false, Optional.empty(), Optional.empty(), DEFAULT, NOW));
        assertEquals("stale", DeviceEndpoints.state(false, Optional.empty(), Optional.of(LocalDate.of(2026, 12, 20)),
                DEFAULT, NOW), "메모리에 없어도 일 요약에 날짜가 있으면 받은 적이 있다");
        assertEquals("unknown", DeviceEndpoints.state(true, Optional.empty(), Optional.empty(), DEFAULT, NOW));
    }

    @Test
    void resolveNeverShortensTheDefault() {
        assertEquals(DEFAULT, DeviceStaleThreshold.resolve((t, d, f, at) -> Duration.ofSeconds(5), 0, 1, DEFAULT, NOW));
        assertEquals(DEFAULT, DeviceStaleThreshold.resolve((t, d, f, at) -> null, 0, 1, DEFAULT, NOW));
        assertEquals(DEFAULT, DeviceStaleThreshold.resolve((t, d, f, at) -> {
            throw new IllegalStateException();
        }, 0, 1, DEFAULT, NOW));
        assertEquals(DEFAULT, DeviceStaleThreshold.resolve(DeviceStaleThreshold.fixed(), 0, 1, DEFAULT, NOW));
    }
}
