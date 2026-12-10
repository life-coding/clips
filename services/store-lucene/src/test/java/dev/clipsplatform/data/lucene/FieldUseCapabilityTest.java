package dev.clipsplatform.data.lucene;

// S3 §5.6: 이 엔진이 정렬·차원·지표로 못 쓰는 필드(다중 타입 칸·목록 칸)를 unsupportedFieldUses로 미리 알리고,
// 위 계층(QueryValidator)이 그것으로 실행 전에 거절한다. 원격 engine 응답으로도 같은 값이 어댑터에 간다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.Capabilities;
import dev.clipsplatform.data.query.FieldUse;
import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.QueryLimits;
import dev.clipsplatform.data.query.QueryValidator;
import dev.clipsplatform.data.query.engine.remote.RemoteEngineConfig;
import dev.clipsplatform.data.query.engine.remote.RemoteQueryEngine;
import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FieldUseCapabilityTest {

    private static final String RANGE =
            "\"time_range\":{\"from\":\"2026-11-01T00:00:00Z\",\"to\":\"2026-12-01T00:00:00Z\"}";

    @TempDir
    Path dir;

    /** field-index.json에서 타입이 둘 이상인 이름. 목록을 여기 적지 않고 생성물에서 센다. */
    private static Set<String> expectedFromFieldIndex() throws Exception {
        return fromFieldIndex(false);
    }

    /** field-index.json에서 목록 타입({@code []})인 이름. */
    private static Set<String> listFieldsFromFieldIndex() throws Exception {
        return fromFieldIndex(true);
    }

    private static Set<String> fromFieldIndex(boolean lists) throws Exception {
        Path index = Path.of(System.getProperty("clips.schemaFile")).resolveSibling("model/field-index.json");
        JsonObject root = (JsonObject) Json.parse(Files.readString(index, StandardCharsets.UTF_8));
        Set<String> out = new HashSet<>();
        for (Json item : ((JsonArray) root.find("names").orElseThrow()).items()) {
            JsonObject name = (JsonObject) item;
            JsonArray types = (JsonArray) name.find("types").orElseThrow();
            String first = ((JsonString) types.get(0)).value();
            if (lists ? first.endsWith("[]") && types.size() == 1 : types.size() > 1) {
                out.add(((JsonString) name.find("name").orElseThrow()).value());
            }
        }
        return out;
    }

    @Test
    @DisplayName("스키마의 다중 타입 칸 전부를 정렬·차원·지표 불가로 신고한다 — 목록 칸은 IR 4.15라 신고하지 않는다 (S13)")
    void reportsSchemaFields() throws Exception {
        try (LuceneFixture fixture = new LuceneFixture(dir, FieldCatalog.fromSchema())) {
            Capabilities caps = fixture.engine.capabilities();
            Set<String> expected = expectedFromFieldIndex();
            assertFalse(expected.isEmpty());
            assertEquals(expected, caps.unsupportedFieldUses().keySet());
            for (String field : expected) {
                for (FieldUse use : FieldUse.values()) {
                    assertFalse(caps.supportsFieldUse(field, use), field + " " + use);
                }
            }
            Set<String> lists = listFieldsFromFieldIndex();
            assertFalse(lists.isEmpty());
            for (String field : lists) {
                assertFalse(caps.unsupportedFieldUses().containsKey(field), field + "는 IR 규칙(4.15)이 거절한다");
            }
            assertTrue(caps.supportsFieldUse("src_ip", FieldUse.DIMENSION));
            assertTrue(caps.supportsFieldUse("event_time", FieldUse.SORT));
        }
    }

    @Test
    @DisplayName("실행 전 거절: 다중 타입 칸은 422 unsupported-capability(엔진 능력), 목록 칸은 422 field-type-mismatch(IR 4.15) — 위 계층·원격 모두")
    void rejectsBeforeExecution() throws Exception {
        String multi = expectedFromFieldIndex().stream().filter(n -> !n.equals("cwe") && !n.equals("capec")
                && !n.equals("mitre_attack")).sorted().findFirst().orElseThrow();
        try (LuceneFixture fixture = new LuceneFixture(dir, FieldCatalog.fromSchema())) {
            QueryServer server = new QueryServer(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 1,
                    fixture.engine, SchemaFieldRegistry.load(), () -> "{}");
            try (server; RemoteQueryEngine remote = new RemoteQueryEngine(RemoteEngineConfig.of("lucene",
                    URI.create("http://127.0.0.1:" + server.port())))) {
                assertTrue(remote.available());
                assertEquals(fixture.engine.capabilities(), remote.capabilities(), "원격으로 그대로 전달된다");
                QueryValidator validator = new QueryValidator(SchemaFieldRegistry.load(), QueryLimits.defaults());
                for (String field : List.of(multi, "cwe")) {
                    // S13 검사 순서: 목록 칸은 IR 규칙(4.15) — 엔진과 무관하게 field-type-mismatch.
                    String expected = field.equals("cwe") ? ProblemTypes.FIELD_TYPE_MISMATCH
                            : ProblemTypes.UNSUPPORTED_CAPABILITY;
                    SearchQuery sort = IrReader.readSearchQuery(Json.parse("{\"version\":\"v0\"," + RANGE
                            + ",\"sort\":[{\"field\":\"" + field + "\",\"order\":\"asc\"}]}"), "/ir");
                    assertProblem(expected, () -> validator.validate(sort, remote.capabilities()));
                    // 위 계층을 건너뛰어도 원격 쪽이 같은 검증으로 실행 전에 거절한다.
                    assertProblem(expected, () -> remote.search(sort, Results.context(0), row -> true));
                    AggregationQuery topN = IrReader.readAggregationQuery(Json.parse("{\"version\":\"v0\","
                            + RANGE + ",\"aggregation\":{\"kind\":\"top_n\",\"field\":\"" + field
                            + "\",\"limit\":5}}"), "/ir");
                    assertProblem(expected, () -> validator.validate(topN, remote.capabilities(), 1000));
                    assertProblem(expected, () -> remote.aggregate(topN, Results.context(0)));
                }
            }
        }
    }

    private static void assertProblem(String expected, org.junit.jupiter.api.function.Executable call) {
        QueryException e = assertThrows(QueryException.class, call);
        assertEquals(expected, e.problemType(), e.getMessage());
    }
}
