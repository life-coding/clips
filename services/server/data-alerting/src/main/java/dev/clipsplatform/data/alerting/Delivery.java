package dev.clipsplatform.data.alerting;

// 발송 한 번의 결과 (alerting.yaml NotificationRecord·ChannelTestResult). 받는 쪽 응답 본문은 담지 않는다 — 시험 발송이
// 내부 포트 탐색에 쓰이지 않게(alerting.yaml testNotificationChannel).

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import java.time.Instant;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * 발송 결과.
 *
 * @param delivered 넘겼다(Webhook 2xx, SMTP 250, 화면 송신 — AL-D25)
 * @param category 실패 분류(ChannelTestResult.category). 성공이면 빈 값
 * @param statusCode HTTP 상태 코드 또는 SMTP 응답 코드
 * @param latencyMs 이 시도에 걸린 시간
 * @param message 사람이 읽는 한 줄(비밀 값·응답 본문 없음)
 */
record Delivery(boolean delivered, Optional<String> category, OptionalInt statusCode, long latencyMs,
        Optional<String> message) {

    static Delivery ok(OptionalInt statusCode, long latencyMs) {
        return new Delivery(true, Optional.empty(), statusCode, latencyMs, Optional.empty());
    }

    static Delivery failed(String category, OptionalInt statusCode, long latencyMs, String message) {
        return new Delivery(false, Optional.of(category), statusCode, latencyMs, Optional.of(message));
    }

    /** alerting.yaml ChannelTestResult. */
    JsonObject toTestResult(Instant attemptedAt) {
        return JsonObject.builder()
                .put("result", delivered ? "delivered" : "failed")
                .put("category", Fields.nullableText(category))
                .put("status_code", statusCode.isPresent() ? Json.of(statusCode.getAsInt()) : Json.ofNull())
                .put("latency_ms", latencyMs)
                .put("attempted_at", attemptedAt.toString())
                .put("message", Fields.nullableText(message))
                .build();
    }
}
