package dev.clipsplatform.data.alerting;

// 주기 룰 평가(alerting.yaml "주기 룰 실행", alerting.md §4.2.4 #6 — 작업 H33): 발동, 억제, 저장 지연 보정, 해소(AL-D7), 판 바뀜.

import static dev.clipsplatform.data.alerting.PeriodicFixture.deny;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.ExecutionOptions;
import dev.clipsplatform.data.query.QueryCaller;
import dev.clipsplatform.data.query.QueryExecutor;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.memory.MemoryRecord;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class PeriodicEvaluatorTest {

    private static final Instant NOW = Instant.parse("2026-12-22T03:00:00Z");

    private final AlertingFixture.MutableClock clock = new AlertingFixture.MutableClock(NOW);
    private final List<Firing> submitted = new ArrayList<>();
    private final AtomicReference<List<Rules.TenantRule>> rules = new AtomicReference<>(List.of());

    private PeriodicEvaluator evaluator(List<MemoryRecord> records) {
        return new PeriodicEvaluator(PeriodicFixture.queries(PeriodicFixture.executor(records)), rules::get,
                submitted::addAll, PeriodicFixture.CODES, clock);
    }

    private void useRule(RuleDefinition rule) {
        rules.set(List.of(new Rules.TenantRule(0, rule)));
    }

    @Test
    @org.junit.jupiter.api.DisplayName("룰 하나가 예상 밖 예외를 내도 다른 룰은 평가하고 회차가 끝나지 않는다")
    void unexpectedFailureInOneRuleDoesNotStopOthers() {
        List<MemoryRecord> records = List.of(deny("10.0.0.1", 7, NOW.minusSeconds(30)),
                deny("10.0.0.1", 7, NOW.minusSeconds(20)), deny("10.0.0.1", 7, NOW.minusSeconds(15)));
        PeriodicEvaluator.Queries real = PeriodicFixture.queries(PeriodicFixture.executor(records));
        // 테넌트 1의 룰만 깨진다(질의 경로가 예상 밖 RuntimeException을 낸다).
        PeriodicEvaluator.Queries flaky = (tenantId, query, timeout) -> {
            if (tenantId == 1) {
                throw new IllegalStateException("깨진 룰");
            }
            return real.aggregate(tenantId, query, timeout);
        };
        PeriodicEvaluator evaluator = new PeriodicEvaluator(flaky, rules::get, submitted::addAll,
                PeriodicFixture.CODES, clock);
        RuleDefinition rule = PeriodicFixture.thresholdRule("user.1", 1, "1m", 3, List.of("src_ip"), "tenant", "15m");
        rules.set(List.of(new Rules.TenantRule(1, rule), new Rules.TenantRule(0, rule)));

        assertEquals(2, evaluator.evaluateDue(Optional.empty()));
        assertEquals(1, submitted.size(), "깨지지 않은 테넌트 0의 룰은 발동한다");
        assertEquals("0", submitted.get(0).scopeId());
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

    /** 장비 7(방화벽)에서 10.0.0.1 차단 2건, 장비 8(IPS)에서 같은 출발지 차단 3건(H35). */
    private static List<MemoryRecord> firewallAndIps() {
        return List.of(deny("10.0.0.1", 7, PeriodicFixture.NGFW, NOW.minusSeconds(30)),
                deny("10.0.0.1", 7, PeriodicFixture.NGFW, NOW.minusSeconds(20)),
                deny("10.0.0.1", 8, PeriodicFixture.IPS, NOW.minusSeconds(25)),
                deny("10.0.0.1", 8, PeriodicFixture.IPS, NOW.minusSeconds(15)),
                deny("10.0.0.1", 8, PeriodicFixture.IPS, NOW.minusSeconds(10)));
    }

    @Test
    void firewallOnlyRuleDoesNotCountIpsLogs() throws Exception {
        // H35: applies_to가 질의에 들어가지 않으면 IPS 3건까지 5건으로 세어 임계 3을 넘는다. 방화벽 2건뿐이라 발동하지 않아야 한다.
        PeriodicEvaluator evaluator = evaluator(firewallAndIps());
        useRule(PeriodicFixture.thresholdRule("user.fw", 1, "1m", 3, List.of("src_ip"), "tenant", "15m",
                Json.parse("[\"NGFW\"]")));
        evaluator.evaluateDue(Optional.empty());
        assertTrue(submitted.isEmpty(), "IPS 로그로는 방화벽 전용 룰이 발동하지 않는다: " + submitted);

        // 같은 로그에 IPS 전용 룰은 IPS 3건만 센다.
        useRule(PeriodicFixture.thresholdRule("user.ips", 1, "1m", 3, List.of("src_ip"), "tenant", "15m",
                Json.parse("[\"IPS\"]")));
        evaluator.evaluateDue(Optional.empty());
        assertEquals(1, submitted.size());
        assertEquals(3L, submitted.get(0).count());
    }

    @Test
    void evidenceCountMatchesFiringCount() throws Exception {
        // 센 건수와 근거 구간(AlertEvidence)이 같은 범위여야 한다 — 근거 필터로 다시 세면 발동 건수와 같다(H35 완료 기준).
        QueryExecutor executor = PeriodicFixture.executor(firewallAndIps());
        PeriodicEvaluator evaluator = new PeriodicEvaluator(PeriodicFixture.queries(executor), rules::get,
                submitted::addAll, PeriodicFixture.CODES, clock);
        RuleDefinition rule = PeriodicFixture.thresholdRule("user.fw2", 1, "1m", 2, List.of("src_ip"), "device", "15m",
                Json.parse("[\"NGFW\"]"));
        useRule(rule);
        evaluator.evaluateDue(Optional.empty());
        assertEquals(1, submitted.size(), "방화벽 장비 7만 발동한다(장비 8은 IPS): " + submitted);
        Firing firing = submitted.get(0);
        assertEquals("7", firing.scopeId());
        assertEquals(2L, firing.count());

        JsonObject evidence = FiringIntake.evidenceFilter(PeriodicFixture.CONDITIONS, PeriodicFixture.CODES, rule,
                firing).orElseThrow();
        // 상세의 근거 기간: first_at ~ last_at + 1초(AlertQueries).
        JsonObject timeRange = JsonObject.builder().put("field", "recv_time")
                .put("from", firing.firstRecvTime().toString())
                .put("to", firing.lastRecvTime().plusSeconds(1).toString()).build();
        long counted = executor.count(IrReader.readSearchQuery(JsonObject.builder().put("version", "v0")
                .put("time_range", timeRange).put("filter", evidence).build(), "").toCountQuery(),
                new QueryCaller(0, Set.of(), "test"), new ExecutionOptions(Optional.empty(), Optional.empty()))
                .outcome().count();
        assertEquals(firing.count(), counted, "근거 건수 = 발동 건수: " + evidence.toJson());
    }

    @Test
    void unknownDeviceTypeNameIsNotEvaluated() throws Exception {
        // 코드로 풀 수 없는 이름 — realtime 스냅샷이 싣지 않는 것과 같게 평가하지 않는다(빼고 세면 모든 장비가 된다).
        PeriodicEvaluator evaluator = evaluator(firewallAndIps());
        useRule(PeriodicFixture.thresholdRule("user.unknown", 1, "1m", 1, List.of(), "tenant", "15m",
                Json.parse("[\"NGFW\",\"NOT_A_TYPE\"]")));
        evaluator.evaluateDue(Optional.empty());
        assertTrue(submitted.isEmpty(), submitted.toString());
    }

    @Test
    void evaluateEveryHasTenSecondFloorAndDefault() {
        RuleDefinition rule = PeriodicFixture.thresholdRule("user.5", 1, "1m", 1, List.of(), "tenant", "15m");
        assertEquals(Duration.ofSeconds(10), PeriodicEvaluator.every(rule));
    }
}
