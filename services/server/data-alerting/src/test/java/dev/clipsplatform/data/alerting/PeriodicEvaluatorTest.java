package dev.clipsplatform.data.alerting;

// 주기 룰 평가(alerting.yaml "주기 룰 실행", alerting.md §4.2.4 #6 — 작업 H33): 발동, 억제, 저장 지연 보정, 해소(AL-D7), 판 바뀜.

import static dev.clipsplatform.data.alerting.PeriodicFixture.deny;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.memory.MemoryRecord;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class PeriodicEvaluatorTest {

    private static final Instant NOW = Instant.parse("2026-12-22T03:00:00Z");

    private final AlertingFixture.MutableClock clock = new AlertingFixture.MutableClock(NOW);
    private final List<Firing> submitted = new ArrayList<>();
    private final AtomicReference<List<Rules.TenantRule>> rules = new AtomicReference<>(List.of());

    private PeriodicEvaluator evaluator(List<MemoryRecord> records) {
        return new PeriodicEvaluator(PeriodicFixture.queries(PeriodicFixture.executor(records)), rules::get,
                submitted::addAll, clock);
    }

    private void useRule(RuleDefinition rule) {
        rules.set(List.of(new Rules.TenantRule(0, rule)));
    }

    @Test
    void firesOncePerKeyAndSuppressesUntilWindowEnds() {
        List<MemoryRecord> records = List.of(deny("10.0.0.1", 7, NOW.minusSeconds(30)),
                deny("10.0.0.1", 7, NOW.minusSeconds(20)), deny("10.0.0.1", 7, NOW.minusSeconds(15)),
                deny("10.0.0.2", 7, NOW.minusSeconds(15)));
        PeriodicEvaluator evaluator = evaluator(records);
        useRule(PeriodicFixture.thresholdRule("user.1", 1, "1m", 3, List.of("src_ip"), "tenant", "15m"));

        assertEquals(1, evaluator.evaluateDue(Optional.empty()));
        assertEquals(1, submitted.size());
        Firing firing = submitted.get(0);
        assertEquals(Firing.Kind.FIRE, firing.kind());
        assertEquals("user.1", firing.ruleId());
        assertEquals("0", firing.scopeId());
        assertEquals(3L, firing.count());
        assertEquals(List.of(new Firing.GroupValue("src_ip", "10.0.0.1")), firing.groupValues());

        // 간격(10초)이 안 됐다 → 평가하지 않는다. 지나면 다시 보지만 억제 창(15분) 안이라 넘기지 않는다.
        assertEquals(0, evaluator.evaluateDue(Optional.empty()));
        clock.advance(Duration.ofSeconds(10));
        assertEquals(1, evaluator.evaluateDue(Optional.empty()));
        assertEquals(1, submitted.size());
    }

    @Test
    void storeLagPullsWindowEndBack() {
        // 3초 전에 받은 로그는 저장이 10초 밀린 지금 아직 저장되지 않았을 수 있다 — 구간 끝을 10초 당겨 그 로그를 세지 않는다.
        List<MemoryRecord> records = List.of(deny("10.0.0.9", 7, NOW.minusSeconds(3)));
        PeriodicEvaluator lagging = evaluator(records);
        useRule(PeriodicFixture.thresholdRule("user.2", 1, "1m", 1, List.of(), "tenant", "15m"));
        lagging.evaluateDue(Optional.of(Duration.ofSeconds(10)));
        assertTrue(submitted.isEmpty());

        PeriodicEvaluator current = evaluator(records);
        current.evaluateDue(Optional.of(Duration.ZERO));
        assertEquals(1, submitted.size());
        assertEquals(Instant.parse("2026-12-22T02:59:00Z"), submitted.get(0).firstRecvTime());
        assertEquals(NOW, submitted.get(0).lastRecvTime());
    }

    @Test
    void clearsAfterTwoMissedEvaluationsAndFiresAgainOnNewVersion() {
        PeriodicEvaluator evaluator = evaluator(List.of(deny("10.0.0.1", 7, NOW.minusSeconds(5))));
        useRule(PeriodicFixture.thresholdRule("user.3", 1, "1m", 1, List.of(), "device", "15m"));
        evaluator.evaluateDue(Optional.empty());
        assertEquals("7", submitted.get(0).scopeId());

        // 창(1분)이 로그를 지나간 뒤: 한 번 놓침 → 아직, 두 번 놓침 → 해소(AL-D7).
        clock.advance(Duration.ofSeconds(70));
        evaluator.evaluateDue(Optional.empty());
        assertEquals(1, submitted.size());
        clock.advance(Duration.ofSeconds(10));
        evaluator.evaluateDue(Optional.empty());
        assertEquals(2, submitted.size());
        assertEquals(Firing.Kind.CLEAR, submitted.get(1).kind());
        assertEquals("7", submitted.get(1).scopeId());
    }

    @Test
    void newRuleVersionForgetsSuppression() {
        PeriodicEvaluator evaluator = evaluator(List.of(deny("10.0.0.1", 7, NOW.minusSeconds(5))));
        useRule(PeriodicFixture.thresholdRule("user.4", 1, "1m", 1, List.of(), "tenant", "15m"));
        evaluator.evaluateDue(Optional.empty());
        // 뜻이 바뀐 판은 새 룰이다 — 억제 기억을 버리고 바로 평가한다.
        useRule(PeriodicFixture.thresholdRule("user.4", 2, "1m", 1, List.of(), "tenant", "15m"));
        evaluator.evaluateDue(Optional.empty());
        assertEquals(2, submitted.size());
        assertEquals(2, submitted.get(1).ruleVersion());
    }

    @Test
    void evaluateEveryHasTenSecondFloorAndDefault() {
        RuleDefinition rule = PeriodicFixture.thresholdRule("user.5", 1, "1m", 1, List.of(), "tenant", "15m");
        assertEquals(Duration.ofSeconds(10), PeriodicEvaluator.every(rule));
    }
}
