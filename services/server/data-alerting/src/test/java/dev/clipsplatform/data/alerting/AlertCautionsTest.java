package dev.clipsplatform.data.alerting;

// 주의 문장 계산 (작업 S30, alerting.yaml AlertCaution). 실제 기본 알람 묶음(schema/gen/json/alert-rules.json)의 위협 룰 3개를 메모리 질의
// 엔진으로 센다 — 콘텐츠의 caution 칸이 IR 검증을 지나 기대한 문장이 되는지 본다. 네트워크·DB는 쓰지 않는다(AGENTS.md §6).

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.ExecutionOptions;
import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryCaller;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.QueryExecutor;
import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.query.ir.CountQuery;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonNull;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.memory.MemoryRecord;
import dev.clipsplatform.data.schema.SchemaResources;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class AlertCautionsTest {

    private static final Instant AT = Instant.parse("2026-12-22T01:00:00Z");
    private static final AlertCautions.FieldTypes TYPES = field -> SchemaFieldRegistry.load().find(field)
            .map(definition -> definition.type().literalType());

    private static BuiltinRules builtin;

    @BeforeAll
    static void load() throws IOException {
        try (InputStream in = SchemaResources.open(SchemaResources.ALERT_RULES)) {
            builtin = BuiltinRules.fromBundle(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    private static RuleDefinition.Caution caution(String ruleId) {
        return builtin.find(ruleId).flatMap(RuleDefinition::caution)
                .orElseThrow(() -> new AssertionError(ruleId + "에 주의 질문이 없다"));
    }

    private static AlertCautions memory(List<MemoryRecord> records) {
        QueryExecutor executor = PeriodicFixture.executor(records);
        return new AlertCautions((tenantId, query, timeout) -> executor.count(query,
                new QueryCaller((int) tenantId, Set.of(), "test"),
                new ExecutionOptions(Optional.empty(), Optional.of(timeout))).outcome().count(), TYPES);
    }

    private static AlertCautions.Scope scope(List<Firing.GroupValue> groups) {
        return new AlertCautions.Scope(0, "tenant", "0", groups, AT, AT.plusSeconds(61));
    }

    private static MemoryRecord log(String category, String action, String srcIp, Instant at) {
        return MemoryRecord.builder(0, 1, at).recvTime(at).string("category", category).string("action", action)
                .ip("src_ip", srcIp).build();
    }

    private static String text(Json caution) {
        return Fields.text(assertInstanceOf(JsonObject.class, caution), "text").orElseThrow();
    }

    @Test
    void firewallBlockCountsAllowedFromSameSource() {
        List<MemoryRecord> records = new ArrayList<>();
        records.add(log("traffic", "deny", "10.0.0.9", AT.plusSeconds(1)));
        records.add(log("traffic", "allow", "10.0.0.9", AT.plusSeconds(2)));
        records.add(log("traffic", "allow", "10.0.0.9", AT.plusSeconds(3)));
        records.add(log("traffic", "allow", "10.0.0.8", AT.plusSeconds(3)));
        records.add(log("traffic", "allow", "10.0.0.9", AT.minusSeconds(5)));
        // 같은 장비의 IPS 허용(category threat)은 방화벽 허용이 아니다
        records.add(log("threat", "allow", "10.0.0.9", AT.plusSeconds(4)));

        Json caution = memory(records).compute(caution("fw.mass_block_same_src"),
                scope(List.of(new Firing.GroupValue("src_ip", "10.0.0.9"))));
        assertEquals("차단 알람인데 같은 출발지에서 허용된 로그 2건이 섞여 있다", text(caution));
        JsonObject object = (JsonObject) caution;
        assertEquals(2L, Fields.integer(object, "count").orElseThrow());
        assertEquals("recv_time", Fields.text(Fields.object(object, "time_range").orElseThrow(), "field").orElseThrow());
        assertTrue(object.toJson().contains("{\"type\":\"ip\",\"value\":\"10.0.0.9\"}"), object.toJson());

        // 허용이 없으면 보일 조건(≥ 1) 미만 → 빈 칸
        assertInstanceOf(JsonNull.class, memory(records).compute(caution("fw.mass_block_same_src"),
                scope(List.of(new Firing.GroupValue("src_ip", "10.0.0.7")))));
    }

    @Test
    void ipsCountsDetectOnlyAndDdosNeedsTwoStarts() {
        List<MemoryRecord> ips = List.of(
                MemoryRecord.builder(0, 1, AT).recvTime(AT).string("category", "threat").string("action", "detect")
                        .string("signature", "SQL Injection").ip("src_ip", "10.0.0.5").build(),
                MemoryRecord.builder(0, 1, AT).recvTime(AT).string("category", "threat").string("action", "deny")
                        .string("signature", "SQL Injection").ip("src_ip", "10.0.0.5").build());
        assertEquals("같은 출발지·공격 중 1건은 막지 않고 탐지만 했다", text(memory(ips).compute(
                caution("ips.high_severity_attack"), scope(List.of(new Firing.GroupValue("signature", "SQL Injection"),
                        new Firing.GroupValue("src_ip", "10.0.0.5"))))));

        List<MemoryRecord> ddos = new ArrayList<>();
        ddos.add(MemoryRecord.builder(0, 1, AT).recvTime(AT).string("attack_phase", "start").string("zone", "web")
                .build());
        List<Firing.GroupValue> zone = List.of(new Firing.GroupValue("zone", "web"));
        // 시작 1번은 count_gte 2 미만
        assertInstanceOf(JsonNull.class, memory(ddos).compute(caution("ddos.attack_start"), scope(zone)));
        ddos.add(MemoryRecord.builder(0, 1, AT.plusSeconds(30)).recvTime(AT.plusSeconds(30))
                .string("attack_phase", "start").string("zone", "web").build());
        assertEquals("같은 대상에 공격 시작이 2번 있었다 — 멈췄다 다시 오는 공격일 수 있다",
                text(memory(ddos).compute(caution("ddos.attack_start"), scope(zone))));
    }

    @Test
    void capsRangeFormatsCountAndAddsDeviceScope() {
        AtomicReference<CountQuery> seen = new AtomicReference<>();
        AlertCautions fake = new AlertCautions((tenantId, query, timeout) -> {
            seen.set(query);
            assertEquals(AlertCautions.TIMEOUT, timeout);
            return 1234;
        }, TYPES);
        Instant to = AT.plus(Duration.ofDays(10));
        Json caution = fake.compute(caution("fw.mass_block_same_src"), new AlertCautions.Scope(0, "device", "7",
                List.of(new Firing.GroupValue("src_ip", "10.0.0.9")), AT, to));
        assertEquals("차단 알람인데 같은 출발지에서 허용된 로그 1,234건이 섞여 있다", text(caution));
        // 7일 상한: 끝에서 7일만 센다
        assertEquals(to.minus(AlertCautions.MAX_RANGE), seen.get().timeRange().from());
        assertTrue(caution.toJson().contains("{\"op\":\"eq\",\"field\":\"device_id\",\"value\":{\"type\":\"int64\",\"value\":7}}"),
                caution.toJson());
    }

    @Test
    void failuresLeaveEmpty() {
        AlertCautions failing = new AlertCautions((tenantId, query, timeout) -> {
            throw new QueryException(ProblemTypes.BAD_REQUEST, "시간 초과");
        }, TYPES);
        assertInstanceOf(JsonNull.class, failing.compute(caution("fw.mass_block_same_src"),
                scope(List.of(new Firing.GroupValue("src_ip", "10.0.0.9")))));

        AlertCautions counting = new AlertCautions((tenantId, query, timeout) -> 5, TYPES);
        // 모르는 묶음 키 필드 · 필드 타입으로 읽히지 않는 대상 값이면 세지 않는다
        assertInstanceOf(JsonNull.class, counting.compute(caution("fw.mass_block_same_src"),
                scope(List.of(new Firing.GroupValue("no_such_field", "x")))));
        assertInstanceOf(JsonNull.class, counting.compute(caution("fw.mass_block_same_src"),
                new AlertCautions.Scope(0, "device", "not-a-number", List.of(), AT, AT.plusSeconds(1))));
        assertTrue(AlertCautions.literal(dev.clipsplatform.data.query.ir.LiteralType.DOUBLE, "NaN").isEmpty());
    }
}
