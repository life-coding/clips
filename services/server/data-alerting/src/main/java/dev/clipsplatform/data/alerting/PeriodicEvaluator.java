package dev.clipsplatform.data.alerting;

// 주기 룰 평가 (alerting.md §4.1 "server 스케줄러", §4.2.4 #6, §5.2 #9 — 작업 H33, 규칙은 alerting.yaml info "주기 룰 실행").
//
// 한 번 부를 때마다 때가 된 룰만 ClickHouse(질의 경로)에 묻고 발동을 알람 저장소에 넘긴다. 구간 끝은 "지금 − 저장 지연"이다 — 아직 저장되지
// 않은 로그를 "없음"으로 세면 임계를 넘은 키를 놓치고, 해소를 잘못 낸다. 발동한 키는 억제 창 동안 다시 넘기지 않는다(realtime과 같다 —
// 겹치는 구간을 두 번 세지 않게, alerting.md §4.3.3 끝 문단).

import dev.clipsplatform.data.query.AggregationOutcome;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

/**
 * 주기 룰 평가기. <b>스레드 안전하지 않다</b> — 주기 룰 작업({@link PeriodicJob}) 한 스레드만 부른다. 상태(억제·해소 세기)는 메모리에만 둔다:
 * server가 바뀌면 첫 평가에서 이미 열린 알람에 다시 발동할 수 있지만 저장소가 묶는다(통지 없음 — §4.3.3).
 */
final class PeriodicEvaluator {

    private static final System.Logger LOG = System.getLogger(PeriodicEvaluator.class.getName());

    /** 저장 지연 보정 상한. 저장이 이보다 밀리면 그 자체가 장애 알람(ingest.backlog)이고, 끝을 더 당기면 주기 룰이 멈춘 것과 같다. */
    static final Duration MAX_STORE_LAG = Duration.ofMinutes(5);

    /** 해소: 연속 2번 평가에서 조건이 사라지면(AL-D7). */
    static final int CLEAR_AFTER_MISSES = 2;

    /** 질의 하나의 시간 상한. 간격(최소 10초)을 넘기면 다음 평가가 밀린다. */
    static final Duration QUERY_TIMEOUT = Duration.ofSeconds(10);

    /** 테넌트 질의 실행(조립이 QueryExecutor로 잇는다 — 테넌트 주입은 그쪽의 유일한 지점이 한다, ADR-0002). */
    @FunctionalInterface
    interface Queries {
        AggregationOutcome aggregate(long tenantId, AggregationQuery query, Duration timeout) throws QueryException;
    }

    /** 켜진 주기 룰. */
    @FunctionalInterface
    interface RuleSource {
        List<Rules.TenantRule> periodicRules();
    }

    /** 발동 넘기기({@link Alerting#submit}). 실패하면 {@link AlertingStorageException}. */
    @FunctionalInterface
    interface Sink {
        void submit(List<Firing> firings);
    }

    /** 룰 하나의 기억. 판이 바뀌면 버린다(뜻이 바뀌었다). */
    private static final class RuleState {
        final int ruleVersion;
        Instant nextDue = Instant.MIN;
        /** 넣은 순서를 지킨다 — 상한을 넘으면 오래된 키부터 버린다. */
        final Map<String, KeyState> keys = new java.util.LinkedHashMap<>();
        boolean warned;

        RuleState(int ruleVersion) {
            this.ruleVersion = ruleVersion;
        }
    }

    /** 발동한 키 하나. */
    private static final class KeyState {
        final RuleQueries.Hit hit;
        final String scopeId;
        Instant firedAt;
        int misses;

        KeyState(RuleQueries.Hit hit, String scopeId, Instant firedAt) {
            this.hit = hit;
            this.scopeId = scopeId;
            this.firedAt = firedAt;
        }
    }

    private record RuleKey(long tenantId, String ruleId) {
    }

    private final Queries queries;
    private final RuleSource rules;
    private final Sink sink;
    private final DeviceTypeCodes deviceTypes;
    private final Clock clock;
    /** firing_id 앞머리. 재기동해도 겹치지 않게 기동 시각을 넣는다(realtime-alerting.md §3 "멱등"). */
    private final String firingPrefix;
    private long firingSequence;
    private final Map<RuleKey, RuleState> states = new HashMap<>();

