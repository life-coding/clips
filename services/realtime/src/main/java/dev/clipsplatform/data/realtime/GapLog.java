package dev.clipsplatform.data.realtime;

// 잃은 구간 기록 (spec/journal/streams.md §3.5, ops-metrics.yaml JournalGap, alerting.yaml RealtimeRuleState.gaps·gaps_total).
// realtime이 따라잡기 전에 지워져 평가하지 못한 구간이다. 이 기록을 남긴 **뒤** 건너뛴 위치를 커밋한다(realtime-alerting.md §4).

import dev.clipsplatform.data.journal.Generation;
import dev.clipsplatform.data.journal.JournalGap;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;

/** 최근 20개 + 누적 수. 스레드 안전하다(소비 스레드가 쓰고 HTTP 스레드가 읽는다). */
final class GapLog {

    /** alerting.yaml RealtimeRuleState.gaps.maxItems. */
    static final int MAX_RECENT = 20;

    /**
     * 잃은 구간 하나.
     *
     * <p>세대는 합치기 키로만 쓴다. {@code JournalGap.generation}(ops-metrics.yaml)은 정수인데 Journal 세대는 16바이트 무작위
     * ID다(segment-format.md §8.1) — 정수로 옮길 수 없어 응답에는 {@code null}(모름)로 둔다(K2 남은 문제: 칸 모양은 spec이 정한다).
     *
     * @param generation 스트림 세대(모르면 빈 값)
     * @param fromOffset 잃은 첫 offset(포함)
     * @param toOffset 다시 읽기 시작한 곳(제외)
     * @param fromTimeUs 잃은 구간 시작의 근사 발생 시각(마이크로초, 0이면 모른다 — streams.md §3.5 from_time_us)
     * @param toTimeUs 다시 읽기 시작한 곳의 근사 발생 시각(같음, to_time_us)
     * @param detectedAt reader가 알아챈 시각
     */
    record Gap(Optional<Generation> generation, long fromOffset, long toOffset, long fromTimeUs, long toTimeUs,
            Instant detectedAt) {

        /**
         * Journal의 잃은 구간 알림을 옮긴다.
         *
         * @param gap 알림
         * @param fallbackNow 알림에 알아챈 시각이 없을 때 쓸 시각
         */
        static Gap of(JournalGap gap, Instant fallbackNow) {
            Instant detected = gap.detectedTimeUs() > 0 ? micros(gap.detectedTimeUs()) : fallbackNow;
            return new Gap(gap.generation(), gap.fromOffset(), gap.toOffset(), gap.fromTimeUs(), gap.toTimeUs(), detected);
        }

        long records() {
            return Math.max(0, toOffset - fromOffset);
        }

        /** (세대, from_offset)이 같으면 같은 구간이다(streams.md §3.5). 한쪽이라도 세대를 모르면 from_offset만 본다. */
        boolean sameAs(Gap other) {
            if (fromOffset != other.fromOffset) {
                return false;
            }
            return generation.isEmpty() || other.generation.isEmpty() || generation.equals(other.generation);
        }

        /** 같은 구간을 다시 받았을 때: 큰 to_offset과 아는 시각·세대를 쓴다. 처음 알아챈 시각은 지킨다. */
        Gap merge(Gap again) {
            boolean longer = again.toOffset > toOffset;
            return new Gap(generation.isPresent() ? generation : again.generation, fromOffset,
                    longer ? again.toOffset : toOffset,
                    fromTimeUs > 0 ? fromTimeUs : again.fromTimeUs,
                    longer || toTimeUs <= 0 ? again.toTimeUs : toTimeUs,
                    detectedAt);
        }

        JsonObject toJson() {
            return JsonObject.builder()
                    .put("generation", Json.ofNull())
                    .put("from_offset", fromOffset)
                    .put("to_offset", toOffset)
                    .put("records", records())
                    .put("from_time", time(fromTimeUs))
                    .put("to_time", time(toTimeUs))
                    .put("detected_at", detectedAt.toString())
                    .build();
        }

        /** 마이크로초 시각을 RFC 3339로. 0 이하(모름)는 null. */
        private static Json time(long us) {
            return us > 0 ? Json.of(Firing.timestamp(us)) : Json.ofNull();
        }

        private static Instant micros(long us) {
            return Instant.ofEpochSecond(Math.floorDiv(us, 1_000_000L), Math.floorMod(us, 1_000_000L) * 1_000L);
        }
    }

    private final ArrayDeque<Gap> recent = new ArrayDeque<>();
    private long total;

    /** 구간을 더한다. 이미 보고한 구간이면(최소 1회라 다시 온다) 합치고 누적 수를 늘리지 않는다. */
    synchronized void record(Gap gap) {
        for (Iterator<Gap> it = recent.iterator(); it.hasNext(); ) {
            Gap seen = it.next();
            if (seen.sameAs(gap)) {
                it.remove();
                recent.addFirst(seen.merge(gap));
                return;
            }
        }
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
