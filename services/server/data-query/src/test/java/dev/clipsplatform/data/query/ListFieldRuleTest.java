package dev.clipsplatform.data.query;

// spec/ir/README.md §4 4.15 (S11-IA, H16): 목록 필드(string[]·int64[])는 필터와 검색 fields에만. 차원·검색 정렬 키·지표 필드는
// field-type-mismatch. 원천(records·attacks)·엔진과 무관하게 QueryValidator 한 곳이 거절한다 — 그래서 기준 구현의 capability로
// 본다(기준 구현은 목록 차원을 실행할 수 있었지만 이제 실행 전에 막힌다). 목록 필드 이름은 레지스트리·sources.json에서 고른다.

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.fields.FieldDefinition;
import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.query.ir.IrException;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import dev.clipsplatform.data.query.source.AttackSource;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

class ListFieldRuleTest {

    private static final String RANGE = "\"time_range\":{\"from\":\"2026-12-08T00:00:00Z\",\"to\":\"2026-12-09T00:00:00Z\"}";
    private static final String COUNT = "\"metrics\":[{\"op\":\"count\"}]";
    private static final String MISMATCH = ProblemTypes.FIELD_TYPE_MISMATCH;

    private final FieldRegistry fields = SchemaFieldRegistry.load();
    private final QueryValidator validator = new QueryValidator(fields, QueryLimits.defaults());
    private final Capabilities capabilities = new InMemoryQueryEngine(List.of()).capabilities();

    /** 레코드 레지스트리의 목록 필드 하나(스키마 field-index — 이름을 테스트에 적지 않는다). */
    private String recordListField() {
        return fields.all().stream().filter(FieldDefinition::list).filter(FieldDefinition::aggregatable)
                .map(FieldDefinition::name).findFirst()
                .orElseThrow(() -> new AssertionError("레지스트리에 목록 필드가 있어야 한다"));
    }

    @Test
    @DisplayName("records: 목록 필드를 group_by·top_n·time_series 차원, 검색 정렬, distinct_count·지표 필드로 쓰면 field-type-mismatch")
    void recordListFieldRejected() {
        String list = recordListField();
        assertRejected(() -> aggregation("", "{\"kind\":\"group_by\",\"fields\":[\"" + list + "\"]," + COUNT
                + ",\"limit\":10}"),
                "/aggregation/fields/0");
        assertRejected(() -> aggregation("", "{\"kind\":\"top_n\",\"field\":\"" + list + "\",\"limit\":10}"),
                "/aggregation/field");
        assertRejected(() -> aggregation("", "{\"kind\":\"time_series\",\"interval\":\"1h\",\"group_by\":[\"" + list
                + "\"],\"metrics\":[{\"op\":\"count\"}],\"limit\":5}"), "/aggregation/group_by/0");
        assertRejected(() -> aggregation("", "{\"kind\":\"distinct_count\",\"field\":\"" + list + "\"}"),
                "/aggregation/field");
        assertRejected(() -> aggregation("", "{\"kind\":\"group_by\",\"fields\":[\"action\"],\"metrics\":[{\"op\":"
                + "\"distinct_count\",\"field\":\"" + list + "\"}],\"limit\":10}"), "/aggregation/metrics/field");
        assertRejected(() -> search("", "\"sort\":[{\"field\":\"" + list + "\",\"order\":\"asc\"}],"), "/sort/0");
    }

    @Test
    @DisplayName("records: 목록 필드는 필터(원소 비교)와 검색 fields(투영)에 쓴다")
    void recordListFieldAllowedInFilterAndProjection() {
        String list = recordListField();
        String filter = "\"filter\":{\"op\":\"exists\",\"field\":\"" + list + "\"},";
        assertDoesNotThrow(() -> aggregation(filter, "{\"kind\":\"count\"}"));
        assertDoesNotThrow(() -> search(filter, "\"fields\":[\"event_time\",\"" + list + "\"],"));
    }