    /**
     * @param deviceTypes 룰의 {@code applies_to}를 질의 조건으로 풀 때 쓴다 — 실시간 스냅샷·근거 구간과 같은 범위(H35)
     */
    PeriodicEvaluator(Queries queries, RuleSource rules, Sink sink, DeviceTypeCodes deviceTypes, Clock clock) {
        this.queries = queries;
        this.rules = rules;
        this.sink = sink;
        this.deviceTypes = deviceTypes;
        this.clock = clock;
        this.firingPrefix = "periodic-" + Long.toString(clock.millis(), 36) + "-";
    }

    /**
     * 때가 된 룰을 평가한다.
     *
     * @param storeLag 저장 지연(store 소비자 lag_seconds의 최대). 모르면 빈 값 — 0으로 본다
     * @return 이번에 평가한 룰 수
     * @throws AlertingStorageException 룰 목록이나 장비 유형 코드표를 읽지 못했다 — 다음 회차에 다시 한다
     */
    int evaluateDue(Optional<Duration> storeLag) {
        Instant now = clock.instant();
        Duration lag = storeLag.filter(value -> !value.isNegative()).orElse(Duration.ZERO);
        if (lag.compareTo(MAX_STORE_LAG) > 0) {
            lag = MAX_STORE_LAG;
        }
        // 초 단위로 내린다 — 같은 평가의 구간 경계가 밀리초 단위로 흔들리지 않게.
        Instant end = now.minus(lag).truncatedTo(ChronoUnit.SECONDS);
        List<Rules.TenantRule> current = rules.periodicRules();
        Set<RuleKey> alive = new HashSet<>();
        int evaluated = 0;
        for (Rules.TenantRule tenantRule : current) {
            RuleDefinition rule = tenantRule.rule();
            RuleKey key = new RuleKey(tenantRule.tenantId(), rule.id());
            alive.add(key);
            RuleState state = states.get(key);
            if (state == null || state.ruleVersion != rule.ruleVersion()) {
                state = new RuleState(rule.ruleVersion());
                states.put(key, state);
            }
            if (now.isBefore(state.nextDue)) {
                continue;
            }
            state.nextDue = now.plus(every(rule));
            try {
                evaluate(tenantRule.tenantId(), rule, state, end, now);
            } catch (AlertingStorageException e) {
                // 저장소를 못 쓰면 다른 룰도 못 넘긴다 — 회차를 접고 작업이 다음 박자에 다시 한다(PeriodicJob).
                throw e;
            } catch (RuntimeException e) {
                // 룰 하나의 예상 밖 실패(룰 판의 결함 등)가 다른 룰과 다음 회차를 멈추지 않게 한다. 같은 룰은 처음 한 번만 남긴다.
                if (!state.warned) {
                    LOG.log(System.Logger.Level.WARNING, "주기 룰 평가 중 예상 밖 실패: tenant={0}, rule={1}, 원인={2}",
                            String.valueOf(tenantRule.tenantId()), rule.id(), e.getClass().getName());
                    state.warned = true;
                }
            }
            evaluated++;
        }
        // 지우거나 끈 룰의 기억은 버린다. 그 룰의 열린 알람은 사람이 닫는다(룰이 없으니 조건 해소를 낼 수 없다).
        states.keySet().retainAll(alive);
        return evaluated;
    }

    /** 평가 간격(alerting.yaml "주기 룰 실행": 생략 10초, 최소 10초). */
    static Duration every(RuleDefinition rule) {
        Duration every = rule.evaluateEvery().flatMap(Durations::parse)
                .orElse(Durations.of(Durations.DEFAULT_EVALUATE_EVERY));
        return every.compareTo(Durations.MIN_EVALUATE_EVERY) < 0 ? Durations.MIN_EVALUATE_EVERY : every;
    }

