package dev.clipsplatform.app.visibility.report;

// 위젯 원천 → 통계 질의 IR (docs/spec/report.md §4.3 안 A, RP-D2). 화면의 같은 일(web .../content/model.ts buildStatsRequest·
// pickInterval·nextInterval, spec/content/README.md §4.2·§4.3)을 **보고서가 쓰는 만큼만** 옮겼다. 두 벌이라 어긋날 수 있다 —
// spec/content/report-goldens.json의 같은 사례로 웹·서버가 같은 결과를 내는지 본다(ReportGoldenTest).
//
// 화면과 다른 것: 보고서에는 장비 고르개·인자·알약이 없다(보고서 화면은 인자가 없고 머리 조건만 있다) — 그래서 최종 조건은
// 펼친 request.filter 그대로다(content.yaml "화면이 질의를 완성하는 규칙" 2의 나머지 항이 비어 있다).

import dev.clipsplatform.data.query.ir.Interval;
import dev.clipsplatform.data.query.ir.TimeBuckets;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** 위젯 → 질의 규칙. 상태가 없다. */
final class WidgetQuery {

    /** README §4.3 간격 사다리. 1m·1h·1d는 롤업 단위, 15m·6h는 엔진이 거절할 수 있다. */
    static final List<String> INTERVAL_LADDER = List.of("1m", "5m", "15m", "1h", "6h", "1d");
    /** 버킷 수 상한(§4.3: 360 이하가 되는 가장 작은 값). */
    static final int MAX_BUCKETS = 360;
    /** 쌓은 막대의 버킷 상한(docs/ui/security-boards-design.md J14-10 — 화면 MAX_BAR_BUCKETS와 같다). */
    static final int MAX_BAR_BUCKETS = 96;
    /** 엔진이 거절한 간격을 건너뛰며 다시 보내는 횟수 상한(화면 MAX_INTERVAL_RETRIES와 같다 — 사다리 길이를 넘지 않는다). */
    static final int MAX_INTERVAL_RETRIES = 5;

    private static final Map<Character, Long> UNIT_MS = Map.of('s', 1_000L, 'm', 60_000L, 'h', 3_600_000L,
            'd', 86_400_000L);

    private WidgetQuery() {
    }

    /** 반열린 기간 {@code [from, to)}. */
    record Range(Instant from, Instant to) {

        Range {
            if (!to.isAfter(from)) {
                throw new IllegalArgumentException("기간 끝이 시작보다 앞이거나 같다");
            }
        }

        long spanMs() {
            return Duration.between(from, to).toMillis();
        }
    }

    /**
     * 집계 원천 → {@code POST /api/v1/stats/query}의 {@code ir}(화면 buildStatsRequest와 같다): request에서 filter·aggregation을 떼고
     * {@code time_range}(event_time)를 넣고, filter가 있으면 그대로, 시계열이면 간격을 바꾼 aggregation.
     *
     * @param request 펼친 위젯의 {@code source.request}
     * @param interval 시계열 간격. 시계열이 아니면 빈 값
     * @param zone 시스템 시간대 — 시계열이면 {@code aggregation.time_zone}에 넣어 버킷이 그 시간대 자정에서 시작한다
     *     (spec/content README §4.3 "버킷 시간대", spec/ir §3.8 3.8a — 화면도 같다)
     */
    static JsonObject statsIr(JsonObject request, Range range, Optional<String> interval, java.time.ZoneId zone) {
        JsonObject.Builder ir = JsonObject.builder();
        for (Map.Entry<String, Json> member : request.members().entrySet()) {
            if (!"filter".equals(member.getKey()) && !"aggregation".equals(member.getKey())) {
                ir.put(member.getKey(), member.getValue());
            }
        }
        ir.put("time_range", JsonObject.builder().put("from", range.from().toString()).put("to", range.to().toString())
                .put("field", "event_time").build());
        request.find("filter").filter(JsonObject.class::isInstance).ifPresent(filter -> ir.put("filter", filter));
        Json aggregation = request.find("aggregation").orElseThrow(() -> new IllegalArgumentException("집계가 없다"));
        ir.put("aggregation", withInterval(aggregation, interval, zone));
        return ir.build();
    }

