package dev.clipsplatform.data.query.ir;

// 스키마·의미 규칙을 어긴 IR이 올바른 문제 유형으로 거절되는지 본다.
// 특히 테넌트를 질의에 끼워 넣는 길이 막혀 있는지(ADR-0002)를 증명한다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.Capabilities;
import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryLimits;
import dev.clipsplatform.data.query.QueryValidator;
import dev.clipsplatform.data.query.SampleRecords;
import dev.clipsplatform.data.query.fields.StaticFieldRegistry;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class IrReaderRejectionTest {

    private static final Capabilities CAPABILITIES =
            new InMemoryQueryEngine(SampleRecords.all()).capabilities();

    private final QueryValidator validator =
            new QueryValidator(StaticFieldRegistry.provisional(), QueryLimits.defaults());

    @Test
    @DisplayName("질의에 tenant_id를 넣으면 거절한다 (ADR-0002)")
    void tenantIdInQueryRejected() {
        IrException e = assertThrows(IrException.class, () -> read("""
                {
                  "version": "v0",
                  "tenant_id": 7,
                  "time_range": { "from": "2026-11-30T00:00:00Z", "to": "2026-12-01T00:00:00Z" }
                }"""));
        assertEquals(ProblemTypes.BAD_REQUEST, e.problemType());
        assertEquals("/ir/tenant_id", e.errors().get(0).pointer());
    }

    @Test
    @DisplayName("tenant_id를 조건 필드로 써도 거절한다")
    void tenantIdAsFilterFieldRejected() throws JsonParseException, IrException {
        SearchQuery query = read("""
                {
                  "version": "v0",
                  "time_range": { "from": "2026-11-30T00:00:00Z", "to": "2026-12-01T00:00:00Z" },
                  "filter": { "op": "eq", "field": "tenant_id", "value": { "type": "int64", "value": 7 } }
                }""");
        IrException e = assertThrows(IrException.class, () -> validator.validate(query, CAPABILITIES));
        assertEquals(ProblemTypes.UNKNOWN_FIELD, e.problemType());
    }

    @Test
    @DisplayName("시간 범위가 없으면 time-range-required로 거절한다")
    void timeRangeRequired() {
        IrException e = assertThrows(IrException.class, () -> read("""
                { "version": "v0" }"""));
        assertEquals(ProblemTypes.TIME_RANGE_REQUIRED, e.problemType());
        assertEquals("/ir/time_range", e.errors().get(0).pointer());
    }

    @Test
    @DisplayName("from >= to면 invalid-time-range로 거절한다")
    void invalidTimeRange() throws JsonParseException, IrException {
        SearchQuery query = read("""
                {
                  "version": "v0",
                  "time_range": { "from": "2026-12-01T00:00:00Z", "to": "2026-12-01T00:00:00Z" }
                }""");
        IrException e = assertThrows(IrException.class, () -> validator.validate(query, CAPABILITIES));
        assertEquals(ProblemTypes.INVALID_TIME_RANGE, e.problemType());
    }

    @Test
    @DisplayName("버전이 v0가 아니면 거절한다")
    void versionChecked() {
        IrException e = assertThrows(IrException.class, () -> read("""
                {
                  "version": "v1",
                  "time_range": { "from": "2026-11-30T00:00:00Z", "to": "2026-12-01T00:00:00Z" }
                }"""));
        assertEquals("/ir/version", e.errors().get(0).pointer());
    }

    @Test
    @DisplayName("in의 리터럴 타입이 섞이면 literal-type-mismatch로 거절한다")
    void mixedLiteralTypes() throws JsonParseException, IrException {
        SearchQuery query = read("""
                {
                  "version": "v0",
                  "time_range": { "from": "2026-11-30T00:00:00Z", "to": "2026-12-01T00:00:00Z" },
                  "filter": {
                    "op": "in",
                    "field": "dst_port",
                    "values": [
                      { "type": "int64", "value": 445 },
                      { "type": "string", "value": "445" }
                    ]
                  }
                }""");
        IrException e = assertThrows(IrException.class, () -> validator.validate(query, CAPABILITIES));
        assertEquals(ProblemTypes.LITERAL_TYPE_MISMATCH, e.problemType());
    }

    @Test
    @DisplayName("필드 타입과 맞지 않는 리터럴을 거절한다")
    void fieldTypeMismatch() throws JsonParseException, IrException {
        SearchQuery query = read("""
                {
                  "version": "v0",
                  "time_range": { "from": "2026-11-30T00:00:00Z", "to": "2026-12-01T00:00:00Z" },
                  "filter": { "op": "eq", "field": "dst_port", "value": { "type": "string", "value": "445" } }
                }""");
        IrException e = assertThrows(IrException.class, () -> validator.validate(query, CAPABILITIES));
        assertEquals(ProblemTypes.FIELD_TYPE_MISMATCH, e.problemType());
    }

    @Test
    @DisplayName("bool 필드에 순서 비교를 쓰면 거절한다")
    void orderedCompareOnBoolRejected() {
        // v0 임시 필드 목록에 bool 필드가 없으므로 타입 규칙 자체를 확인한다.
        assertTrue(!LiteralType.BOOL.ordered());
        assertTrue(CompareOp.LT.requiresOrdering());
    }

    @Test
    @DisplayName("부분 일치를 수 필드에 쓰면 거절한다")
    void matchOnNumberRejected() throws JsonParseException, IrException {
        SearchQuery query = read("""
                {
                  "version": "v0",
                  "time_range": { "from": "2026-11-30T00:00:00Z", "to": "2026-12-01T00:00:00Z" },
                  "filter": { "op": "contains", "field": "dst_port", "value": "44" }
                }""");
        IrException e = assertThrows(IrException.class, () -> validator.validate(query, CAPABILITIES));
        assertEquals(ProblemTypes.FIELD_TYPE_MISMATCH, e.problemType());
    }

    @Test
    @DisplayName("필터 트리가 깊으면 query-too-complex로 거절한다")
    void tooDeepRejected() throws JsonParseException, IrException {
        int depth = QueryLimits.DEFAULT_MAX_FILTER_DEPTH + 5;
        StringBuilder filter = new StringBuilder();
        for (int i = 0; i < depth; i++) {
            filter.append("{\"op\":\"not\",\"node\":");
        }
        filter.append("{\"op\":\"exists\",\"field\":\"user\"}");
        filter.append("}".repeat(depth));
        SearchQuery query = read("""
                {
                  "version": "v0",
                  "time_range": { "from": "2026-11-30T00:00:00Z", "to": "2026-12-01T00:00:00Z" },
                  "filter": %s
                }""".formatted(filter));
        IrException e = assertThrows(IrException.class, () -> validator.validate(query, CAPABILITIES));
        assertEquals(ProblemTypes.QUERY_TOO_COMPLEX, e.problemType());
    }

    @Test
    @DisplayName("필터 노드가 많으면 query-too-complex로 거절한다")
    void tooManyNodesRejected() throws JsonParseException, IrException {
        // 스키마의 nodes maxItems(256)를 어기지 않으면서 전체 노드 수만 넘긴다: or(200 × and(10)).
        StringBuilder children = new StringBuilder();
        String leaf = "{\"op\":\"exists\",\"field\":\"user\"}";
        String group = "{\"op\":\"and\",\"nodes\":[" + String.join(",", Collections.nCopies(10, leaf)) + "]}";
        for (int i = 0; i < 200; i++) {
            children.append(i == 0 ? "" : ",").append(group);
        }
        SearchQuery query = read("""
                {
                  "version": "v0",
                  "time_range": { "from": "2026-11-30T00:00:00Z", "to": "2026-12-01T00:00:00Z" },
                  "filter": { "op": "or", "nodes": [%s] }
                }""".formatted(children));
        IrException e = assertThrows(IrException.class, () -> validator.validate(query, CAPABILITIES));
        assertEquals(ProblemTypes.QUERY_TOO_COMPLEX, e.problemType());
    }

    @Test
    @DisplayName("지표 별칭이 차원 이름과 겹치면 거절한다 (spec/ir/README.md §5)")
    void aliasClashRejected() throws JsonParseException, IrException {
        AggregationQuery query = IrReader.readAggregationQuery(Json.parse("""
                {
                  "version": "v0",
                  "time_range": { "from": "2026-11-30T00:00:00Z", "to": "2026-12-01T00:00:00Z" },
                  "aggregation": {
                    "kind": "group_by",
                    "fields": ["action"],
                    "metrics": [{ "op": "count", "alias": "action" }],
                    "limit": 10
                  }
                }"""), "/ir");
        IrException e = assertThrows(IrException.class,
                () -> validator.validate(query, CAPABILITIES, QueryLimits.DEFAULT_MAX_ROWS));
        assertEquals(ProblemTypes.BAD_REQUEST, e.problemType());
    }

    @Test
    @DisplayName("집계 정렬 키가 차원도 지표도 아니면 unknown-sort-key로 거절한다")
    void unknownSortKeyRejected() throws JsonParseException, IrException {
        AggregationQuery query = IrReader.readAggregationQuery(Json.parse("""
                {
                  "version": "v0",
                  "time_range": { "from": "2026-11-30T00:00:00Z", "to": "2026-12-01T00:00:00Z" },
                  "aggregation": {
                    "kind": "group_by",
                    "fields": ["action"],
                    "metrics": [{ "op": "count", "alias": "events" }],
                    "sort": [{ "key": "nope", "order": "desc" }],
                    "limit": 10
                  }
                }"""), "/ir");
        IrException e = assertThrows(IrException.class,
                () -> validator.validate(query, CAPABILITIES, QueryLimits.DEFAULT_MAX_ROWS));
        assertEquals(ProblemTypes.UNKNOWN_SORT_KEY, e.problemType());
    }

    @Test
    @DisplayName("집계 결과 행 수가 상한을 넘으면 limit-exceeded로 거절한다")
    void aggregationRowBudgetRejected() throws JsonParseException, IrException {
        AggregationQuery query = IrReader.readAggregationQuery(Json.parse("""
                {
                  "version": "v0",
                  "time_range": { "from": "2026-11-30T00:00:00Z", "to": "2026-12-01T00:00:00Z" },
                  "aggregation": {
                    "kind": "group_by",
                    "fields": ["src_ip"],
                    "metrics": [{ "op": "count" }],
                    "limit": 100000
                  }
                }"""), "/ir");
        IrException e = assertThrows(IrException.class, () -> validator.validate(query, CAPABILITIES, 1000L));
        assertEquals(ProblemTypes.LIMIT_EXCEEDED, e.problemType());
    }

    @Test
    @DisplayName("count에 field를 주면 거절한다")
    void countWithFieldRejected() {
        IrException e = assertThrows(IrException.class, () -> IrReader.readAggregationQuery(Json.parse("""
                {
                  "version": "v0",
                  "time_range": { "from": "2026-11-30T00:00:00Z", "to": "2026-12-01T00:00:00Z" },
                  "aggregation": {
                    "kind": "top_n",
                    "field": "src_ip",
                    "metric": { "op": "count", "field": "bytes" },
                    "limit": 10
                  }
                }"""), "/ir"));
        assertTrue(e.getMessage().contains("field"), e.getMessage());
    }

    @Test
    @DisplayName("IP 표기가 아닌 ip 리터럴을 거절한다")
    void badIpRejected() {
        IrException e = assertThrows(IrException.class, () -> read("""
                {
                  "version": "v0",
                  "time_range": { "from": "2026-11-30T00:00:00Z", "to": "2026-12-01T00:00:00Z" },
                  "filter": { "op": "eq", "field": "src_ip", "value": { "type": "ip", "value": "999.1.1.1" } }
                }"""));
        assertTrue(e.getMessage().contains("IP"), e.getMessage());
    }

    @Test
    @DisplayName("오프셋 없는 시각을 거절한다 (RFC 3339)")
    void naiveTimestampRejected() {
        assertThrows(IrException.class, () -> read("""
                {
                  "version": "v0",
                  "time_range": { "from": "2026-11-30T00:00:00", "to": "2026-12-01T00:00:00Z" }
                }"""));
    }

    @Test
    @DisplayName("모르는 필터 op를 거절한다")
    void unknownFilterOpRejected() {
        IrException e = assertThrows(IrException.class, () -> read("""
                {
                  "version": "v0",
                  "time_range": { "from": "2026-11-30T00:00:00Z", "to": "2026-12-01T00:00:00Z" },
                  "filter": { "op": "regex", "field": "url", "value": "x" }
                }"""));
        assertEquals("/ir/filter/op", e.errors().get(0).pointer());
    }

    private static SearchQuery read(String json) throws JsonParseException, IrException {
        return IrReader.readSearchQuery(Json.parse(json), "/ir");
    }
}
