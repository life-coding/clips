package dev.clipsplatform.data.alerting;

// server 상태 평가기 (alerting.md §4.1·§4.2.3·§4.2.4·§5.2 #5, forwarding.md §4.12 FW-D11, 작업 H32).
//
// 1초마다 입력(HealthReading)을 읽어 장애 판정을 하고, 판정이 바뀌면 발동(fire·clear)을 같은 프로세스의 알람 저장소에 넘긴다
// (Alerting.submit — realtime의 내부 HTTP 발동과 같은 처리). 판정은 콘텐츠 룰의 health.check 이름으로 고른다 — 룰 ID를 코드에
// 적지 않는다(ADR-0009, AN-K3: 임계·단계는 룰의 params·levels).
//
// | check                 | 판정 (params 기본값은 콘텐츠 값과 같다)                                          | 대상·묶음 키              |
// | process.down          | 수집 연속 N회 실패(unreachable·error). stale은 실패가 아니다(§4.2.4 #2)           | process                   |
// | disk.usage            | 파티션 사용률이 levels의 gte 이상 — 가장 높은 단계의 심각도                        | process × partition       |
// | ingest.backlog        | store 소비자 지연 > store_lag_seconds, 또는 역압·UDP 버림이 drop_for 동안 계속     | process                   |
// | realtime.lag          | realtime 소비자 지연 > lag_seconds가 for 동안 계속                                 | process                   |
// | device.log_gap        | 마지막 수신 후 gap이 지났다(한 번도 받지 않은 장비는 판정하지 않는다)              | device                    |
// | forward.process_stale | 켜진 전송 규칙이 있는데 forwarder 지표가 stale_for 동안 안 온다                    | process                   |
// | forward.disconnected  | 끊긴 지 for가 지났다(exclude_udp면 UDP 제외)                                      | process × rule_id         |
// | forward.hold          | hold_ratio가 levels의 gte 이상                                                     | process × rule_id         |
// | forward.gap           | gaps_total이 늘었다(첫 관측·되감김은 기준만 잡는다)                                | process × rule_id         |
// | store.rollup_error    | io.store_rollup_errors_total이 늘었다(첫 관측·되감김은 기준만 잡는다, H39 PA-4)      | process(ingest)           |
// | store.retention_early_delete | io.store_retention_early_deleted_days_total이 늘었다(같은 규칙, FX11 ST-G3) | process(ingest)           |
// | audit.backlog         | 감사 아웃박스 적체 ≥ max_pending, 또는 가장 오래된 것이 max_age보다 오래됐다(AC-R21) | process(server)           |
// notify.failure는 여기서 판정하지 않는다 — 통지 발송기가 실패한 그 자리에서 낸다(Alerting.notifyFailure).
//
// 해소: 조건이 연속 2번 평가에서 사라지면 clear(AL-D7). 수집 회차 기반 판정(process.*·disk·backlog·realtime)은 수집 순번이
// 바뀐 회차만 평가한다 — 수집이 멈췄을 때 같은 회차를 두 번 세지 않게.

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonBool;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * 상태 평가기. {@link #start()}로 1초 주기를 시작하고 {@link #close()}로 멈춘다.
 *
 * <p>스레드: 판정 상태는 평가 스레드 하나({@code health-evaluator})만 고친다. {@link #tick()}을 직접 부르는 테스트는
 * {@link #start()}를 부르지 않는다.
 */
public final class HealthEvaluator implements AutoCloseable {

    /** 평가 간격. 지표 수집 간격(OpsSettings 1초)과 같다 — 5초 예산의 F1(alerting.md §4.2.3). */
    public static final Duration INTERVAL = Duration.ofSeconds(1);

    /** 조건이 이만큼 연속으로 사라지면 해소한다(AL-D7). */
    static final int CLEAR_AFTER = 2;

    /** 룰 목록을 다시 읽는 간격. 덮어쓰기(임계·켜기/끄기)가 이 안에 반영된다. 매초 룰마다 DB를 읽지 않으려고 둔다. */
    static final Duration RULE_CACHE = Duration.ofSeconds(5);

    static final String PROCESS_DOWN = "process.down";
    static final String DISK_USAGE = "disk.usage";
    static final String INGEST_BACKLOG = "ingest.backlog";
    static final String REALTIME_LAG = "realtime.lag";
    static final String DEVICE_LOG_GAP = "device.log_gap";
    static final String FORWARD_PROCESS_STALE = "forward.process_stale";
    static final String FORWARD_DISCONNECTED = "forward.disconnected";
    static final String FORWARD_HOLD = "forward.hold";
    static final String FORWARD_GAP = "forward.gap";
    static final String AUDIT_BACKLOG = "audit.backlog";
    static final String STORE_ROLLUP_ERROR = "store.rollup_error";
    static final String STORE_RETENTION_EARLY_DELETE = "store.retention_early_delete";

    /** 감사 적체 알람의 대상 이름. 감사 아웃박스는 server 프로세스의 것이다(ops-metrics.yaml ProcessName). */
    static final String AUDIT_SCOPE = "server";

    /** 묶음 키 필드 이름(alert-rule.schema.json README §4.33 "process × 파티션", 전송 "process × rule_id"). */
    static final String PARTITION_FIELD = "partition";
    static final String RULE_ID_FIELD = "rule_id";

    /** 시스템 장애 알람의 테넌트(온프레미스 기본값, ADR-0002). 장비·전송 규칙 알람은 그 장비·규칙의 테넌트다. */
    static final long SYSTEM_TENANT = 0;

    private static final String CLEAR_MEMO = "조건이 연속 두 번 평가에서 사라졌다";

    private static final System.Logger LOG = System.getLogger(HealthEvaluator.class.getName());

    /** 입력. 평가 스레드에서 불린다 — 오래 걸리면 안 된다(이미 모아 둔 값을 옮기기만 한다). */
    @FunctionalInterface
    public interface Source {
        HealthReading read();
    }

    /** 테넌트의 켜진 health 룰(덮어쓰기 적용). */
    @FunctionalInterface
    interface RuleSource {
        List<RuleDefinition> healthRules(long tenantId);
    }

    /** 발동 넘기기. 실패하면 {@link AlertingStorageException} — 다음 평가에서 다시 낸다. */
    @FunctionalInterface
    interface Sink {
        void submit(List<Firing> firings);
    }

    private final Source source;
    private final RuleSource rules;
    private final Sink sink;
    private final Clock clock;
    /** firing_id 앞머리. 재기동해도 겹치지 않게 기동 시각을 넣는다(realtime-alerting.md §3 "멱등"). */
    private final String firingPrefix;
    private long firingSequence;

    private final Map<Key, Condition> conditions = new HashMap<>();
    /** "~ 동안 계속" 판정: 원시 조건이 처음 선 시각. */
    private final Map<Key, Instant> heldSince = new HashMap<>();
    /** 프로세스 → 연속 수집 실패 수. */
    private final Map<String, Integer> failures = new HashMap<>();
    /** (테넌트, 규칙) → 마지막으로 알린 누적 수(forward.gap의 gaps_total, store.rollup_error·store.retention_early_delete의 누적 수). */
    private final Map<Key, Long> gapBaseline = new HashMap<>();
    private final Map<Long, CachedRules> ruleCache = new HashMap<>();
    private long lastSequence = Long.MIN_VALUE;
    private ScheduledExecutorService scheduler;

    /**
     * 장비 로그 끊김 임계(MO-R2 — DeviceGapBaselines). 학습 전이거나 {@code learned}가 거짓이면 {@code gap}을 그대로 돌려준다.
     */
    @FunctionalInterface
    interface GapThreshold {
        Duration threshold(long tenantId, long deviceId, boolean useLearned, Duration gap, Instant now);

        /** 학습 없이 고정 임계만(H32 동작). */
        GapThreshold FIXED = (tenantId, deviceId, useLearned, gap, now) -> gap;
    }

    private final GapThreshold gapThreshold;
    /** 끝까지 돈 회차를 알릴 곳(EngineStatus). 평가 스레드만 부른다. */
    private volatile Consumer<Instant> rounds = at -> { };

    HealthEvaluator(Source source, RuleSource rules, Sink sink, Clock clock) {
        this(source, rules, sink, clock, GapThreshold.FIXED);
    }

    HealthEvaluator(Source source, RuleSource rules, Sink sink, Clock clock, GapThreshold gapThreshold) {
        this.source = source;
        this.rules = rules;
        this.sink = sink;
        this.clock = clock;
        this.gapThreshold = gapThreshold;
        this.firingPrefix = "hl-" + Long.toString(clock.millis(), 36) + "-";
    }

    /** 끝까지 돈 판정 회차(판정 결과를 넘기지 못한 회차는 빼고)를 알릴 곳을 정한다. {@link #start()} 전에 부른다. */
    void reportRoundsTo(Consumer<Instant> listener) {
        this.rounds = listener;
    }

    /** 1초 주기를 시작한다. 두 번 부르면 예외. */
    public synchronized void start() {
        if (scheduler != null) {
            throw new IllegalStateException("이미 시작했다");
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name("health-evaluator").daemon(true).factory());
        scheduler.scheduleWithFixedDelay(this::tickSafely, INTERVAL.toMillis(), INTERVAL.toMillis(),
                TimeUnit.MILLISECONDS);
    }

    private void tickSafely() {
        try {
            tick();
        } catch (RuntimeException e) {
            // 한 번의 실패로 평가 스레드가 죽으면 장애 알람이 조용히 멈춘다. 원인 메시지에 외부 값이 섞일 수 있어 종류만 남긴다.
            LOG.log(System.Logger.Level.WARNING, "상태 평가 한 회차가 실패했다: {0}", e.getClass().getName());
        }
    }

    /**
     * 한 회차. 판정이 바뀐 것만 발동으로 넘긴다.
     *
     * @return 넘긴 발동(테스트가 본다). 넘기지 못했으면 빈 목록
     */
    List<Firing> tick() {
        Instant now = clock.instant();
        HealthReading reading = source.read();
        List<Change> changes = new ArrayList<>();
        Map<Long, Map<String, RuleDefinition>> byTenant = new HashMap<>();
        Map<String, RuleDefinition> system = rulesFor(SYSTEM_TENANT, now, byTenant);
        reading.processes().ifPresent(round -> {
            if (round.sequence() != lastSequence) {
                lastSequence = round.sequence();
                processChecks(round, system, now, changes);
            }
        });
        reading.devices().ifPresent(devices -> deviceChecks(devices, now, byTenant, changes));
        reading.forwarder().ifPresent(forwarder -> forwardChecks(forwarder, system, now, byTenant, changes));
        reading.audit().ifPresent(audit -> auditChecks(audit, system, now, changes));
        if (changes.isEmpty()) {
            rounds.accept(now);
            return List.of();
        }
        List<Firing> firings = changes.stream().map(Change::firing).toList();
        try {
            sink.submit(firings);
        } catch (AlertingStorageException e) {
            LOG.log(System.Logger.Level.WARNING, "장애 발동 {0}건을 저장하지 못했다. 다음 평가에서 다시 낸다", firings.size());
            return List.of();
        }
        changes.forEach(change -> change.apply().run());
        rounds.accept(now);
        return firings;
    }

    // ---------------------------------------------------------------- 수집 회차 판정

    private void processChecks(HealthReading.ProcessRound round, Map<String, RuleDefinition> system, Instant now,
            List<Change> changes) {
        Optional<RuleDefinition> down = Optional.ofNullable(system.get(PROCESS_DOWN));
        Optional<RuleDefinition> disk = Optional.ofNullable(system.get(DISK_USAGE));
        Optional<RuleDefinition> backlog = Optional.ofNullable(system.get(INGEST_BACKLOG));
        Optional<RuleDefinition> realtime = Optional.ofNullable(system.get(REALTIME_LAG));
        Optional<RuleDefinition> rollupError = Optional.ofNullable(system.get(STORE_ROLLUP_ERROR));
        Optional<RuleDefinition> earlyDelete = Optional.ofNullable(system.get(STORE_RETENTION_EARLY_DELETE));
        for (HealthReading.ProcessReading process : round.processes()) {
            String label = process.label();
            int failed = process.failed() ? failures.merge(label, 1, Integer::sum) : 0;
            if (!process.failed()) {
                failures.remove(label);
            }
            down.ifPresent(rule -> observe(rule, SYSTEM_TENANT, label, List.of(),
                    failed >= (int) number(rule, "consecutive_failures", 2), Optional.empty(), 1, now, changes));
            if (process.failed()) {
                // 수집에 실패한 프로세스의 다른 값은 모른다 — 발동도 해소도 하지 않는다(값이 없다고 해소로 보지 않는다).
                continue;
            }
            disk.ifPresent(rule -> process.diskUsage().forEach((partition, ratio) -> {
                Optional<Wire.Severity> level = level(rule, ratio);
                observe(rule, SYSTEM_TENANT, label, List.of(new Firing.GroupValue(PARTITION_FIELD, partition)),
                        level.isPresent(), level, 1, now, changes);
            }));
            backlog.ifPresent(rule -> backlog(rule, process, now, changes));
            // 롤업 오류(H39): 원본은 저장됐고 롤업만 빠졌다 — 지나간 일이라 늘어난 만큼 발동만 한다(콘텐츠 auto_resolve false).
            rollupError.ifPresent(rule -> process.rollupErrorsTotal().ifPresent(total ->
                    increased(rule, SYSTEM_TENANT, label, "", List.of(), total, now, changes)));
            // 보관 기간보다 일찍 지움(FX11): 지운 날은 되돌릴 수 없다 — 늘어난 날 수만큼 발동만 한다(콘텐츠 auto_resolve false).
            earlyDelete.ifPresent(rule -> process.retentionEarlyDeletedDaysTotal().ifPresent(total ->
                    increased(rule, SYSTEM_TENANT, label, "", List.of(), total, now, changes)));
            realtime.ifPresent(rule -> process.realtimeLagSeconds().ifPresent(lag -> {
                Key key = key(rule, SYSTEM_TENANT, label, List.of());
                boolean held = held(key, lag > number(rule, "lag_seconds", 2), duration(rule, "for", "3s"), now);
                observe(rule, SYSTEM_TENANT, label, List.of(), held, Optional.empty(), 1, now, changes);
            }));
        }
    }

    private void backlog(RuleDefinition rule, HealthReading.ProcessReading process, Instant now, List<Change> changes) {
        if (process.storeLagSeconds().isEmpty() && process.dropping().isEmpty()) {
            return;
        }
        String label = process.label();
        boolean lagging = process.storeLagSeconds().isPresent()
                && process.storeLagSeconds().getAsDouble() > number(rule, "store_lag_seconds", 60);
        Key dropKey = new Key(rule.id() + "#drop", SYSTEM_TENANT, label, "");
        boolean dropping = held(dropKey, process.dropping().orElse(false), duration(rule, "drop_for", "10s"), now);
        observe(rule, SYSTEM_TENANT, label, List.of(), lagging || dropping, Optional.empty(), 1, now, changes);
    }

    // ---------------------------------------------------------------- 장비

    /**
     * 장비 로그 끊김. 학습 전(본 지 1주 미만)에는 고정 임계 {@code gap}(기본 5분)으로 알람을 내고(MO-N4 v2, G4), 학습 뒤에는
     * {@code params.learned}가 참이면 {@code max(2 × 평소 주기, gap)}이다(MO-R2 — DeviceGapBaselines, 작업 H33).
     */
    private void deviceChecks(List<HealthReading.DeviceReading> devices, Instant now,
            Map<Long, Map<String, RuleDefinition>> byTenant, List<Change> changes) {
        for (HealthReading.DeviceReading device : devices) {
            if (device.lastReceivedAt().isEmpty()) {
                continue;
            }
            RuleDefinition rule = rulesFor(device.tenantId(), now, byTenant).get(DEVICE_LOG_GAP);
            if (rule == null) {
                continue;
            }
            Duration threshold = gapThreshold.threshold(device.tenantId(), device.deviceId(),
                    bool(rule, "learned", false), duration(rule, "gap", "5m"), now);
            boolean gap = Duration.between(device.lastReceivedAt().get(), now).compareTo(threshold) > 0;
            observe(rule, device.tenantId(), Long.toString(device.deviceId()), List.of(), gap, Optional.empty(), 1,
                    now, changes);
        }
    }

    // ---------------------------------------------------------------- 감사 적체 (AC-R21)

    /**
     * 감사가 본체에 못 들어가고 쌓인다. 건수 기준과 나이 기준 중 하나만 넘어도 알린다(access.md §4.4.3 "10,000건 또는 10분") — 설정 변경이
     * 드문 장비에서는 건수가 안 쌓여도 전달이 멈춘 것을 나이로 안다.
     */
    private void auditChecks(HealthReading.AuditReading audit, Map<String, RuleDefinition> system, Instant now,
            List<Change> changes) {
        RuleDefinition rule = system.get(AUDIT_BACKLOG);
        if (rule == null) {
            return;
        }
        boolean many = audit.pending() >= number(rule, "max_pending", 10_000);
        boolean old = audit.oldestPendingAt()
                .filter(at -> Duration.between(at, now).compareTo(duration(rule, "max_age", "10m")) >= 0).isPresent();
        observe(rule, SYSTEM_TENANT, AUDIT_SCOPE, List.of(), many || old, Optional.empty(), Math.max(1, audit.pending()),
                now, changes);
    }

    // ---------------------------------------------------------------- 전송 (FW-D11)

    private void forwardChecks(HealthReading.ForwarderReading forwarder, Map<String, RuleDefinition> system,
            Instant now, Map<Long, Map<String, RuleDefinition>> byTenant, List<Change> changes) {
        RuleDefinition stale = system.get(FORWARD_PROCESS_STALE);
        if (stale != null) {
            Instant base = forwarder.lastCollectedAt().orElse(forwarder.since());
            boolean down = forwarder.expected()
                    && Duration.between(base, now).compareTo(duration(stale, "stale_for", "30s")) >= 0;
            observe(stale, SYSTEM_TENANT, forwarder.label(), List.of(), down, Optional.empty(), 1, now, changes);
        }
        for (HealthReading.ForwardRuleReading rule : forwarder.rules()) {
            Map<String, RuleDefinition> tenantRules = rulesFor(rule.tenantId(), now, byTenant);
            List<Firing.GroupValue> group = List.of(new Firing.GroupValue(RULE_ID_FIELD, Long.toString(rule.ruleId())));
            RuleDefinition disconnected = tenantRules.get(FORWARD_DISCONNECTED);
            if (disconnected != null) {
                boolean skip = rule.udp() && bool(disconnected, "exclude_udp", true);
                boolean down = !skip && rule.disconnectedSince()
                        .filter(since -> Duration.between(since, now)
                                .compareTo(duration(disconnected, "for", "60s")) >= 0)
                        .isPresent();
                observe(disconnected, rule.tenantId(), forwarder.label(), group, down, Optional.empty(), 1, now,
                        changes);
            }
            RuleDefinition hold = tenantRules.get(FORWARD_HOLD);
            if (hold != null && rule.holdRatio().isPresent()) {
                Optional<Wire.Severity> level = level(hold, rule.holdRatio().getAsDouble());
                observe(hold, rule.tenantId(), forwarder.label(), group, level.isPresent(), level, 1, now, changes);
            }
            RuleDefinition gap = tenantRules.get(FORWARD_GAP);
            if (gap != null && rule.gapsTotal().isPresent()) {
                increased(gap, rule.tenantId(), forwarder.label(), Long.toString(rule.ruleId()), group,
                        rule.gapsTotal().getAsLong(), now, changes);
            }
        }
    }

    /**
     * 누적 수 판정(잃은 구간 forward.gap, 롤업 오류 store.rollup_error): 누적 수가 늘었으면 그만큼을 건수로 발동한다(열린 알람이면
     * 묶인다). 첫 관측과 되감김(원천 프로세스 재시작으로 0부터)은 기준만 잡는다 — server가 뜨기 전에 생긴 것은 이미 알렸는지 알 수
     * 없어서다.
     */
    private void increased(RuleDefinition rule, long tenantId, String label, String baseId, List<Firing.GroupValue> group,
            long total, Instant now, List<Change> changes) {
        Key baseKey = new Key(rule.id(), tenantId, label, baseId);
        Long base = gapBaseline.get(baseKey);
        if (base == null || total < base) {
            gapBaseline.put(baseKey, total);
            observe(rule, tenantId, label, group, false, Optional.empty(), 0, now, changes);
            return;
        }
        long added = total - base;
        if (added == 0) {
            observe(rule, tenantId, label, group, false, Optional.empty(), 0, now, changes);
            return;
        }
        Key key = key(rule, tenantId, label, group);
        Condition condition = conditions.computeIfAbsent(key, ignored -> new Condition());
        condition.clearStreak = 0;
        Wire.Severity severity = rule.severity();
        changes.add(new Change(firing(Firing.Kind.FIRE, rule, tenantId, label, group, added, now,
                Optional.of(severity)), () -> {
                    condition.active = true;
                    condition.severity = Optional.of(severity);
                    gapBaseline.put(baseKey, total);
                }));
    }

    // ---------------------------------------------------------------- 공통

    /**
     * 조건 하나를 본다. 처음 나빠지면(또는 단계가 오르면) fire, 연속 {@link #CLEAR_AFTER}번 좋으면 clear를 낸다. 상태는 넘기기에
     * 성공한 뒤에만 바꾼다(실패하면 다음 회차에 같은 판정을 다시 낸다).
     */
    private void observe(RuleDefinition rule, long tenantId, String scopeId, List<Firing.GroupValue> group,
            boolean bad, Optional<Wire.Severity> level, long count, Instant now, List<Change> changes) {
        Key key = key(rule, tenantId, scopeId, group);
        Condition condition = conditions.get(key);
        if (bad) {
            Condition current = condition == null ? new Condition() : condition;
            if (condition == null) {
                conditions.put(key, current);
            }
            current.clearStreak = 0;
            Wire.Severity severity = level.orElse(rule.severity());
            boolean raised = current.severity.filter(previous -> severity.rank() > previous.rank()).isPresent();
            if (!current.active || raised) {
                changes.add(new Change(firing(Firing.Kind.FIRE, rule, tenantId, scopeId, group, Math.max(count, 1),
                        now, Optional.of(severity)), () -> {
                            current.active = true;
                            current.severity = Optional.of(severity);
                        }));
            }
            return;
        }
        if (condition == null) {
            return;
        }
        if (!condition.active) {
            conditions.remove(key);
            return;
        }
        condition.clearStreak++;
        if (condition.clearStreak >= CLEAR_AFTER) {
            changes.add(new Change(firing(Firing.Kind.CLEAR, rule, tenantId, scopeId, group, 0, now,
                    Optional.empty()), () -> conditions.remove(key)));
        }
    }

    /** 원시 조건이 {@code duration} 동안 이어졌나. 끊기면 다시 센다. */
    private boolean held(Key key, boolean raw, Duration duration, Instant now) {
        if (!raw) {
            heldSince.remove(key);
            return false;
        }
        Instant since = heldSince.computeIfAbsent(key, ignored -> now);
        return Duration.between(since, now).compareTo(duration) >= 0;
    }

    private Firing firing(Firing.Kind kind, RuleDefinition rule, long tenantId, String scopeId,
            List<Firing.GroupValue> group, long count, Instant now, Optional<Wire.Severity> severity) {
        String id = firingPrefix + Long.toString(++firingSequence, 36);
        return new Firing(id, kind, rule.id(), rule.ruleVersion(), tenantId, OptionalLong.empty(),
                Firing.storable(scopeId, 128), group, count, now, now, now, false,
                kind == Firing.Kind.CLEAR ? Optional.of(CLEAR_MEMO) : Optional.empty(),
                severity.map(Wire.Severity::wire));
    }

    private static Key key(RuleDefinition rule, long tenantId, String scopeId, List<Firing.GroupValue> group) {
        StringBuilder text = new StringBuilder();
        for (Firing.GroupValue value : group) {
            text.append(value.field()).append('=').append(value.value()).append('|');
        }
        return new Key(rule.id(), tenantId, scopeId, text.toString());
    }

    /** 이 테넌트의 켜진 health 룰, 판정 이름 → 룰. 같은 판정의 룰이 둘이면(사용자는 health 룰을 못 만든다) ID 순 첫 번째. */
    private Map<String, RuleDefinition> rulesFor(long tenantId, Instant now,
            Map<Long, Map<String, RuleDefinition>> byTenant) {
        return byTenant.computeIfAbsent(tenantId, tenant -> {
            CachedRules cached = ruleCache.get(tenant);
            if (cached == null || Duration.between(cached.at(), now).compareTo(RULE_CACHE) >= 0) {
                try {
                    cached = new CachedRules(now, index(rules.healthRules(tenant)));
                    ruleCache.put(tenant, cached);
                } catch (AlertingStorageException e) {
                    LOG.log(System.Logger.Level.WARNING, "장애 알람 룰을 읽지 못했다. 앞 판으로 평가한다");
                    if (cached == null) {
                        return Map.of();
                    }
                }
            }
            return cached.byCheck();
        });
    }

    private static Map<String, RuleDefinition> index(List<RuleDefinition> rules) {
        Map<String, RuleDefinition> byCheck = new HashMap<>();
        rules.stream().sorted(Comparator.comparing(RuleDefinition::id))
                .filter(rule -> rule.kind() == Wire.RuleKind.HEALTH && rule.enabled())
                .forEach(rule -> rule.health().flatMap(health -> Fields.text(health, "check"))
                        .ifPresent(check -> byCheck.putIfAbsent(check, rule)));
        return byCheck;
    }

    /** 단계: {@code gte} 이하인 것 중 가장 높은 단계의 심각도. 단계가 없거나 어느 것에도 닿지 않으면 빈 값. */
    static Optional<Wire.Severity> level(RuleDefinition rule, double value) {
        Optional<JsonArray> levels = rule.health().flatMap(health -> Fields.array(health, "levels"));
        if (levels.isEmpty()) {
            return Optional.empty();
        }
        Optional<Wire.Severity> best = Optional.empty();
        double bestGte = Double.NEGATIVE_INFINITY;
        for (Json item : levels.get().items()) {
            if (!(item instanceof JsonObject level) || !(level.find("gte").orElse(null) instanceof JsonNumber gte)) {
                continue;
            }
            Optional<Wire.Severity> severity = Fields.text(level, "severity").flatMap(Wire.Severity::of);
            if (severity.isPresent() && value >= gte.doubleValue() && gte.doubleValue() >= bestGte) {
                best = severity;
                bestGte = gte.doubleValue();
            }
        }
        return best;
    }

    private static Optional<Json> param(RuleDefinition rule, String name) {
        return rule.health().flatMap(health -> Fields.object(health, "params")).flatMap(params -> params.find(name));
    }

    static double number(RuleDefinition rule, String name, double fallback) {
        return param(rule, name).filter(JsonNumber.class::isInstance).map(value -> ((JsonNumber) value).doubleValue())
                .orElse(fallback);
    }

    static boolean bool(RuleDefinition rule, String name, boolean fallback) {
        return param(rule, name).filter(JsonBool.class::isInstance).map(value -> ((JsonBool) value).value())
                .orElse(fallback);
    }

    /** 기간 칸: {@code "60s"} 꼴 글자 또는 초 숫자. 틀리면 기본값(콘텐츠는 생성기가 검증했다 — 덮어쓰기도 API가 검증한다). */
    static Duration duration(RuleDefinition rule, String name, String fallback) {
        Optional<Json> value = param(rule, name);
        if (value.isPresent() && value.get() instanceof JsonString text) {
            Optional<Duration> parsed = Durations.parse(text.value());
            if (parsed.isPresent()) {
                return parsed.get();
            }
        }
        if (value.isPresent() && value.get() instanceof JsonNumber seconds && seconds.doubleValue() >= 0) {
            return Duration.ofMillis((long) (seconds.doubleValue() * 1000));
        }
        return Durations.of(fallback);
    }

    @Override
    public synchronized void close() {
        if (scheduler != null) {
            scheduler.shutdownNow();
            try {
                scheduler.awaitTermination(INTERVAL.toMillis() * 2, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            scheduler = null;
        }
    }

    private record Key(String ruleId, long tenantId, String scopeId, String group) {
    }

    /** 판정 하나의 상태. 평가 스레드만 고친다(그래서 가변이다). */
    private static final class Condition {
        private boolean active;
        private int clearStreak;
        private Optional<Wire.Severity> severity = Optional.empty();
    }

    private record CachedRules(Instant at, Map<String, RuleDefinition> byCheck) {
    }

    /** 넘길 발동과, 넘기기에 성공한 뒤 바꿀 상태. */
    private record Change(Firing firing, Runnable apply) {
    }
}
