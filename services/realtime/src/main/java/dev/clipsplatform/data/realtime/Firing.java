package dev.clipsplatform.data.realtime;

// 발동 한 건 (alerting.yaml Firing, realtime-alerting.md §3). 발동할 때만 만든다 — 레코드마다가 아니다.
// 근거는 시각 범위다: Journal offset을 싣지 않는다(§4 "근거는 offset이 아니다" — written까지 읽은 offset은 잠정이다).

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * 발동. 불변이다.
 *
 * @param sequence 이 프로세스 안의 순번(보낸 뒤 위치 확정을 판단한다 — FiringSender.completedThrough)
 * @param firingId 멱등 키(프로세스 시작 시각 + 순번 — 재시작해도 겹치지 않는다)
 * @param kind fire·update·clear
 * @param siteId 레코드 site_id(대상이 site·device일 때). 테넌트 단위면 빈 값
 * @param scopeId 대상 값(10진수)
 * @param count fire면 창 안 건수, update면 지난 보고 뒤 더 온 건수, clear면 0
 * @param firstRecvUs 이 보고가 덮는 첫 로그의 수신 시각(fire면 t0 — 조건을 참으로 만든 로그, §4.2.1)
 * @param lastRecvUs 끝 로그의 수신 시각
 * @param evaluatedAtUs 판정한 시각(벽시계)
 * @param late 따라잡으며 판정했다(로그 수신 뒤 5초 넘게 지나 판정 — §3 "늦은 판정")
 * @param memo clear 사유(AL-D24)
 * @param detectedNanos 판정한 순간의 단조 시계(넘김 지연 계측용, 보내지 않는다)
 */
record Firing(long sequence, String firingId, Kind kind, String ruleId, int ruleVersion, long tenantId,
        OptionalLong siteId, String scopeId, List<GroupKey.Value> groupValues, long count, long firstRecvUs,
        long lastRecvUs, long evaluatedAtUs, boolean late, Optional<String> memo, long detectedNanos) {

    /** alerting.yaml Firing.kind. */
    enum Kind {
        FIRE("fire"), UPDATE("update"), CLEAR("clear");

        final String wire;

        Kind(String wire) {
            this.wire = wire;
        }
    }

    Firing {
        groupValues = List.copyOf(groupValues);
    }

    /** 본문 모양(alerting.yaml Firing). */
    JsonObject toJson() {
        List<Json> values = new ArrayList<>(groupValues.size());
        for (GroupKey.Value value : groupValues) {
            values.add(JsonObject.builder().put("field", value.field()).put("value", value.value()).build());
        }
        return JsonObject.builder()
                .put("firing_id", firingId)
                .put("kind", kind.wire)
                .put("rule_id", ruleId)
                .put("rule_version", ruleVersion)
                .put("tenant_id", tenantId)
                .put("site_id", siteId.isPresent() ? Json.of(siteId.getAsLong()) : Json.ofNull())
                .put("scope_id", scopeId)
                .put("group_values", JsonArray.of(values))
                .put("count", count)
                .put("first_recv_time", timestamp(firstRecvUs))
                .put("last_recv_time", timestamp(lastRecvUs))
                .put("evaluated_at", timestamp(evaluatedAtUs))
                .put("late", late)
                .put("memo", memo.isPresent() ? Json.of(memo.get()) : Json.ofNull())
                .build();
    }

    /** common.yaml Timestamp(RFC 3339 UTC). */
    static String timestamp(long micros) {
        return Instant.ofEpochSecond(Math.floorDiv(micros, 1_000_000L), Math.floorMod(micros, 1_000_000L) * 1_000L)
                .toString();
    }
}
