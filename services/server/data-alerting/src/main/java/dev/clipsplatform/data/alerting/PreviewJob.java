package dev.clipsplatform.data.alerting;

// "지난 7일이면 몇 번" 미리보기 작업 (alerting.md §4.7, AL-R12·AL-D26, alerting.yaml info "7일 미리보기" — 작업 H33).
//
// 룰을 버킷별 시계열 집계로 바꿔(RuleQueries.preview) 7일을 한 번에 센다. 60초 상한(AL-D26)을 넘기면 지난 24시간을 세서 × 7로 환산하고
// extrapolated로 표시한다. 고정 버킷이라 실제(미끄럼 창)보다 적게 나올 수 있다 — approximate는 늘 참이다.

import dev.clipsplatform.data.query.AggregationOutcome;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.QueryTimeoutException;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.platform.job.JobContext;
import dev.clipsplatform.platform.job.JobHandler;
import dev.clipsplatform.platform.job.JobOutcome;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 미리보기 작업 핸들러. 상태가 없어 스레드 안전하다(동시 실행 상한은 조립이 1로 건다 — §4.7 "부하"). */
public final class PreviewJob implements JobHandler {

    /** 작업 종류(alerting.yaml previewAlertRule). */
    public static final String KIND = "alerting.preview";

    /** 시간 상한(AL-D26). */
    static final Duration LIMIT = Duration.ofSeconds(60);

    /** 7일 질의에 주는 시간. 넘으면 남은 시간으로 24시간을 센다 — 둘을 합쳐 상한 안이게. */
    static final Duration FULL_QUERY_BUDGET = Duration.ofSeconds(45);

    /** 24시간 질의의 최소 시간. 7일 질의가 상한을 거의 다 먹어도 환산할 기회는 준다. */
    static final Duration MIN_FALLBACK_BUDGET = Duration.ofSeconds(10);

    static final int DAYS = 7;
    private static final int TOP_KEYS = 5;
    private static final int EXAMPLES = 5;

    /** 저장해 둔 초안 → 적용 값({@link Rules#draft(long, JsonObject)} — 만들기와 같은 검증). */
    @FunctionalInterface
    interface Drafts {
        RuleDefinition draft(long tenantId, JsonObject spec) throws Rejection;
    }

    private final Drafts rules;
    private final PeriodicEvaluator.Queries queries;
    private final DeviceTypeCodes deviceTypes;
    private final Clock clock;

    /** @param deviceTypes 룰의 {@code applies_to}를 질의 조건으로 풀 때 쓴다(주기 평가와 같은 범위 — H35) */
    PreviewJob(Drafts rules, PeriodicEvaluator.Queries queries, DeviceTypeCodes deviceTypes, Clock clock) {
        this.rules = rules;
        this.queries = queries;
        this.deviceTypes = deviceTypes;
        this.clock = clock;
    }

    @Override
    public String kind() {
        return KIND;
    }

    /**
     * 미리보기 한 번.
     *
     * @return 결과(AlertRulePreviewResult). 취소를 보면 결과 없이 돌아온다
     * @throws IllegalArgumentException 저장된 초안이 이제 거절된다(그 사이 채널이 지워졌다 등) — 실패로 끝난다
     * @throws QueryException 질의가 실패했다(시간 초과가 아닌 것)
     */
    @Override
    public JobOutcome run(JobContext context) throws QueryException {
        long started = System.nanoTime();
        RuleDefinition rule;
        try {
            rule = rules.draft(context.tenantId(), Fields.requestObject(context.paramsJson()));
        } catch (Rejection e) {
            throw new IllegalArgumentException("미리보기 초안이 거절됐다: " + e.getMessage(), e);
        }
        Instant to = clock.instant().truncatedTo(ChronoUnit.SECONDS);
        Instant from = to.minus(Duration.ofDays(DAYS));
        Optional<AppliesTo> appliesTo = AppliesTo.resolve(rule, deviceTypes);
        if (appliesTo.isEmpty()) {
            // 장비 유형 이름을 코드로 풀 수 없는 룰은 실시간·주기 어디서도 평가하지 않는다 — 발동 0건(alerting.yaml "7일 미리보기", H35).
            return JobOutcome.done(result(rule, count(rule, List.of()), false, from, to, Optional.empty(),
                    (System.nanoTime() - started) / 1_000_000L).toJson());
        }
        boolean extrapolated = false;
        AggregationOutcome outcome;
        try {
            outcome = queries.aggregate(context.tenantId(), RuleQueries.preview(rule, appliesTo.get(), from, to),
                    FULL_QUERY_BUDGET);
        } catch (QueryTimeoutException e) {
            if (context.cancelRequested()) {
                return JobOutcome.done();
            }
            // AL-D26: 7일이 상한 안에 안 끝난다 → 지난 24시간 × 7로 환산한다(환산이라고 표시).
            extrapolated = true;
            from = to.minus(Duration.ofDays(1));
            Duration left = LIMIT.minusNanos(System.nanoTime() - started);
            outcome = queries.aggregate(context.tenantId(), RuleQueries.preview(rule, appliesTo.get(), from, to),
                    left.compareTo(MIN_FALLBACK_BUDGET) < 0 ? MIN_FALLBACK_BUDGET : left);
        }
        if (context.cancelRequested()) {
            return JobOutcome.done();
        }
        List<RuleQueries.Hit> hits = new ArrayList<>(RuleQueries.hits(rule, outcome));
        hits.sort(Comparator.comparing(hit -> hit.bucket().orElse(Instant.EPOCH)));
        Counted counted = count(rule, hits);
        long tookMillis = (System.nanoTime() - started) / 1_000_000L;
        return JobOutcome.done(result(rule, counted, extrapolated, from, to, outcome.fromRollup(), tookMillis)
                .toJson());
    }