    private void evaluate(long tenantId, RuleDefinition rule, RuleState state, Instant end, Instant now) {
        Duration span = rule.threshold().map(threshold -> Durations.of(threshold.window())).orElse(every(rule));
        Instant from = end.minus(span);
        Optional<AppliesTo> appliesTo = AppliesTo.resolve(rule, deviceTypes);
        if (appliesTo.isEmpty()) {
            // 장비 유형 이름을 코드로 풀 수 없다 — 실시간 스냅샷이 싣지 않는 것과 같게 평가하지 않는다(alerting.yaml "주기 룰 실행"
            // 장비 유형 행). 빼고 세면 엉뚱한 장비에서 센다. 기억은 그대로 둔다 — 유형이 등록되면 다음 간격에 이어 센다.
            if (!state.warned) {
                LOG.log(System.Logger.Level.WARNING, "주기 룰의 장비 유형 이름을 코드로 풀 수 없어 평가하지 않는다: tenant={0}, rule={1}",
                        String.valueOf(tenantId), rule.id());
                state.warned = true;
            }
            return;
        }
        List<RuleQueries.Hit> hits;
        try {
            AggregationQuery query = RuleQueries.evaluation(rule, appliesTo.get(), from, end);
            hits = RuleQueries.hits(rule, queries.aggregate(tenantId, query, QUERY_TIMEOUT));
        } catch (QueryException e) {
            // 룰 판이 IR과 어긋났거나(IrException도 QueryException이다) 질의가 실패했다. 기억은 그대로 두고 다음 간격에 다시 묻는다 — 실패를 "조건 없음"으로 세면
            // 해소를 잘못 낸다. 같은 룰에서 처음 한 번만 남긴다(10초마다 같은 줄이 쌓이지 않게).
            if (!state.warned) {
                LOG.log(System.Logger.Level.WARNING, "주기 룰을 평가하지 못했다: tenant={0}, rule={1}, 원인={2}",
                        String.valueOf(tenantId), rule.id(), e.getClass().getSimpleName());
                state.warned = true;
            }
            return;
        }
        state.warned = false;
        List<Firing> firings = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (RuleQueries.Hit hit : hits) {
            String key = hit.key();
            seen.add(key);
            KeyState known = state.keys.get(key);
            if (known != null) {
                known.misses = 0;
                if (now.isBefore(known.firedAt.plus(rule.suppressWindow()))) {
                    continue;
                }
            }
            String scopeId = scopeId(tenantId, hit);
            firings.add(firing(Firing.Kind.FIRE, tenantId, rule, scopeId, hit.groupValues(), hit.count(), from, end,
                    now));
        }
        List<String> cleared = new ArrayList<>();
        for (Map.Entry<String, KeyState> entry : state.keys.entrySet()) {
            KeyState known = entry.getValue();
            if (!seen.contains(entry.getKey()) && ++known.misses >= CLEAR_AFTER_MISSES) {
                firings.add(firing(Firing.Kind.CLEAR, tenantId, rule, known.scopeId, known.hit.groupValues(), 0, from,
                        end, now));
                cleared.add(entry.getKey());
            }
        }
        if (firings.isEmpty()) {
            return;
        }
        // 저장이 실패하면(예외) 기억을 고치지 않는다 — 다음 간격에 같은 키가 다시 발동·해소된다.
        sink.submit(firings);
        for (String key : cleared) {
            state.keys.remove(key);
        }
        for (RuleQueries.Hit hit : hits) {
            String key = hit.key();
            KeyState known = state.keys.get(key);
            if (known == null) {
                state.keys.put(key, new KeyState(hit, scopeId(tenantId, hit), now));
            } else if (!now.isBefore(known.firedAt.plus(rule.suppressWindow()))) {
                known.firedAt = now;
            }
        }
        if (state.keys.size() > RuleQueries.KEY_LIMIT) {
            // 걸린 키가 상한을 넘게 쌓이면 오래된 것부터 버린다(AL-N8과 같은 뜻 — 메모리를 키 값이 정하게 두지 않는다).
            Iterator<String> oldest = state.keys.keySet().iterator();
            while (state.keys.size() > RuleQueries.KEY_LIMIT && oldest.hasNext()) {
                oldest.next();
                oldest.remove();
            }
        }
    }

    /** 대상 값: 대상 차원 값이 있으면 그것, 없으면 테넌트(realtime-alerting.md "대상·키"). */
    private static String scopeId(long tenantId, RuleQueries.Hit hit) {
        return hit.scopeValue().orElse(Long.toString(tenantId));
    }

    private Firing firing(Firing.Kind kind, long tenantId, RuleDefinition rule, String scopeId,
            List<Firing.GroupValue> groupValues, long count, Instant from, Instant end, Instant now) {
        String id = firingPrefix + Long.toString(++firingSequence, 36);
        Optional<String> memo = kind == Firing.Kind.CLEAR ? Optional.of("주기 평가 두 번 연속 조건이 없다")
                : Optional.empty();
        return new Firing(id, kind, rule.id(), rule.ruleVersion(), tenantId, OptionalLong.empty(), scopeId,
                groupValues, count, from, end, now, false, memo, Optional.empty());
    }
}
