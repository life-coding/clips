package dev.clipsplatform.data.alerting;

// 알람 근거 구간 조건(AlertEvidence)이 실제 질의 경로를 지나는지 (작업 H34). 화면은 상세의 evidence.filter를 그대로 logs/search·stats에
// 넣는다 — 묶음 키 값이 필드 타입과 다른 리터럴이면 질의 검증이 거절해 근거 로그가 빈다(S30 #340 보고, #342). 메모리 엔진이라 네트워크가 없다.
// 고치기 전 코드에서 앞의 두 시험은 "src_ip은(는) ip 필드다. string 리터럴을 쓸 수 없다"(IrException)로 실패했다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.ExecutionOptions;
import dev.clipsplatform.data.query.QueryCaller;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.QueryExecutor;
import dev.clipsplatform.data.query.ir.IrException;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.memory.MemoryRecord;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;

class EvidenceFilterTest {

    private static final Instant NOW = Instant.parse("2026-12-22T03:00:00Z");

    /** 10.0.0.1·장비 7 차단 3건(발동한 키), 같은 출발지의 장비 8 차단 1건, 다른 출발지 1건. */
    private static List<MemoryRecord> records() {
        List<MemoryRecord> records = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            records.add(PeriodicFixture.deny("10.0.0.1", 7, NOW.minusSeconds(30 + i)));
        }
        records.add(PeriodicFixture.deny("10.0.0.2", 7, NOW.minusSeconds(30)));
        records.add(PeriodicFixture.deny("10.0.0.1", 8, NOW.minusSeconds(30)));
        return records;
    }

    private static Firing firing(String scopeId, List<Firing.GroupValue> groups) {
        return new Firing("f-1", Firing.Kind.FIRE, "user.h34", 1, 0, OptionalLong.empty(), scopeId, groups, 3,
                NOW.minusSeconds(60), NOW, NOW, false, Optional.empty(), Optional.empty());
    }

    private static JsonObject evidence(RuleDefinition rule, Firing firing) {
        return FiringIntake.evidenceFilter(PeriodicFixture.CONDITIONS, DeviceTypeCodes.unresolved(), rule, firing)
                .orElseThrow();
    }

    private static RuleDefinition rule(List<String> groupBy, String scope) {
        return PeriodicFixture.thresholdRule("user.h34", 1, "20m", 3, groupBy, scope, "10m");
    }

    /** 화면이 근거 로그를 읽는 질의(AlertPanel: evidence.filter + 근거 구간, recv_time)로 센다. */
    private static long countEvidence(QueryExecutor executor, JsonObject filter) throws QueryException {
        JsonObject query = JsonObject.builder().put("version", "v0")
                .put("time_range", JsonObject.builder().put("field", "recv_time")
                        .put("from", NOW.minusSeconds(120).toString()).put("to", NOW.plusSeconds(1).toString()).build())
                .put("filter", filter).build();
        return executor.count(IrReader.readSearchQuery(query, "").toCountQuery(),
                new QueryCaller(0, Set.of(), "test"), new ExecutionOptions(Optional.empty(),
                        Optional.of(Duration.ofSeconds(2)))).outcome().count();
    }

    @Test
    void ipGroupKeyEvidenceReturnsTheLogsThatFired() throws Exception {
        JsonObject filter = evidence(rule(List.of("src_ip"), "tenant"),
                firing("0", List.of(new Firing.GroupValue("src_ip", "10.0.0.1"))));

        assertEquals(4, countEvidence(PeriodicFixture.executor(records()), filter));
    }

    @Test
    void integerGroupKeyEvidenceReturnsTheLogsThatFired() throws Exception {
        JsonObject filter = evidence(rule(List.of("src_ip", "device_id"), "tenant"), firing("0",
                List.of(new Firing.GroupValue("src_ip", "10.0.0.1"), new Firing.GroupValue("device_id", "7"))));

        assertEquals(3, countEvidence(PeriodicFixture.executor(records()), filter));
    }

    @Test
    void deviceScopeNarrowsEvidenceToTheAlertedDevice() throws Exception {
        // 대상 장비(device_id)도 근거에 든다 — 같은 출발지라도 다른 장비(8)의 로그는 이 알람의 근거가 아니다.
        JsonObject filter = evidence(rule(List.of("src_ip"), "device"),
                firing("7", List.of(new Firing.GroupValue("src_ip", "10.0.0.1"))));

        assertEquals(3, countEvidence(PeriodicFixture.executor(records()), filter));
    }

    @Test
    void appliesToBecomesDeviceTypeConditionOnlyWhenEveryNameResolves() {
        RuleDefinition firewall = PeriodicFixture.thresholdRule("user.h34", 1, "20m", 3, List.of(), "tenant", "10m",
                JsonArray.of(List.of(Json.of("FW"))));
        DeviceTypeCodes known = name -> "FW".equals(name) ? OptionalLong.of(3) : OptionalLong.empty();

        JsonObject withType = FiringIntake.evidenceFilter(PeriodicFixture.CONDITIONS, known, firewall,
                firing("0", List.of())).orElseThrow();
        assertTrue(withType.toJson().contains("{\"op\":\"in\",\"field\":\"device_type\",\"values\":[{\"type\":\"int64\","
                + "\"value\":3}]}"), withType.toJson());
        // 풀리지 않는 이름이면 장비 유형으로 좁히지 않는다(그 룰의 발동도 장비 유형으로 걸러지지 않았다).
        assertSame(firewall.filter().orElseThrow(), FiringIntake.evidenceFilter(PeriodicFixture.CONDITIONS,
                DeviceTypeCodes.unresolved(), firewall, firing("0", List.of())).orElseThrow());
    }

    @Test
    void storedPreH34FilterIsRepairedOnRead() throws Exception {
        // H34 전 저장 모양: 묶음 키 값이 늘 string 리터럴이다.
        JsonObject stored = Rules.jsonObject("{\"op\":\"and\",\"nodes\":[" + PeriodicFixture.DENY.toJson()
                + ",{\"op\":\"eq\",\"field\":\"src_ip\",\"value\":{\"type\":\"string\",\"value\":\"10.0.0.1\"}}"
                + ",{\"op\":\"eq\",\"field\":\"device_id\",\"value\":{\"type\":\"string\",\"value\":\"7\"}}]}");
        QueryExecutor executor = PeriodicFixture.executor(records());
        assertThrows(IrException.class, () -> countEvidence(executor, stored), "옛 필터는 질의 검증이 거절한다(재현)");

        JsonObject repaired = PeriodicFixture.CONDITIONS.repair(stored);
        assertEquals(3, countEvidence(executor, repaired));
        // 이미 맞는 필터는 건드리지 않는다.
        assertSame(repaired, PeriodicFixture.CONDITIONS.repair(repaired));
        assertSame(PeriodicFixture.DENY, PeriodicFixture.CONDITIONS.repair(PeriodicFixture.DENY));
    }
}