    /** 걸린 버킷 → 억제 창을 적용한 알림. */
    private record Counted(long firings, List<RuleQueries.Hit> notified, Map<String, Long> perKey,
            Map<String, RuleQueries.Hit> keyHit) {
    }

    /**
     * 같은 키가 억제 창 안에서 다시 걸리면 알림이 아니다(§4.7 "억제 창을 적용해 알림 횟수로 줄인다"). 연달아 걸리는 동안은 첫 번만 센다 —
     * 실제 흐름에서 열린 알람에 묶이는 것과 같다.
     */
    static Counted count(RuleDefinition rule, List<RuleQueries.Hit> sortedHits) {
        Duration suppress = rule.suppressWindow();
        Map<String, Instant> lastFiring = new HashMap<>();
        List<RuleQueries.Hit> notified = new ArrayList<>();
        Map<String, Long> perKey = new LinkedHashMap<>();
        Map<String, RuleQueries.Hit> keyHit = new HashMap<>();
        for (RuleQueries.Hit hit : sortedHits) {
            String key = hit.key();
            Instant at = hit.bucket().orElse(Instant.EPOCH);
            Instant previous = lastFiring.put(key, at);
            if (previous == null || !at.isBefore(previous.plus(suppress))) {
                notified.add(hit);
                perKey.merge(key, 1L, Long::sum);
                keyHit.putIfAbsent(key, hit);
            }
        }
        return new Counted(sortedHits.size(), notified, perKey, keyHit);
    }

    private static JsonObject result(RuleDefinition rule, Counted counted, boolean extrapolated, Instant from,
            Instant to, Optional<Boolean> fromRollup, long tookMillis) {
        long scale = extrapolated ? DAYS : 1;
        LocalDate last = to.minusNanos(1).atZone(ZoneOffset.UTC).toLocalDate();
        LocalDate first = last.minusDays(DAYS - 1L);
        long[] perDay = new long[DAYS];
        for (RuleQueries.Hit hit : counted.notified()) {
            LocalDate date = hit.bucket().orElse(from).atZone(ZoneOffset.UTC).toLocalDate();
            int index = (int) Math.max(0, Math.min(DAYS - 1, ChronoUnit.DAYS.between(first, date)));
            perDay[index]++;
        }
        List<Json> days = new ArrayList<>(DAYS);
        for (int i = 0; i < DAYS; i++) {
            // 환산이면 하루 값(24시간 전체)을 7일에 같게 둔다(alerting.yaml per_day).
            long value = extrapolated ? counted.notified().size() : perDay[i];
            days.add(JsonObject.builder().put("date", first.plusDays(i).toString()).put("notifications", value)
                    .build());
        }
        List<Json> top = new ArrayList<>();
        counted.perKey().entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                .limit(TOP_KEYS)
                .forEach(entry -> top.add(JsonObject.builder()
                        .put("group_values", groupValues(rule, counted.keyHit().get(entry.getKey())))
                        .put("notifications", entry.getValue() * scale).build()));
        List<Json> examples = new ArrayList<>();
        for (RuleQueries.Hit hit : counted.notified().subList(0, Math.min(EXAMPLES, counted.notified().size()))) {
            examples.add(JsonObject.builder().put("at", hit.bucket().orElse(from).toString())
                    .put("group_values", groupValues(rule, hit)).put("count", hit.count()).build());
        }
        return JsonObject.builder()
                .put("notifications_total", counted.notified().size() * scale)
                .put("firings_total", counted.firings() * scale)
                .put("approximate", true)
                .put("extrapolated", extrapolated)
                .put("evaluated_range", JsonObject.builder().put("field", "recv_time").put("from", from.toString())
                        .put("to", to.toString()).build())
                .put("kind", rule.kind().wire())
                .put("kind_reasons", Fields.textArray(rule.kindReasons().subList(0,
                        Math.min(8, rule.kindReasons().size()))))
                .put("per_day", JsonArray.of(days))
                .put("top_keys", JsonArray.of(top))
                .put("examples", JsonArray.of(examples))
                .put("from_rollup", fromRollup.isPresent() ? Json.of(fromRollup.get()) : Json.ofNull())
                .put("took_ms", tookMillis)
                .build();
    }

    /** 대상 차원 값(장비·사이트)을 앞에 둔 묶음 키 값. 계약 상한 4개. */
    private static JsonArray groupValues(RuleDefinition rule, RuleQueries.Hit hit) {
        List<Firing.GroupValue> values = new ArrayList<>();
        Optional<String> scopeField = RuleQueries.scopeField(rule);
        if (scopeField.isPresent() && hit.scopeValue().isPresent()) {
            values.add(new Firing.GroupValue(scopeField.get(), hit.scopeValue().get()));
        }
        for (Firing.GroupValue value : hit.groupValues()) {
            if (values.size() < RuleQueries.MAX_DIMENSIONS) {
                values.add(value);
            }
        }
        return FiringIntake.groupValuesJson(values);
    }
}
