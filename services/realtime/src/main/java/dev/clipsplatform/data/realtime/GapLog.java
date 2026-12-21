package dev.clipsplatform.data.realtime;

// 잃은 구간 기록 (spec/journal/streams.md §3.5, ops-metrics.yaml JournalGap, alerting.yaml RealtimeRuleState.gaps·gaps_total).
// realtime이 따라잡기 전에 지워져 평가하지 못한 구간이다. 이 기록을 남긴 **뒤** 건너뛴 위치를 커밋한다(realtime-alerting.md §4).

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;

/** 최근 20개 + 누적 수. 스레드 안전하다(소비 스레드가 쓰고 HTTP 스레드가 읽는다). */
final class GapLog {

    /** alerting.yaml RealtimeRuleState.gaps.maxItems. */
    static final int MAX_RECENT = 20;

    /**
     * 잃은 구간 하나.
     *
     * @param generation 세대(모르면 빈 값)
     * @param fromOffset 잃은 첫 offset(포함)
     * @param toOffset 다시 읽기 시작한 곳(제외)
     */
    record Gap(OptionalLong generation, long fromOffset, long toOffset, Instant detectedAt) {

        long records() {
            return Math.max(0, toOffset - fromOffset);
        }

        JsonObject toJson() {
            return JsonObject.builder()
                    .put("generation", generation.isPresent() ? Json.of(generation.getAsLong()) : Json.ofNull())
                    .put("from_offset", fromOffset)
                    .put("to_offset", toOffset)
                    .put("records", records())
                    // 시각은 streams.md §3.5의 from_time_us가 reader에서 아직 나오지 않는다(R1 PR "남은 문제") — 모르면 null.
                    .put("from_time", Json.ofNull())
                    .put("to_time", Json.ofNull())
                    .put("detected_at", detectedAt.toString())
                    .build();
        }
    }

    private final ArrayDeque<Gap> recent = new ArrayDeque<>();
    private long total;

    synchronized void record(Gap gap) {
        recent.addFirst(gap);
        while (recent.size() > MAX_RECENT) {
            recent.removeLast();
        }
        total++;
    }

    /** 최근 순. */
    synchronized List<Gap> recent() {
        return new ArrayList<>(recent);
    }

    synchronized long total() {
        return total;
    }
}
