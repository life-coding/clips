package dev.clipsplatform.data.alerting;

// 장애 판정 → 알람 발동 → 저장 (작업 H32, alerting.md §4.4.1·§4.5, forwarding.md FW-D11). 실제 기본 알람 묶음(alert-rules.json)과
// 실제 알람 저장소(묶기·심각도 올림·자동 해결)를 거친다. 공유 PostgreSQL의 clips_h32만 쓴다(AGENTS.md §6 — 작업별 DB).

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.schema.SchemaResources;
import dev.clipsplatform.platform.audit.AuditLog;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("postgres")
class HealthAlarmIT {

    static final String DATABASE = "clips_h32";

    private final AtomicReference<HealthReading> input = new AtomicReference<>(HealthReading.EMPTY);
    private DataSource dataSource;
    private Alerting alerting;
    private HealthEvaluator evaluator;
    private long sequence;

    @BeforeEach
    void setUp() throws Exception {
        dataSource = AlertingFixture.fresh(DATABASE);
        BuiltinRules builtin;
        try (InputStream in = SchemaResources.open(SchemaResources.ALERT_RULES)) {
            builtin = BuiltinRules.fromBundle(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        alerting = Alerting.start(dataSource, new AuditLog(dataSource), new Alerting.Settings(builtin,
                SecretBox.ephemeral(), ConsoleChannel.NONE, OperatorDirectory.development(), Optional.empty()),
                Clock.systemUTC(), address -> true, List.of(Duration.ofMillis(50)));
        evaluator = alerting.healthEvaluator(input::get);
    }

    @AfterEach
    void tearDown() {
        if (evaluator != null) {
            evaluator.close();
        }
        if (alerting != null) {
            alerting.close();
        }
    }

    @Test
    void processDownOpensCriticalAlertAndAutoResolves() throws Exception {
        round(process("ingest", true, Map.of()));
        evaluator.tick();
        round(process("ingest", true, Map.of()));
        assertEquals(1, evaluator.tick().size());
        Row opened = alert("sys.process_down", "ingest");
        assertEquals("critical", opened.severity());
        assertEquals("new", opened.handling());
        assertEquals("active", opened.condition());
        assertEquals("health", opened.kind());

        round(process("ingest", false, Map.of()));
        evaluator.tick();
        round(process("ingest", false, Map.of()));
        evaluator.tick();
        Row resolved = alert("sys.process_down", "ingest");
        assertEquals("cleared", resolved.condition());
        assertEquals("resolved", resolved.handling(), "아무도 손대지 않은 장애 알람은 자동 해결(AL-Q10)");
    }

    @Test
    void diskLevelRaisesSeverityOnSameAlert() throws Exception {
        round(process("ingest", false, Map.of("disk", 0.90)));
        evaluator.tick();
        assertEquals("medium", alert("sys.disk_low", "ingest").severity());
        round(process("ingest", false, Map.of("disk", 0.97)));
        evaluator.tick();
        Row raised = alert("sys.disk_low", "ingest");
        assertEquals("critical", raised.severity(), "같은 알람의 심각도가 오른다(AL-D23)");
        assertEquals(1, count("sys.disk_low"), "새 알람을 만들지 않는다");
    }

    @Test
    void forwardingAlarmsReachTheStore() throws Exception {
        Instant now = Instant.now();
        forwarder(true, Optional.of(now), new HealthReading.ForwardRuleReading(0, 12, false,
                Optional.of(now.minus(Duration.ofSeconds(90))), OptionalDouble.of(0.9), OptionalLong.of(1)));
        List<Firing> first = evaluator.tick();
        assertEquals(2, first.size(), "끊김 60초 + 보류 80% (잃은 구간은 첫 관측이라 기준만)");
        assertEquals("high", alert("sys.forward_disconnected", "forwarder").severity());
        assertEquals("medium", alert("sys.forward_hold_high", "forwarder").severity());

        forwarder(true, Optional.of(now), new HealthReading.ForwardRuleReading(0, 12, false,
                Optional.of(now.minus(Duration.ofSeconds(90))), OptionalDouble.of(0.9), OptionalLong.of(3)));
        evaluator.tick();
        Row gap = alert("sys.forward_gap", "forwarder");
        assertEquals("critical", gap.severity());
        assertEquals(2, gap.count(), "늘어난 잃은 구간 수");
        evaluator.tick();
        evaluator.tick();
        Row cleared = alert("sys.forward_gap", "forwarder");
        assertEquals("cleared", cleared.condition());
        assertEquals("new", cleared.handling(), "잃은 구간은 자동 해결하지 않는다 — 사람이 대상 쪽을 확인한다");

        forwarder(true, Optional.of(now.minus(Duration.ofSeconds(40))), null);
        evaluator.tick();
        assertEquals("high", alert("sys.forwarder_down", "forwarder").severity());
    }

    private void round(HealthReading.ProcessReading process) {
        input.set(new HealthReading(Optional.of(new HealthReading.ProcessRound(++sequence, List.of(process))),
                Optional.empty(), Optional.empty()));
    }

    private static HealthReading.ProcessReading process(String name, boolean failed, Map<String, Double> disks) {
        return new HealthReading.ProcessReading(name, Optional.empty(), failed, disks, OptionalDouble.empty(),
                Optional.empty(), OptionalDouble.empty());
    }

    private void forwarder(boolean expected, Optional<Instant> lastOk, HealthReading.ForwardRuleReading rule) {
        List<HealthReading.ForwardRuleReading> rules = new ArrayList<>();
        if (rule != null) {
            rules.add(rule);
        }
        input.set(new HealthReading(Optional.empty(), Optional.empty(), Optional.of(new HealthReading.ForwarderReading(
                "forwarder", expected, lastOk, Instant.now().minus(Duration.ofMinutes(5)), rules))));
    }

    private record Row(String severity, String handling, String condition, String kind, long count) {
    }

    private Row alert(String ruleId, String scopeId) throws Exception {
        try (Connection connection = dataSource.getConnection(); PreparedStatement statement = connection
                .prepareStatement("SELECT severity, handling_state, condition_state, kind, count FROM data.alert "
                        + "WHERE rule_id = ? AND scope_id = ? ORDER BY created_at DESC LIMIT 1")) {
            statement.setString(1, ruleId);
            statement.setString(2, scopeId);
            try (ResultSet rows = statement.executeQuery()) {
                assertTrue(rows.next(), "알람이 없다: " + ruleId);
                return new Row(rows.getString(1), rows.getString(2), rows.getString(3), rows.getString(4),
                        rows.getLong(5));
            }
        }
    }

    private int count(String ruleId) throws Exception {
        try (Connection connection = dataSource.getConnection(); PreparedStatement statement = connection
                .prepareStatement("SELECT count(*) FROM data.alert WHERE rule_id = ?")) {
            statement.setString(1, ruleId);
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        }
    }
}
