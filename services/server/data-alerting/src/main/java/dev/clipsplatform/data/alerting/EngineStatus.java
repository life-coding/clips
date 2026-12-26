package dev.clipsplatform.data.alerting;

// 알람 엔진이 살아 있나 (alerting.yaml AlertEngineStatus). 장애 판정·알람 저장·통지가 모두 server 안에 있어, 판정이 멈추면
// 아무도 알리지 못한다 — 그래서 화면이 "마지막 판정 n초 전"을 늘 보이고, 멈췄으면 경고한다("알람이 없어 평온하다"로 읽지 않게).

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;

/** 마지막으로 끝까지 돈 판정 회차. 스레드 안전하다(평가 스레드가 쓰고 API 스레드가 읽는다). */
final class EngineStatus {

    /** 이만큼 회차가 없으면 멈춘 것으로 본다: 주기(1초)의 10배. 한두 회차가 늦는 것(GC·DB 지연)은 멈춤이 아니다. */
    static final Duration STALE_AFTER = HealthEvaluator.INTERVAL.multipliedBy(10);

    private final Clock clock;
    private final Instant startedAt;
    private final AtomicReference<Instant> last = new AtomicReference<>();

    EngineStatus(Clock clock) {
        this.clock = clock;
        this.startedAt = clock.instant();
    }

    /** 판정 회차 하나가 끝까지 돌았다(판정 결과를 넘기지 못한 회차는 부르지 않는다). */
    void completed(Instant at) {
        last.accumulateAndGet(at, (before, now) -> before == null || now.isAfter(before) ? now : before);
    }

    /** {@code AlertEngineStatus} 본문. */
    JsonObject toJson() {
        Instant now = clock.instant();
        Instant at = last.get();
        boolean stale = at == null ? Duration.between(startedAt, now).compareTo(STALE_AFTER) > 0
                : Duration.between(at, now).compareTo(STALE_AFTER) > 0;
        return JsonObject.builder().put("evaluated_at", at == null ? Json.ofNull() : Json.of(at.toString()))
                .put("interval_seconds", HealthEvaluator.INTERVAL.toSeconds()).put("stale", stale).build();
    }
}
