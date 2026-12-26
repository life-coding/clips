package dev.clipsplatform.data.alerting;

// 상태 평가기 판정 (작업 H32, alerting.md §4.2.4·§4.4.1, forwarding.md FW-D11). 룰은 실제 생성물(schema/gen/json/alert-rules.json)이다 —
// 콘텐츠의 check 이름·params·levels를 평가기가 그대로 알아듣는지가 이 테스트의 절반이다. DB 없이 돈다(룰·발동 자리를 가짜로 꽂는다).

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.schema.SchemaResources;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class HealthEvaluatorTest {

    private static final Instant START = Instant.parse("2026-12-21T00:00:00Z");

    private final TestClock clock = new TestClock(START);
    private final AtomicReference<HealthReading> input = new AtomicReference<>(HealthReading.EMPTY);
    private final List<Firing> submitted = new ArrayList<>();
    private final AtomicBoolean storageDown = new AtomicBoolean();
    private HealthEvaluator evaluator;
    private long sequence;

    @BeforeEach
    void setUp() throws IOException {
        BuiltinRules builtin;
        try (InputStream in = SchemaResources.open(SchemaResources.ALERT_RULES)) {
            builtin = BuiltinRules.fromBundle(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        List<RuleDefinition> health = builtin.all().stream().filter(rule -> rule.kind() == Wire.RuleKind.HEALTH)
                .toList();
        evaluator = new HealthEvaluator(input::get, tenant -> health, firings -> {
            if (storageDown.get()) {
                throw new AlertingStorageException("시험: 저장소 없음", null);
            }
            submitted.addAll(firings);
        }, clock);
    }

    @Test
    void engineStatusShowsLastCompletedRoundAndGoesStale() {
        // 알람 엔진 마지막 판정 시각(alerting.yaml AlertEngineStatus): 판정 결과를 넘기지 못한 회차는 끝난 것으로 치지 않는다.
        EngineStatus engine = new EngineStatus(clock);
        evaluator.reportRoundsTo(engine::completed);
        assertEquals("{\"evaluated_at\":null,\"interval_seconds\":1,\"stale\":false}", engine.toJson().toJson());
        evaluator.tick();
        assertEquals("{\"evaluated_at\":\"" + START + "\",\"interval_seconds\":1,\"stale\":false}",
                engine.toJson().toJson());

        storageDown.set(true);
        round(process("ingest", true));
        evaluator.tick();
        clock.advance(Duration.ofSeconds(1));
        round(process("ingest", true));
        evaluator.tick();
        assertEquals("{\"evaluated_at\":\"" + START + "\",\"interval_seconds\":1,\"stale\":false}",
                engine.toJson().toJson(), "저장하지 못한 회차는 시각을 올리지 않는다");
        clock.advance(Duration.ofSeconds(10));
        assertEquals("{\"evaluated_at\":\"" + START + "\",\"interval_seconds\":1,\"stale\":true}",
                engine.toJson().toJson(), "10초 넘게 판정이 없으면 멈춘 것이다");
    }

    @Test
    void engineStatusIsStaleWhenNoRoundEverCompletes() {
        EngineStatus engine = new EngineStatus(clock);
        clock.advance(Duration.ofSeconds(11));
        assertEquals("{\"evaluated_at\":null,\"interval_seconds\":1,\"stale\":true}", engine.toJson().toJson());
    }

    @Test
    void processDownAfterTwoFailedRoundsAndClearsAfterTwoGood() {
        round(process("ingest", true));
        assertEquals(List.of(), evaluator.tick(), "한 번 실패는 깜빡임일 수 있다");
        round(process("ingest", true));
        Firing fire = single(evaluator.tick());
        assertEquals("sys.process_down", fire.ruleId());
        assertEquals(Firing.Kind.FIRE, fire.kind());
        assertEquals("ingest", fire.scopeId());
        assertEquals(Optional.of("critical"), fire.severity());
        assertEquals(List.of(), evaluator.tick(), "같은 수집 회차는 다시 세지 않는다");
        round(process("ingest", true));
        assertEquals(List.of(), evaluator.tick(), "이미 열린 판정은 다시 내지 않는다");
        round(process("ingest", false));
        assertEquals(List.of(), evaluator.tick());
        round(process("ingest", false));
        Firing clear = single(evaluator.tick());
        assertEquals(Firing.Kind.CLEAR, clear.kind());
        assertEquals("sys.process_down", clear.ruleId());
    }

    // 감사 적체(작업 P5, AC-R21): 건수 기준 또는 나이 기준 하나만 넘어도 알리고, 비워지면 두 번 뒤 해소한다.
    @Test
    void auditBacklogFiresOnCountOrAgeAndClears() {
        input.set(new HealthReading(Optional.empty(), Optional.empty(), Optional.empty(),
                Optional.of(new HealthReading.AuditReading(3, Optional.of(START)))));
        assertEquals(List.of(), evaluator.tick(), "조금 쌓였고 오래되지 않았다");
        input.set(new HealthReading(Optional.empty(), Optional.empty(), Optional.empty(),
                Optional.of(new HealthReading.AuditReading(10_000, Optional.of(START)))));
        Firing many = single(evaluator.tick());
        assertEquals("sys.audit_backlog", many.ruleId());
        assertEquals("server", many.scopeId());
        input.set(new HealthReading(Optional.empty(), Optional.empty(), Optional.empty(),
                Optional.of(new HealthReading.AuditReading(0, Optional.empty()))));
        evaluator.tick();
        assertEquals(Firing.Kind.CLEAR, single(evaluator.tick()).kind(), "두 번 연속 비면 해소");

        // 설정 변경이 드문 장비: 한 건이어도 10분 넘게 못 넘어가면 알린다.
        input.set(new HealthReading(Optional.empty(), Optional.empty(), Optional.empty(),
                Optional.of(new HealthReading.AuditReading(1, Optional.of(START.minus(Duration.ofMinutes(11)))))));
        assertEquals("sys.audit_backlog", single(evaluator.tick()).ruleId());
    }

    @Test
    void diskLevelsRaiseSeverity() {
        round(new HealthReading.ProcessReading("ingest", Optional.empty(), false, Map.of("data", 0.90),
                OptionalDouble.empty(), Optional.empty(), OptionalDouble.empty()));
        Firing medium = single(evaluator.tick());
        assertEquals("sys.disk_low", medium.ruleId());
        assertEquals(Optional.of("medium"), medium.severity());
        assertEquals(List.of(new Firing.GroupValue("partition", "data")), medium.groupValues());
        round(new HealthReading.ProcessReading("ingest", Optional.empty(), false, Map.of("data", 0.97),
                OptionalDouble.empty(), Optional.empty(), OptionalDouble.empty()));
        Firing critical = single(evaluator.tick());
        assertEquals(Optional.of("critical"), critical.severity(), "단계가 오르면 다시 낸다(AL-D23)");
    }

    @Test
    void realtimeLagMustHoldForThreeSeconds() {
        for (int i = 0; i < 3; i++) {
            round(new HealthReading.ProcessReading("realtime", Optional.empty(), false, Map.of(),
                    OptionalDouble.empty(), Optional.empty(), OptionalDouble.of(5)));
            assertEquals(List.of(), evaluator.tick(), i + "초째");
            clock.advance(Duration.ofSeconds(1));
        }
        round(new HealthReading.ProcessReading("realtime", Optional.empty(), false, Map.of(),
                OptionalDouble.empty(), Optional.empty(), OptionalDouble.of(5)));
        assertEquals("sys.realtime_lag", single(evaluator.tick()).ruleId());
    }

    @Test
    void storeLagIsBacklog() {
        round(new HealthReading.ProcessReading("ingest", Optional.empty(), false, Map.of(), OptionalDouble.of(61),
                Optional.of(false), OptionalDouble.empty()));
        assertEquals("sys.ingest_backlog", single(evaluator.tick()).ruleId());
    }

    @Test
    void deviceGapUsesDeviceScopeAndTenant() {
        input.set(new HealthReading(Optional.empty(), Optional.of(List.of(
                new HealthReading.DeviceReading(0, 42, Optional.of(START.minus(Duration.ofMinutes(6)))),
                new HealthReading.DeviceReading(0, 43, Optional.of(START.minus(Duration.ofMinutes(1)))),
                new HealthReading.DeviceReading(0, 44, Optional.empty()))), Optional.empty()));
        Firing fire = single(evaluator.tick());
        assertEquals("sys.device_log_gap", fire.ruleId());
        assertEquals("42", fire.scopeId());
    }

    @Test
    void deviceGapUsesLearnedThresholdAfterLearning() throws IOException {
        // MO-R2·MO-N4 v2(작업 H33): 42는 학습이 끝나 평소 간격 30분 → 임계 max(2 × 30분, 5분) = 1시간, 43은 학습 전 → 고정 5분.
        BuiltinRules builtin;
        try (InputStream in = SchemaResources.open(SchemaResources.ALERT_RULES)) {
            builtin = BuiltinRules.fromBundle(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        List<RuleDefinition> health = builtin.all().stream().filter(rule -> rule.kind() == Wire.RuleKind.HEALTH)
                .toList();
        HealthEvaluator learned = new HealthEvaluator(input::get, tenant -> health, submitted::addAll, clock,
                (tenantId, deviceId, useLearned, gap, now) -> useLearned && deviceId == 42 ? Duration.ofHours(1) : gap);
        input.set(new HealthReading(Optional.empty(), Optional.of(List.of(
                new HealthReading.DeviceReading(0, 42, Optional.of(START.minus(Duration.ofMinutes(10)))),
                new HealthReading.DeviceReading(0, 43, Optional.of(START.minus(Duration.ofMinutes(10)))))),
                Optional.empty()));
        Firing fire = single(learned.tick());
        assertEquals("43", fire.scopeId());
        input.set(new HealthReading(Optional.empty(), Optional.of(List.of(
                new HealthReading.DeviceReading(0, 42, Optional.of(START.minus(Duration.ofMinutes(61)))))),
                Optional.empty()));
        assertEquals("42", single(learned.tick()).scopeId());
    }

    @Test
    void forwardDisconnectedExcludesUdp() {
        forwarder(true, Optional.of(START), List.of(
                rule(12, false, Optional.of(START.minus(Duration.ofSeconds(61))), OptionalDouble.of(0.1), 0),
                rule(13, true, Optional.of(START.minus(Duration.ofSeconds(61))), OptionalDouble.of(0.1), 0)));
        Firing fire = single(evaluator.tick());
        assertEquals("sys.forward_disconnected", fire.ruleId());
        assertEquals("forwarder", fire.scopeId());
        assertEquals(List.of(new Firing.GroupValue("rule_id", "12")), fire.groupValues());
        assertEquals(Optional.of("high"), fire.severity());
    }

    @Test
    void forwardHoldAtEightyPercent() {
        forwarder(true, Optional.of(START), List.of(rule(12, false, Optional.empty(), OptionalDouble.of(0.79), 0)));
        assertEquals(List.of(), evaluator.tick());
        forwarder(true, Optional.of(START), List.of(rule(12, false, Optional.empty(), OptionalDouble.of(0.8), 0)));
        Firing fire = single(evaluator.tick());
        assertEquals("sys.forward_hold_high", fire.ruleId());
        assertEquals(Optional.of("medium"), fire.severity());
    }

    @Test
    void forwardGapFiresOnIncreaseOnly() {
        forwarder(true, Optional.of(START), List.of(rule(12, false, Optional.empty(), OptionalDouble.empty(), 3)));
        assertEquals(List.of(), evaluator.tick(), "첫 관측은 기준만 잡는다");
        forwarder(true, Optional.of(START), List.of(rule(12, false, Optional.empty(), OptionalDouble.empty(), 5)));
        Firing fire = single(evaluator.tick());
        assertEquals("sys.forward_gap", fire.ruleId());
        assertEquals(2, fire.count());
        assertEquals(Optional.of("critical"), fire.severity());
        assertEquals(List.of(), evaluator.tick());
        assertEquals(Firing.Kind.CLEAR, single(evaluator.tick()).kind(), "늘지 않으면 조건은 해소된다(해결은 사람이)");
    }

    @Test
    void rollupErrorFiresOnIncreaseOnly() {
        round(rollupErrors(OptionalLong.empty()));
        assertEquals(List.of(), evaluator.tick(), "모르면 판정하지 않는다");
        round(rollupErrors(OptionalLong.of(2)));
        assertEquals(List.of(), evaluator.tick(), "첫 관측은 기준만 잡는다(server가 뜨기 전 오류는 알렸는지 모른다)");
        round(rollupErrors(OptionalLong.of(5)));
        Firing fire = single(evaluator.tick());
        assertEquals("sys.rollup_error", fire.ruleId());
        assertEquals("ingest", fire.scopeId());
        assertEquals(3, fire.count());
        round(rollupErrors(OptionalLong.of(0)));
        assertEquals(List.of(), evaluator.tick(), "되감김(ingest 재기동)은 기준만 다시 잡는다");
        round(rollupErrors(OptionalLong.of(1)));
        assertEquals(Firing.Kind.FIRE, single(evaluator.tick()).kind());
    }

    /** FX11: 디스크 상한이 보관 기간 안의 날을 지웠다 — 고객이 아는 보관 기간과 실제가 달라졌다. 지운 날은 되돌릴 수 없어 발동만 한다. */
    @Test
    void retentionEarlyDeleteFiresOnIncreaseOnly() {
        round(earlyDeletes(OptionalLong.empty()));
        assertEquals(List.of(), evaluator.tick(), "모르면(디스크 상한 없음) 판정하지 않는다");
        round(earlyDeletes(OptionalLong.of(1)));
        assertEquals(List.of(), evaluator.tick(), "첫 관측은 기준만 잡는다");
        round(earlyDeletes(OptionalLong.of(3)));
        Firing fire = single(evaluator.tick());
        assertEquals("sys.retention_early_delete", fire.ruleId());
        assertEquals("ingest", fire.scopeId());
        assertEquals(2, fire.count(), "건수 = 늘어난 날 수");
        round(earlyDeletes(OptionalLong.of(3)));
        assertEquals(List.of(), evaluator.tick(), "늘지 않으면 다시 내지 않는다");
    }

    private static HealthReading.ProcessReading earlyDeletes(OptionalLong total) {
        return new HealthReading.ProcessReading("ingest", Optional.empty(), false, Map.of(), OptionalDouble.empty(),
                Optional.empty(), OptionalDouble.empty(), OptionalLong.empty(), total);
    }

    private static HealthReading.ProcessReading rollupErrors(OptionalLong total) {
        return new HealthReading.ProcessReading("ingest", Optional.empty(), false, Map.of(), OptionalDouble.empty(),
                Optional.empty(), OptionalDouble.empty(), total);
    }

    @Test
    void forwarderStaleOnlyWhenRulesExpectIt() {
        forwarder(false, Optional.empty(), List.of());
        clock.advance(Duration.ofSeconds(31));
        assertEquals(List.of(), evaluator.tick(), "켜진 규칙이 없으면 forwarder가 없어도 된다");
        forwarder(true, Optional.of(START), List.of());
        Firing fire = single(evaluator.tick());
        assertEquals("sys.forwarder_down", fire.ruleId());
        assertEquals("forwarder", fire.scopeId());
    }

    @Test
    void failedSubmitIsRetriedNextTick() {
        storageDown.set(true);
        round(process("ingest", true));
        evaluator.tick();
        round(process("ingest", true));
        assertEquals(List.of(), evaluator.tick());
        storageDown.set(false);
        round(process("ingest", true));
        assertEquals("sys.process_down", single(evaluator.tick()).ruleId(), "넘기지 못한 판정은 다시 낸다");
        assertTrue(submitted.stream().allMatch(firing -> firing.firingId().startsWith("hl-")));
    }

    private void round(HealthReading.ProcessReading... processes) {
        input.set(new HealthReading(Optional.of(new HealthReading.ProcessRound(++sequence, List.of(processes))),
                Optional.empty(), Optional.empty()));
    }

    private static HealthReading.ProcessReading process(String name, boolean failed) {
        return new HealthReading.ProcessReading(name, Optional.empty(), failed, Map.of(), OptionalDouble.empty(),
                Optional.empty(), OptionalDouble.empty());
    }

    private void forwarder(boolean expected, Optional<Instant> lastCollected,
            List<HealthReading.ForwardRuleReading> rules) {
        input.set(new HealthReading(Optional.empty(), Optional.empty(), Optional.of(
                new HealthReading.ForwarderReading("forwarder", expected, lastCollected, START, rules))));
    }

    private static HealthReading.ForwardRuleReading rule(long id, boolean udp, Optional<Instant> disconnected,
            OptionalDouble hold, long gaps) {
        return new HealthReading.ForwardRuleReading(0, id, udp, disconnected, hold, OptionalLong.of(gaps));
    }

    private static Firing single(List<Firing> firings) {
        assertEquals(1, firings.size(), () -> "발동 수: " + firings);
        return firings.get(0);
    }

    /** 손으로 돌리는 시계. */
    static final class TestClock extends Clock {
        private final AtomicReference<Instant> now;

        TestClock(Instant start) {
            this.now = new AtomicReference<>(start);
        }

        void advance(Duration duration) {
            now.updateAndGet(instant -> instant.plus(duration));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    }
}