    private static Json withInterval(Json aggregation, Optional<String> interval, java.time.ZoneId zone) {
        if (!(aggregation instanceof JsonObject object) || !isTimeSeries(object)) {
            return aggregation;
        }
        JsonObject.Builder out = JsonObject.builder();
        object.members().forEach(out::put);
        interval.ifPresent(value -> out.put("interval", value));
        return out.put("time_zone", zone.getId()).build();
    }

    static boolean isTimeSeries(JsonObject aggregation) {
        return aggregation.find("kind").filter(kind -> kind instanceof JsonString text
                && "time_series".equals(text.value())).isPresent();
    }

    /** 원천의 적힌 시계열 간격. 시계열이 아니면 빈 값(화면 sourceInterval). */
    static Optional<String> writtenInterval(JsonObject request) {
        return request.find("aggregation").filter(JsonObject.class::isInstance).map(JsonObject.class::cast)
                .filter(WidgetQuery::isTimeSeries).flatMap(aggregation -> aggregation.find("interval"))
                .filter(JsonString.class::isInstance).map(value -> ((JsonString) value).value());
    }

    /**
     * {@code auto_interval} 간격: 사다리에서 버킷 수가 {@code maxBuckets} 이하가 되는 가장 작은 값. {@code skip}은 엔진이 거절한 간격.
     * 사다리 끝(1d)도 넘으면 1d(화면 pickInterval).
     */
    static String pickInterval(long spanMs, Set<String> skip, int maxBuckets) {
        for (String interval : INTERVAL_LADDER) {
            if (skip.contains(interval)) {
                continue;
            }
            if (ceilDiv(spanMs, intervalMs(interval)) <= maxBuckets) {
                return interval;
            }
        }
        return "1d";
    }

    /** 엔진이 이 간격을 거절했을 때 다음 칸(화면 nextInterval). 더 없거나 사다리 밖이면 빈 값. */
    static Optional<String> nextInterval(String interval) {
        int at = INTERVAL_LADDER.indexOf(interval);
        return at < 0 || at + 1 >= INTERVAL_LADDER.size() ? Optional.empty() : Optional.of(INTERVAL_LADDER.get(at + 1));
    }

    /** {@code 5m} → 300000. 모양이 틀리면 1분(화면 intervalMs와 같다). */
    static long intervalMs(String interval) {
        if (interval.length() < 2 || interval.length() > 6) {
            return 60_000L;
        }
        Long unit = UNIT_MS.get(interval.charAt(interval.length() - 1));
        String digits = interval.substring(0, interval.length() - 1);
        if (unit == null || !digits.matches("^[1-9][0-9]{0,4}$")) {
            return 60_000L;
        }
        return Long.parseLong(digits) * unit;
    }

    /**
     * 버킷 시작 시각: {@code [from, to)}를 간격으로 자른 것. 질의에 넣은 시간대와 같은 규칙이다(그 시간대 자정에서 간격씩 — spec/ir §3.8a,
     * {@link TimeBuckets}, 화면 bucketStarts). 간격 표기가 틀리면 빈 목록.
     */
    static List<Instant> bucketStarts(Range range, String interval, java.time.ZoneId zone) {
        Interval parsed;
        try {
            parsed = Interval.parse(interval);
        } catch (IllegalArgumentException e) {
            // 엔진이 받은 간격이라 여기 오지 않는다. 틀린 값으로 버킷을 만들지 않는다(빈 그림이 거짓 그림보다 낫다).
            return List.of();
        }
        Optional<java.time.ZoneId> bucketZone = Optional.of(zone);
        long end = range.to().toEpochMilli() * 1_000L;
        List<Instant> starts = new java.util.ArrayList<>();
        // 화면과 같은 상한(MAX_BUCKETS × 4) — 간격이 틀려도 끝없이 자라지 않게.
        for (long at = TimeBuckets.startMicros(range.from().toEpochMilli() * 1_000L, parsed, bucketZone);
                at < end && starts.size() <= MAX_BUCKETS * 4; at = TimeBuckets.nextStartMicros(at, parsed, bucketZone)) {
            starts.add(Instant.ofEpochMilli(Math.floorDiv(at, 1_000L)));
        }
        return starts;
    }

    private static long ceilDiv(long a, long b) {
        return -Math.floorDiv(-a, b);
    }
}
