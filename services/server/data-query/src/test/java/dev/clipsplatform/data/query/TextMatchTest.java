package dev.clipsplatform.data.query;

// S15(H21): IR 읽기·쓰기(ends_with·wildcard·regex), 검사(4.5·4.18·4.19, 검사 순서 IR 규칙 → 엔진 능력), 기준 구현의 뜻(§3.7).

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.IrException;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.ir.IrWriter;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import dev.clipsplatform.data.query.memory.MemoryRecord;
import dev.clipsplatform.data.query.memory.MemoryValue;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class TextMatchTest {

    private static final String RANGE = "\"time_range\":{\"from\":\"2026-12-08T00:00:00Z\",\"to\":\"2026-12-09T00:00:00Z\"}";

    private final InMemoryQueryEngine engine = new InMemoryQueryEngine(List.of(
            rec("EXPLOIT SMB RCE", List.of("T1190")),
            rec("ET SCAN Possible SSH Scan", List.of("T1046", "T1595")),
            rec("ET POLICY curl", null),
            rec("Trojan/Win32.SmartFortress2012", null),
            rec("exploit smb rce", null),
            rec("a가c", null),
            rec("멀티\n줄", null),
            rec(null, List.of("T1059"))));
    private final QueryValidator validator = new QueryValidator(SchemaFieldRegistry.load(), QueryLimits.defaults());
    private final ExecutionContext ctx = new ExecutionContext(0, Set.of(), 1000, 0, 0, Duration.ofSeconds(5), "t");

    @Test
    @DisplayName("읽기·쓰기: ends_with·wildcard·regex(case_sensitive)가 왕복한다")
    void roundTrip() throws Exception {
        for (String filter : List.of(
                "{\"op\":\"ends_with\",\"field\":\"signature\",\"value\":\"RCE\"}",
                "{\"op\":\"wildcard\",\"field\":\"signature\",\"pattern\":\"EXPLOIT*SMB*\"}",
                "{\"op\":\"regex\",\"field\":\"signature\",\"pattern\":\"ET (SCAN|POLICY) .*\",\"case_sensitive\":true}")) {
            AggregationQuery query = query(filter);
            assertEquals(query, IrReader.readAggregationQuery(Json.parse(IrWriter.write(query).toJson()), "/ir"));
        }
    }

    @Test
    @DisplayName("모양 거절(400): 무늬 길이 0·257 코드 포인트, value를 무늬 노드에, 모르는 속성")
    void shapeRejected() {
        for (String filter : List.of(
                "{\"op\":\"regex\",\"field\":\"signature\",\"pattern\":\"\"}",
                "{\"op\":\"regex\",\"field\":\"signature\",\"pattern\":\"" + "가".repeat(257) + "\"}",
                "{\"op\":\"wildcard\",\"field\":\"signature\",\"value\":\"x\"}",
                "{\"op\":\"regex\",\"field\":\"signature\",\"pattern\":\"a\",\"flags\":\"i\"}")) {
            IrException e = assertThrows(IrException.class, () -> query(filter));
            assertEquals(ProblemTypes.BAD_REQUEST, e.problemType(), filter);
        }
    }

    @Test
    @DisplayName("4.18·4.19·4.5: 문법 오류 invalid-pattern(위치), 상한 query-too-complex, 무늬 노드 9개, IP 필드면 field-type-mismatch")
    void irRules() {
        IrException syntax = assertProblem(ProblemTypes.INVALID_PATTERN,
                "{\"op\":\"regex\",\"field\":\"signature\",\"pattern\":\"ab\\\\d\"}", full());
        assertEquals("/filter/pattern", syntax.errors().get(0).pointer());
        assertEquals(true, syntax.getMessage().contains("위치 2") || syntax.errors().get(0).reason().contains("위치 2"));
        assertProblem(ProblemTypes.QUERY_TOO_COMPLEX, "{\"op\":\"regex\",\"field\":\"signature\",\"pattern\":\"a{101}\"}", full());
        String nine = String.join(",", java.util.Collections.nCopies(9,
                "{\"op\":\"wildcard\",\"field\":\"signature\",\"pattern\":\"a*\"}"));
        assertProblem(ProblemTypes.QUERY_TOO_COMPLEX, "{\"op\":\"or\",\"nodes\":[" + nine + "]}", full());
        assertProblem(ProblemTypes.FIELD_TYPE_MISMATCH, "{\"op\":\"regex\",\"field\":\"src_ip\",\"pattern\":\"10\\\\..*\"}", full());
        assertProblem(ProblemTypes.FIELD_TYPE_MISMATCH, "{\"op\":\"ends_with\",\"field\":\"bytes\",\"value\":\"0\"}", full());
    }

    @Test
    @DisplayName("검사 순서(§4 ②→③): 무늬를 모르는 엔진이라도 문법 오류면 invalid-pattern, 맞는 무늬면 422 능력")
    void irRulesComeBeforeCapabilities() {
        Set<String> ops = new HashSet<>(full().filterOps());
        ops.removeAll(Set.of("ends_with", "wildcard", "regex"));
        Capabilities old = withFilterOps(full(), ops);
        assertProblem(ProblemTypes.INVALID_PATTERN, "{\"op\":\"regex\",\"field\":\"signature\",\"pattern\":\"^a\"}", old);
        assertProblem(ProblemTypes.UNSUPPORTED_CAPABILITY, "{\"op\":\"regex\",\"field\":\"signature\",\"pattern\":\"a.*\"}", old);
        assertProblem(ProblemTypes.UNSUPPORTED_CAPABILITY, "{\"op\":\"ends_with\",\"field\":\"signature\",\"value\":\"a\"}", old);
    }

    @Test
    @DisplayName("§3.7 기준 구현: 끝 일치(대소문자 3.6), 값 전체 무늬, ASCII 접기, 코드 포인트·줄바꿈, 목록 원소, 값 없음은 거짓")
    void semantics() throws Exception {
        assertEquals(2, count("{\"op\":\"ends_with\",\"field\":\"signature\",\"value\":\"RCE\"}"));
        assertEquals(1, count("{\"op\":\"ends_with\",\"field\":\"signature\",\"value\":\"RCE\",\"case_sensitive\":true}"));
        assertEquals(2, count("{\"op\":\"wildcard\",\"field\":\"signature\",\"pattern\":\"EXPLOIT*SMB*\"}"));
        assertEquals(1, count("{\"op\":\"wildcard\",\"field\":\"signature\",\"pattern\":\"EXPLOIT*SMB*\",\"case_sensitive\":true}"));
        assertEquals(0, count("{\"op\":\"wildcard\",\"field\":\"signature\",\"pattern\":\"SMB*\"}"));
        assertEquals(1, count("{\"op\":\"wildcard\",\"field\":\"signature\",\"pattern\":\"a?c\"}"));
        assertEquals(1, count("{\"op\":\"wildcard\",\"field\":\"signature\",\"pattern\":\"멀티?줄\"}"));
        assertEquals(2, count("{\"op\":\"regex\",\"field\":\"signature\",\"pattern\":\"ET (SCAN|POLICY) .*\",\"case_sensitive\":true}"));
        assertEquals(1, count("{\"op\":\"regex\",\"field\":\"signature\",\"pattern\":\"(Trojan|Win32)/[A-Za-z0-9_.\\\\-]+\"}"));
        assertEquals(1, count("{\"op\":\"regex\",\"field\":\"signature\",\"pattern\":\"멀티.줄\"}"));
        // 목록 필드는 원소 하나라도(3.42). 값이 없는 레코드는 not으로만 잡힌다(3.1).
        // T1190·T1046(ET SCAN 레코드)·T1059 — T1595만 있는 원소는 다른 원소가 맞아 레코드로는 맞는다.
        assertEquals(3, count("{\"op\":\"regex\",\"field\":\"mitre_attack\",\"pattern\":\"t1[01].*\"}"));
        assertEquals(1, count("{\"op\":\"regex\",\"field\":\"mitre_attack\",\"pattern\":\"T15.*\",\"case_sensitive\":true}"));
        assertEquals(1, count("{\"op\":\"not\",\"node\":{\"op\":\"exists\",\"field\":\"signature\"}}"));
        assertEquals(1, count("{\"op\":\"not\",\"node\":{\"op\":\"regex\",\"field\":\"signature\",\"pattern\":\".*\"}}"));
    }

    // ------------------------------------------------------------------ 도우미

    private long count(String filter) throws Exception {
        AggregationQuery query = query(filter);
        validator.validate(query, full(), 1000);
        return ((Number) engine.aggregate(query, ctx).rows().get(0).get(0)).longValue();
    }

    private IrException assertProblem(String expected, String filter, Capabilities capabilities) {
        IrException e = assertThrows(IrException.class, () -> validator.validate(query(filter), capabilities, 1000));
        assertEquals(expected, e.problemType(), filter);
        return e;
    }

    private Capabilities full() {
        return engine.capabilities();
    }

    private static Capabilities withFilterOps(Capabilities base, Set<String> filterOps) {
        return new Capabilities(filterOps, base.aggregationKinds(), base.metricOps(), base.intervals(),
                base.maxGroupByFields(), base.maxSortKeys(), base.exactDistinctCount(), base.caseSensitiveMatch(),
                base.reportsScannedRows(), base.hasRollups(), base.storesRaw(), base.cursorPaging(), Map.of(),
                base.sources());
    }

    private static AggregationQuery query(String filter) throws IrException {
        try {
            return IrReader.readAggregationQuery(Json.parse("{\"version\":\"v0\"," + RANGE + ",\"filter\":" + filter
                    + ",\"aggregation\":{\"kind\":\"count\"}}"), "/ir");
        } catch (JsonParseException e) {
            throw new IllegalArgumentException(filter, e);
        }
    }

    private static MemoryRecord rec(String signature, List<String> techniques) {
        MemoryRecord.Builder b = MemoryRecord.builder(0, 1, Instant.parse("2026-12-08T01:00:00Z"))
                .string("category", "threat").ip("src_ip", "10.0.0.1");
        if (signature != null) {
            b.string("signature", signature);
        }
        if (techniques != null) {
            b.put("mitre_attack", MemoryValue.ofStringList(techniques));
        }
        return b.build();
    }
}
