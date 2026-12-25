package dev.clipsplatform.data.alerting;

// 주기 룰·미리보기·장비 학습 테스트의 재료(작업 H33): 메모리 질의 엔진으로 돈 질의 경로와 룰 적용 값.
// 실제 QueryExecutor를 거치므로 API와 같은 IR 검증·테넌트 주입을 지난다. 네트워크는 쓰지 않는다(AGENTS.md §6).

import dev.clipsplatform.data.query.ExecutionOptions;
import dev.clipsplatform.data.query.QueryCaller;
import dev.clipsplatform.data.query.QueryEngineRegistry;
import dev.clipsplatform.data.query.QueryExecutor;
import dev.clipsplatform.data.query.QueryLimits;
import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import dev.clipsplatform.data.query.memory.MemoryRecord;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

final class PeriodicFixture {

    /** "차단" 로그 필터(IR). */
    static final JsonObject DENY = JsonObject.builder().put("op", "eq").put("field", "action")
            .put("value", JsonObject.builder().put("type", "string").put("value", "deny").build()).build();

    /** 스키마 필드 타입으로 조건을 만든다(Alerting 생성자와 같은 원천). */
    static final TypedConditions CONDITIONS = new TypedConditions(field -> SchemaFieldRegistry.load().find(field)
            .map(definition -> definition.type().literalType()));

    private PeriodicFixture() {
    }

    /** 메모리 엔진 하나를 등록한 질의 경로. */
    static QueryExecutor executor(List<MemoryRecord> records) {
        return new QueryExecutor(new QueryEngineRegistry(List.of(new InMemoryQueryEngine("memory", records))),
                SchemaFieldRegistry.load(), QueryLimits.defaults());
    }

    /** 평가기·미리보기가 쓰는 모양으로(테넌트 주입은 Alerting.attachJobs와 같다). */
    static PeriodicEvaluator.Queries queries(QueryExecutor executor) {
        return (tenantId, query, timeout) -> executor.aggregate(query,
                new QueryCaller((int) tenantId, Set.of(), "test"),
                new ExecutionOptions(Optional.empty(), Optional.of(timeout))).outcome();
    }

    /** 차단 로그 하나(수신 시각 기준). */
    static MemoryRecord deny(String srcIp, long deviceId, Instant receivedAt) {
        return MemoryRecord.builder(0, 1, receivedAt).recvTime(receivedAt).string("action", "deny")
                .ip("src_ip", srcIp).int64("device_id", deviceId).build();
    }

    /** 시험 장비 유형 코드. 콘텐츠 코드표(schema/dictionaries/device-type.json)와 같은 값이지만 시험은 이 함수만 본다. */
    static final long NGFW = 1;
    static final long IPS = 5;

    /** 시험 장비 유형 표: NGFW·IPS만 안다(조립의 DeviceTypes.codeOf 대신). */
    static final DeviceTypeCodes CODES = name -> switch (name) {
        case "NGFW" -> java.util.OptionalLong.of(NGFW);
        case "IPS" -> java.util.OptionalLong.of(IPS);
        default -> java.util.OptionalLong.empty();
    };

    /** 장비 유형을 붙인 차단 로그 하나. */
    static MemoryRecord deny(String srcIp, long deviceId, long deviceType, Instant receivedAt) {
        return MemoryRecord.builder(0, 1, receivedAt).recvTime(receivedAt).string("action", "deny")
                .ip("src_ip", srcIp).int64("device_id", deviceId)
                .put("device_type", dev.clipsplatform.data.query.memory.MemoryValue.ofInt32((int) deviceType)).build();
    }

    /** 건수 임계 주기 룰(사용자 룰 적용 값). */
    static RuleDefinition thresholdRule(String id, int version, String window, long countGte, List<String> groupBy,
            String scope, String suppress) {
        return thresholdRule(id, version, window, countGte, groupBy, scope, suppress, Json.of("*"));
    }

    /** 장비 유형({@code applies_to})을 정한 건수 임계 주기 룰. */
    static RuleDefinition thresholdRule(String id, int version, String window, long countGte, List<String> groupBy,
            String scope, String suppress, Json appliesTo) {
        return new RuleDefinition(id, false, Wire.RuleKind.PERIODIC, List.of("window_too_long"), version, "대량 차단",
                Optional.empty(), Optional.empty(), appliesTo, scope, Optional.of(DENY),
                Optional.of(new RuleDefinition.Threshold(window, countGte)), groupBy, Optional.empty(),
                Optional.empty(), Optional.empty(), Optional.of("10s"), Optional.empty(), Optional.empty(), suppress,
                Wire.Severity.HIGH, false, List.of(), true, Optional.empty(), Optional.empty(),
                RuleDefinition.AuditStamp.NONE);
    }
}