    @Test
    @DisplayName("attacks: sources.json filter_only 칸(attack_phases)도 같은 규칙 — 차원·지표 거절, 필터(eq 원소)·검색 fields는 된다")
    void attackListFieldSameRule() {
        String phases = AttackSource.PHASES;
        assertTrue(AttackSource.REGISTRY.find(phases).orElseThrow().list());
        String source = "\"source\":\"attacks\",";
        assertRejected(() -> aggregation(source, "{\"kind\":\"group_by\",\"fields\":[\"" + phases + "\"]," + COUNT
                + ",\"limit\":10}"),
                "/aggregation/fields/0");
        assertRejected(() -> aggregation(source, "{\"kind\":\"top_n\",\"field\":\"" + phases + "\",\"limit\":4}"),
                "/aggregation/field");
        assertRejected(() -> aggregation(source, "{\"kind\":\"distinct_count\",\"field\":\"" + phases + "\"}"),
                "/aggregation/field");
        assertRejected(() -> search(source, "\"sort\":[{\"field\":\"" + phases + "\",\"order\":\"asc\"}],"),
                "/sort/0");
        String filter = source + "\"filter\":{\"op\":\"eq\",\"field\":\"" + phases
                + "\",\"value\":{\"type\":\"string\",\"value\":\"end\"}},";
        assertDoesNotThrow(() -> aggregation(filter, "{\"kind\":\"count\"}"));
        assertDoesNotThrow(() -> search(filter, "\"fields\":[\"attack_id\",\"" + phases + "\"],"));
    }

    @Test
    @DisplayName("엔진이 목록 칸을 unsupportedFieldUses에 이미 적었으면(S3 — ClickHouse·Lucene) 그 신고가 먼저: unsupported-capability")
    void declaredEngineConstraintComesFirst() {
        String list = recordListField();
        Capabilities declared = new Capabilities(capabilities.filterOps(), capabilities.aggregationKinds(),
                capabilities.metricOps(), capabilities.intervals(), capabilities.maxGroupByFields(),
                capabilities.maxSortKeys(), capabilities.exactDistinctCount(), capabilities.caseSensitiveMatch(),
                capabilities.reportsScannedRows(), capabilities.hasRollups(), capabilities.storesRaw(),
                capabilities.cursorPaging(), java.util.Map.of(list, java.util.Set.of(FieldUse.SORT.irName())),
                capabilities.sources());
        JsonObject json = (JsonObject) parse("{\"version\":\"v0\",\"sort\":[{\"field\":\"" + list
                + "\",\"order\":\"asc\"}],\"limit\":10," + RANGE + "}");
        IrException error = assertThrows(IrException.class,
                () -> validator.validate(IrReader.readSearchQuery(json, ""), declared));
        assertEquals(ProblemTypes.UNSUPPORTED_CAPABILITY, error.problemType());
    }

    private void aggregation(String prefix, String aggregation) throws IrException {
        JsonObject json = (JsonObject) parse("{\"version\":\"v0\"," + prefix + RANGE + ",\"aggregation\":"
                + aggregation + "}");
        validator.validate(IrReader.readAggregationQuery(json, ""), capabilities, 100_000);
    }

    private void search(String prefix, String rest) throws IrException {
        JsonObject json = (JsonObject) parse("{\"version\":\"v0\"," + prefix + rest + "\"limit\":10," + RANGE + "}");
        validator.validate(IrReader.readSearchQuery(json, ""), capabilities);
    }

    private static Json parse(String text) {
        try {
            return Json.parse(text);
        } catch (Exception e) {
            throw new AssertionError(text, e);
        }
    }

    private static void assertRejected(Executable query, String pointer) {
        IrException error = assertThrows(IrException.class, query);
        assertEquals(MISMATCH, error.problemType(), error.getMessage());
        assertEquals(pointer, error.errors().get(0).pointer(), error.getMessage());
    }
}
