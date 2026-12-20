package dev.clipsplatform.data.lucene;

// 문자열 eq·ne·in(H5), 순서 비교·range·집계 묶음·대표값·distinct(S4·G2)의 collation이 기준 구현(InMemoryQueryEngine)과 같은지 본다. 규칙은 두 엔진 모두
// 스키마 생성물(field-index.json의 collation·normalize)에서 온다(data-query의 StringEquality).
// 행 전체를 비교하므로 반환되는 원래 값(대소문자·정규화 전 값)이 바뀌지 않았는지도 함께 본다.

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.clipsplatform.data.query.ExecutionContext;
import dev.clipsplatform.data.query.FieldValueType;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import dev.clipsplatform.data.store.FieldType;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CollationParityTest {

    private static final String RANGE =
            "\"time_range\":{\"from\":\"2026-11-20T00:00:00Z\",\"to\":\"2026-11-21T00:00:00Z\"}";

    @TempDir
    Path dir;

    /** 같은 값의 대소문자만 다른 레코드. 장비가 같은 값을 섞어 보내는 상황이다(schema/README.md §8). */
    private static List<TestRecord> records(FieldCatalog c) {
        return List.of(
                record(c, 0, "allow", "Sess-A", "cn", List.of("T1190", "t1059"), "UUID-X", "uuid-x", List.of("Scan")),
                record(c, 1, "Allow", "sess-a", "CN", List.of("T1059"), "uuid-x", "UUID-X", List.of("scan", "Lateral")),
                record(c, 2, "ALLOW", "SESS-A", "Kr", List.of("T1566"), "UUID-Y", "uuid-y", List.of("other")),
                record(c, 3, "deny", "other", "US", List.of("T9999"), "other", "other", List.of("x")));
    }

    private static TestRecord record(FieldCatalog c, int second, String action, String sessionId, String country,
            List<String> techniques, String attackId, String deviceAttackId, List<String> tags) {
        return TestRecord.builder(c, second, Dataset.TENANT, Dataset.SITE_HQ,
                        "2026-11-20T00:00:0" + second + "Z").device(30 + second)
                .set("action", action)
                .set("session_id", sessionId)
                .set("src_country", country)
                // 장비 고유 칸: 목록(string[], ci)과, 카테고리 필드와 겹쳐 dev.가 붙은 칸(ci).
                .set("mitre_attack", techniques)
                .set("attack_id", attackId)
                // dev.* 장비 칸(ci 문자열). A12에서 dpxIps attack_id가 threat_attack_id로 매핑되어 dev.attack_id가 사라졌다.
                // 남은 ci 문자열 dev.* 칸인 dev.device_id(AIPS 장비 아이디, 공통 device_id와 이름이 겹친다)를 쓴다.
                // 이름이 field_id 하나로 정해지지 않을 수 있어 그중 하나로 넣는다.
                .raw(firstId(c, "dev.device_id"), FieldType.STRING, deviceAttackId)
                // 레지스트리에 없는 테스트 필드: 값 타입 기본 규칙(string[] → ci).
                .set("tags", tags)
                .build();
    }

    @Test
    @DisplayName("ci·cs·country 정규화·목록 원소·dev.* — Lucene이 기준 구현과 같은 행을 같은 원래 값으로 돌려준다")
    void sameAsReference() throws Exception {
        Map<String, Integer> expectedCounts = Map.ofEntries(
                // ci 문자열
                Map.entry(eq("action", "string", "allow"), 3),
                Map.entry(in("action", "string", "Allow", "DENY"), 4),
                Map.entry(ne("action", "string", "aLLoW"), 1),
                Map.entry("{\"op\":\"not\",\"node\":" + eq("action", "string", "ALLOW") + "}", 1),
                // cs 식별자
                Map.entry(eq("session_id", "string", "Sess-A"), 1),
                Map.entry(eq("session_id", "string", "SESS-a"), 0),
                Map.entry(in("session_id", "string", "sess-a", "SESS-A"), 2),
                Map.entry(ne("session_id", "string", "sess-a"), 3),
                Map.entry(eq("attack_id", "string", "UUID-X"), 1),
                // dev.* 장비 칸은 ci다.
                Map.entry(eq("dev.device_id", "string", "UUID-X"), 2),
                // country: 저장된 cn·Kr도 대문자 리터럴로 찾힌다
                Map.entry(eq("src_country", "country", "CN"), 2),
                Map.entry(eq("src_country", "country", "KR"), 1),
                Map.entry(in("src_country", "country", "CN", "US"), 3),
                Map.entry(ne("src_country", "country", "CN"), 2),
                // 목록 원소
                Map.entry(eq("mitre_attack", "string", "t1190"), 1),
                Map.entry(eq("mitre_attack", "string", "T1059"), 2),
                Map.entry(in("mitre_attack", "string", "t1566", "T1190"), 2),
                Map.entry(ne("mitre_attack", "string", "t1059"), 2),
                Map.entry(eq("tags", "string", "SCAN"), 2),
                Map.entry(in("tags", "string", "LATERAL", "OTHER"), 2),
                // 순서 비교·range도 비교 키로(spec/ir §3.15, S4): ci에서 'allow' < 'B'(키 'b'), v>=x AND v<=x = eq
                Map.entry(compare("lt", "action", "string", "B"), 3),
                Map.entry(compare("gt", "action", "string", "ALLOW"), 1),
                Map.entry("{\"op\":\"and\",\"nodes\":[" + compare("gte", "action", "string", "ALLOW") + ","
                        + compare("lte", "action", "string", "allow") + "]}", 3),
                Map.entry(range("action", "string", "allow", "ALLOW", true), 3),
                Map.entry(range("action", "string", "allow", "ALLOW", false), 0),
                // cs는 접지 않는다
                Map.entry(compare("gte", "session_id", "string", "Sess-A"), 3),
                Map.entry(compare("lt", "session_id", "string", "Sess-A"), 1),
                // country: 저장된 cn·Kr도 정규화해 비교한다(cn·CN·Kr·US → CN·CN·KR·US). 리터럴은 IR이 대문자만 받는다
                Map.entry(compare("lt", "src_country", "country", "CO"), 2),
                Map.entry(range("src_country", "country", "CN", "KR", true), 3),
                // dev.* 장비 칸(ci)
                Map.entry(compare("lte", "dev.device_id", "string", "UUID-X"), 3));
        try (LuceneFixture fixture = new LuceneFixture(dir, catalog())) {
            List<TestRecord> records = records(fixture.catalog);
            fixture.write(records);
            fixture.writer.flush();
            InMemoryQueryEngine memory = new InMemoryQueryEngine(Dataset.memory(fixture.catalog, records));
            ExecutionContext ctx = Results.context(Dataset.TENANT);
            for (Map.Entry<String, Integer> entry : expectedCounts.entrySet()) {
                SearchQuery query = IrReader.readSearchQuery(
                        Json.parse("{\"version\":\"v0\"," + RANGE + ",\"filter\":" + entry.getKey() + "}"), "/ir");
                Results.Search expected = Results.search(memory, query, ctx);
                // 기준 구현의 건수를 먼저 못 박는다. 둘이 똑같이 틀려 통과하는 것을 막는다.
                assertEquals(entry.getValue(), expected.rows().size(), "기준 구현: " + entry.getKey());
                assertEquals(expected.rows(), Results.search(fixture.engine, query, ctx).rows(), entry.getKey());
            }
        }
    }

    @Test
    @DisplayName("집계: 비교 키로 묶고 대표값(표=행, 시계열=계열)·distinct_count·차원 정렬이 기준 구현과 같다 (spec/ir §3.16~3.18, §3.1)")
    void sameAggregationsAsReference() throws Exception {
        // 기준 구현의 표를 먼저 못 박는다(둘이 똑같이 틀려 통과하지 않게). 시계열을 보려고 02시 버킷을 더한다:
        // 01시 이전(00시)에는 allow·Allow·ALLOW, 02시에는 allow만 — 계열 대표는 두 버킷 모두 ALLOW여야 한다.
        Map<String, String> expected = Map.of(
                "{\"kind\":\"top_n\",\"field\":\"action\",\"limit\":1}",
                "[[ALLOW, 4]]",
                "{\"kind\":\"group_by\",\"fields\":[\"action\"],\"metrics\":[{\"op\":\"count\"}],"
                        + "\"sort\":[{\"key\":\"action\",\"order\":\"asc\"}],\"limit\":10}",
                "[[ALLOW, 4], [deny, 1]]",
                "{\"kind\":\"group_by\",\"fields\":[\"src_country\"],\"metrics\":[{\"op\":\"count\"},"
                        + "{\"op\":\"distinct_count\",\"field\":\"action\"}],"
                        + "\"sort\":[{\"key\":\"src_country\",\"order\":\"asc\"}],\"limit\":10}",
                "[[CN, 3, 1], [KR, 1, 1], [US, 1, 1]]",
                "{\"kind\":\"group_by\",\"fields\":[\"session_id\"],\"metrics\":[{\"op\":\"count\"}],"
                        + "\"sort\":[{\"key\":\"session_id\",\"order\":\"asc\"}],\"limit\":10}",
                "[[SESS-A, 1], [Sess-A, 2], [other, 1], [sess-a, 1]]",
                "{\"kind\":\"distinct_count\",\"field\":\"action\"}",
                "[[2]]",
                "{\"kind\":\"time_series\",\"interval\":\"1h\",\"metrics\":[{\"op\":\"count\"}],\"group_by\":[\"action\"]}",
                "[[2026-11-20T00:00:00Z, ALLOW, 3], [2026-11-20T00:00:00Z, deny, 1], [2026-11-20T02:00:00Z, ALLOW, 1]]",
                "{\"kind\":\"time_series\",\"interval\":\"1h\",\"metrics\":[{\"op\":\"count\"}],"
                        + "\"group_by\":[\"action\"],\"limit\":1}",
                "[[2026-11-20T00:00:00Z, ALLOW, 3], [2026-11-20T02:00:00Z, ALLOW, 1]]");
        try (LuceneFixture fixture = new LuceneFixture(dir, catalog())) {
            List<TestRecord> records = new java.util.ArrayList<>(records(fixture.catalog));
            records.add(TestRecord.builder(fixture.catalog, 4, Dataset.TENANT, Dataset.SITE_HQ,
                            "2026-11-20T02:00:05Z").device(40)
                    .set("action", "allow").set("session_id", "Sess-A").set("src_country", "cn").build());
            fixture.write(records);
            fixture.writer.flush();
            InMemoryQueryEngine memory = new InMemoryQueryEngine(Dataset.memory(fixture.catalog, records));
            ExecutionContext ctx = Results.context(Dataset.TENANT);
            for (Map.Entry<String, String> entry : expected.entrySet()) {
                AggregationQuery query = IrReader.readAggregationQuery(Json.parse("{\"version\":\"v0\"," + RANGE
                        + ",\"aggregation\":" + entry.getKey() + "}"), "/ir");
                Results.Table reference = Results.Table.of(memory.aggregate(query, ctx));
                assertEquals(entry.getValue(), reference.rows().toString(), "기준 구현: " + entry.getKey());
                assertEquals(reference, Results.Table.of(fixture.engine.aggregate(query, ctx)), entry.getKey());
            }
        }
    }

    @Test
    @DisplayName("문자열 순서는 코드 포인트 순서다 — 보조 평면 글자와 U+E000~U+FFFF에서도 기준 구현과 같다 (§3.15, §3.19)")
    void codePointOrderAsReference() throws Exception {
        String fullwidthA = "Ａ";
        String emoji = "😀";
        try (LuceneFixture fixture = new LuceneFixture(dir, catalog())) {
            List<TestRecord> records = List.of(
                    TestRecord.builder(fixture.catalog, 0, Dataset.TENANT, Dataset.SITE_HQ, "2026-11-20T00:00:00Z")
                            .device(50).set("session_id", emoji).build(),
                    TestRecord.builder(fixture.catalog, 1, Dataset.TENANT, Dataset.SITE_HQ, "2026-11-20T00:00:01Z")
                            .device(51).set("session_id", fullwidthA).build(),
                    TestRecord.builder(fixture.catalog, 2, Dataset.TENANT, Dataset.SITE_HQ, "2026-11-20T00:00:02Z")
                            .device(52).set("session_id", "z").build());
            fixture.write(records);
            fixture.writer.flush();
            InMemoryQueryEngine memory = new InMemoryQueryEngine(Dataset.memory(fixture.catalog, records));
            ExecutionContext ctx = Results.context(Dataset.TENANT);
            SearchQuery greater = IrReader.readSearchQuery(Json.parse("{\"version\":\"v0\"," + RANGE + ",\"filter\":"
                    + compare("gt", "session_id", "string", "") + "}"), "/ir");
            Results.Search expected = Results.search(memory, greater, ctx);
            assertEquals(2, expected.rows().size());
            assertEquals(expected.rows(), Results.search(fixture.engine, greater, ctx).rows());
            SearchQuery sorted = IrReader.readSearchQuery(Json.parse("{\"version\":\"v0\"," + RANGE
                    + ",\"sort\":[{\"field\":\"session_id\",\"order\":\"asc\"}]}"), "/ir");
            Results.Search expectedOrder = Results.search(memory, sorted, ctx);
            assertEquals(3, expectedOrder.rows().size());
            assertEquals(true, expectedOrder.rows().get(0).contains("STRING:z"), expectedOrder.rows().toString());
            assertEquals(expectedOrder.rows(), Results.search(fixture.engine, sorted, ctx).rows());
        }
    }

    private static String range(String field, String type, String from, String to, boolean includeTo) {
        return "{\"op\":\"range\",\"field\":\"" + field + "\",\"from\":" + literal(type, from) + ",\"to\":"
                + literal(type, to) + ",\"include_to\":" + includeTo + "}";
    }

    private static int firstId(FieldCatalog c, String name) {
        return c.ids().stream().filter(id -> c.byId(id).orElseThrow().name().equals(name))
                .min(Integer::compare).orElseThrow();
    }

    /** 스키마 전체(장비 고유 칸 포함) + 레지스트리에 없는 테스트 목록 필드. */
    private static FieldCatalog catalog() {
        FieldCatalog schema = FieldCatalog.fromSchema();
        Map<Integer, FieldCatalog.FieldSpec> fields = new HashMap<>();
        for (int id : schema.ids()) {
            fields.put(id, schema.byId(id).orElseThrow());
        }
        fields.put(Dataset.TAGS_ID, new FieldCatalog.FieldSpec("tags", FieldValueType.STRING_LIST));
        return FieldCatalog.of(fields);
    }

    private static String eq(String field, String type, String value) {
        return compare("eq", field, type, value);
    }

    private static String ne(String field, String type, String value) {
        return compare("ne", field, type, value);
    }

    private static String compare(String op, String field, String type, String value) {
        return "{\"op\":\"" + op + "\",\"field\":\"" + field + "\",\"value\":" + literal(type, value) + "}";
    }

    private static String in(String field, String type, String first, String second) {
        return "{\"op\":\"in\",\"field\":\"" + field + "\",\"values\":[" + literal(type, first) + ","
                + literal(type, second) + "]}";
    }

    private static String literal(String type, String value) {
        return "{\"type\":\"" + type + "\",\"value\":\"" + value + "\"}";
    }
}
