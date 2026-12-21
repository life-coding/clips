package dev.clipsplatform.data.realtime;

// 룰 하나의 상태 (alerting.yaml RealtimeRuleState.rules[]). server가 1초마다 읽어 룰 목록 status를 채운다(realtime-alerting.md §5).

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * 룰 상태. 불변이다.
 *
 * @param lastFiredAtUs 마지막 fire 시각(벽시계 마이크로초)
 * @param error 싣지 못한 이유(state가 ERROR일 때)
 */
record RuleStatus(String ruleId, int ruleVersion, long tenantId, State state, int keysTracked, long keysDroppedTotal,
        OptionalLong lastFiredAtUs, Optional<String> error) {

    /** alerting.yaml RealtimeRuleState.rules[].state. */
    enum State {
        OK("ok"), KEY_LIMIT_EXCEEDED("key_limit_exceeded"), ERROR("error");

        final String wire;

        State(String wire) {
            this.wire = wire;
        }
    }

    /** 오류 칸 상한(alerting.yaml rules[].error.maxLength). */
    static final int MAX_ERROR_CHARS = 512;

    static RuleStatus error(String ruleId, int ruleVersion, long tenantId, String reason) {
        return new RuleStatus(ruleId, ruleVersion, tenantId, State.ERROR, 0, 0, OptionalLong.empty(),
                Optional.of(SafeText.clip(reason, MAX_ERROR_CHARS - 1)));
    }

    JsonObject toJson() {
        return JsonObject.builder()
                .put("rule_id", ruleId)
                .put("rule_version", ruleVersion)
                .put("tenant_id", tenantId)
                .put("state", state.wire)
                .put("keys_tracked", keysTracked)
                .put("keys_dropped_total", keysDroppedTotal)
                .put("last_fired_at", lastFiredAtUs.isPresent() ? Json.of(Firing.timestamp(lastFiredAtUs.getAsLong()))
                        : Json.ofNull())
                .put("error", error.isPresent() ? Json.of(error.get()) : Json.ofNull())
                .build();
    }
}
