package dev.clipsplatform.data.store.clickhouse.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.AggregationOutcome;
import dev.clipsplatform.data.query.ExecutionContext;
import dev.clipsplatform.data.query.QueryEngine;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import dev.clipsplatform.data.query.memory.MemoryRecord;
import dev.clipsplatform.data.schema.FieldIds;
import dev.clipsplatform.data.schema.Modules;
import dev.clipsplatform.data.schema.Parsers;
import dev.clipsplatform.data.store.WriteResult;
import dev.clipsplatform.data.store.WriteStatus;
import dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout;
import dev.clipsplatform.data.store.clickhouse.http.ClickHouseConnection;
import dev.clipsplatform.data.store.clickhouse.query.ClickHouseEngine;
import dev.clipsplatform.data.store.clickhouse.writer.ClickHouseStoreSettings;
import dev.clipsplatform.data.store.clickhouse.writer.ClickHouseStoreWriter;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/**
 * 문자열 {@code eq}·{@code ne}·{@code in}의 collation(H5)을 ClickHouse가 기준 구현과 같게 따르는가. 공유 ClickHouse(clips_f).
 *
 * <p>대소문자 경계 데이터: ci(action·user·장비 칸 dev.device_id), cs 식별자(session_id·카테고리 attack_id),
 * country(cs + 대문자 정규화, 저장 값이 소문자인 경우), 목록 원소(mitre_attack), 그리고 ClickHouse의 lowerUTF8과 Java
 * {@code toLowerCase(Locale.ROOT)}가 갈리는 글자(Kelvin 기호 U+212A, İ U+0130). store-lucene CollationParityTest와 같은 축이다.
 */
@Tag("clickhouse")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CollationParityTest {

    private static final String RANGE = "\"time_range\":{\"from\":\"2026-11-20T00:00:00Z\",\"to\":\"2026-11-21T00:00:00Z\"}";
    private static final ExecutionContext CTX =
            new ExecutionContext(0, Set.of(), 10_000, 0, 0, Duration.ofSeconds(30), "collation-it");

    private ClickHouseConnection connection;
    private ClickHouseEngine engine;
    private InMemoryQueryEngine memory;

    @BeforeAll
    void load() throws Exception {
        connection = ClickHouseIt.connection();
        ClickHouseIt.recreate(connection);
        int aips = Modules.MODULE_AIPS_EVENT;
        int attack = Modules.MODULE_ATTACK_START;
        List<TestRecords.Rec> records = List.of(
                rec(0, aips, "allow", "Sess-A", "cn", "Straße", fields(
                        deviceId(aips, "mitre_attack"),
                        List.of("T1190", "t1059"))),
                rec(1, aips, "Allow", "sess-a", "CN", "STRASSE", fields(deviceId(aips, "mitre_attack"),
                        List.of("T1059"))),
                // ci 장비 칸: A12에서 dpxIps attack_id가 threat_attack_id로 매핑되어 dev.attack_id가 사라졌다.
                // 남은 ci 문자열 dev.* 칸인 AIPS dev.device_id를 쓴다(같은 log_threat 테이블).
                rec(2, aips, "ALLOW", "SESS-A", "Kr", "Kelvin", fields(deviceId(aips, "dev.device_id"), "UUID-X")),
                rec(3, aips, "deny", "other", "US", "kelvin", fields(deviceId(aips, "dev.device_id"), "uuid-x")),
                rec(4, attack, "İptal", "x", "US", "İ", fields(FieldIds.DDOS_ATTACK_ID, "UUID-X")),
                rec(5, attack, "iptal", "y", "us", "i", fields(FieldIds.DDOS_ATTACK_ID, "uuid-x")),
                // 시계열 계열 대표값용: 같은 계열(allow)이 날마다 다른 철자. RANGE(11-20) 밖이라 위 경우에 섞이지 않는다.
                on("2026-11-22T01:00:00Z", rec(6, aips, "allow", "z1", "US", "u", new TreeMap<>())),
                on("2026-11-23T01:00:00Z", rec(7, aips, "ALLOW", "z2", "US", "u", new TreeMap<>())));
        WriteResult result = new ClickHouseStoreWriter(connection,
                ClickHouseStoreSettings.from(ClickHouseIt.properties()), StorageLayout.load(), Clock.systemUTC())
                .write(TestRecords.batch(records));
        assertEquals(WriteStatus.OK, result.status(), () -> result.rejected().toString());
        engine = new ClickHouseEngine(connection, StorageLayout.load());
        List<MemoryRecord> memoryRecords = new ArrayList<>();
        records.forEach(r -> memoryRecords.add(TestRecords.memory(r)));
        memory = new InMemoryQueryEngine(memoryRecords);
    }

    @AfterAll
    void cleanUp() throws Exception {
        ClickHouseIt.drop(connection);
    }

    @Test
    void equalityFollowsTheFieldCollationLikeInMemory() throws Exception {
        Map<String, Integer> cases = new TreeMap<>();
        cases.put(eq("action", "string", "allow"), 3);
        cases.put(in("action", "string", "Allow", "DENY"), 4);
        cases.put(ne("action", "string", "aLLoW"), 3);
        cases.put("{\"op\":\"not\",\"node\":" + eq("action", "string", "ALLOW") + "}", 3);
        // İ: Java는 "i̇"(i + U+0307)로 접는다. "iptal"과는 다르다.
        cases.put(eq("action", "string", "İPTAL"), 1);
        cases.put(eq("action", "string", "IPTAL"), 1);
        cases.put(eq("session_id", "string", "Sess-A"), 1);
        cases.put(eq("session_id", "string", "SESS-a"), 0);
        cases.put(in("session_id", "string", "sess-a", "SESS-A"), 2);
        cases.put(ne("session_id", "string", "sess-a"), 5);
        // 카테고리 attack_id는 cs, 장비 칸 dev.device_id는 ci다(이름마다 따로).
        cases.put(eq("attack_id", "string", "UUID-X"), 1);
        cases.put(eq("dev.device_id", "string", "UUID-X"), 2);
        cases.put(eq("src_country", "country", "CN"), 2);
        cases.put(eq("src_country", "country", "KR"), 1);
        cases.put(in("src_country", "country", "CN", "US"), 5);
        cases.put(ne("src_country", "country", "US"), 3);
        cases.put(eq("mitre_attack", "string", "t1190"), 1);
        cases.put(eq("mitre_attack", "string", "T1059"), 2);
        cases.put(in("mitre_attack", "string", "t1566", "T1190"), 1);
        cases.put(ne("mitre_attack", "string", "t1059"), 0);
        // Kelvin 기호 K(U+212A)는 Java에서 "k"로 접힌다. ClickHouse lowerUTF8로는 같은 결과가 보장되지 않는다.
        cases.put(eq("user", "string", "KELVIN"), 2);
        cases.put(eq("user", "string", "strasse"), 1);
        cases.put(eq("category", "string", "THREAT"), 4);
        cases.put(in("category", "string", "Ddos"), 2);
        for (Map.Entry<String, Integer> c : cases.entrySet()) {
            SearchQuery query = IrReader.readSearchQuery(Json.parse(TestRecords.shift("{\"version\":\"v0\"," + RANGE + ",\"filter\":"
                    + c.getKey() + ",\"limit\":100}")), "/ir");
            List<String> expected = rows(memory, query);
            assertEquals(c.getValue(), expected.size(), "기준 구현: " + c.getKey());
            assertEquals(expected, rows(engine, query), c.getKey());
        }
    }

    @Test
    void rollupFilterFollowsTheSameCollation() throws Exception {
        AggregationQuery query = IrReader.readAggregationQuery(Json.parse(TestRecords.shift("{\"version\":\"v0\"," + RANGE
                + ",\"filter\":" + eq("action", "string", "ALLOW") + ",\"aggregation\":{\"kind\":\"time_series\","
                + "\"interval\":\"1d\",\"metrics\":[{\"op\":\"count\"}]}}")), "/ir");
        AggregationOutcome actual = engine.aggregate(query, CTX);
        assertEquals(java.util.Optional.of(true), actual.fromRollup());
        assertEquals(memory.aggregate(query, CTX).rows(), actual.rows());
    }

    /** S4 §3.15: 문자열 순서 비교·range도 비교 키로, 코드 포인트 순서로 한다. */
    @Test
    void orderedComparisonFollowsCollation() throws Exception {
        Map<String, Integer> cases = new TreeMap<>();
        // ci: lte·gte가 같은 값이면 eq와 같다. Kelvin 기호(U+212A)는 Java 키로 "kelvin"이다.
        cases.put("{\"op\":\"and\",\"nodes\":[" + cmp("gte", "user", "string", "KELVIN") + ","
                + cmp("lte", "user", "string", "kelvin") + "]}", 2);
        cases.put("{\"op\":\"range\",\"field\":\"user\",\"from\":" + literal("string", "K") + ",\"to\":"
                + literal("string", "L") + "}", 2);
        cases.put(cmp("gte", "action", "string", "Allow"), 6);
        cases.put(cmp("lt", "action", "string", "B"), 3);
        // cs 식별자: 대문자가 소문자보다 앞이다(코드 포인트).
        cases.put(cmp("lt", "session_id", "string", "a"), 2);
        // country: 정규화(upper_ascii) 뒤 비교. 저장 값 "us"도 US다.
        cases.put(cmp("gt", "src_country", "country", "KR"), 3);
        for (Map.Entry<String, Integer> c : cases.entrySet()) {
            SearchQuery query = IrReader.readSearchQuery(Json.parse(TestRecords.shift("{\"version\":\"v0\"," + RANGE
                    + ",\"filter\":" + c.getKey() + ",\"limit\":100}")), "/ir");
            List<String> expected = rows(memory, query);
            assertEquals(c.getValue(), expected.size(), "기준 구현: " + c.getKey());
            assertEquals(expected, rows(engine, query), c.getKey());
        }
    }

    /**
     * S4 §3.16~3.18: 집계 차원은 비교 키로 묶고, 행의 값은 그룹 안 (정규화된) 원래 값 중 코드 포인트 최소다.
     * distinct_count는 서로 다른 키를 센다.
     */
    @Test
    void aggregationGroupsByComparisonKey() throws Exception {
        Map<String, String> cases = new TreeMap<>();
        cases.put("{\"kind\":\"top_n\",\"field\":\"action\",\"limit\":10}",
                "[[ALLOW, 3], [deny, 1], [iptal, 1], [İptal, 1]]");
        cases.put("{\"kind\":\"group_by\",\"fields\":[\"src_country\"],\"metrics\":[{\"op\":\"count\"}],"
                + "\"sort\":[{\"key\":\"src_country\",\"order\":\"asc\"}],\"limit\":10}", "[[CN, 2], [KR, 1], [US, 3]]");
        cases.put("{\"kind\":\"distinct_count\",\"field\":\"action\",\"approximate\":false}", "[[4]]");
        cases.put("{\"kind\":\"distinct_count\",\"field\":\"user\",\"approximate\":false}", "[[5]]");
        for (Map.Entry<String, String> c : cases.entrySet()) {
            AggregationQuery query = IrReader.readAggregationQuery(Json.parse(TestRecords.shift("{\"version\":\"v0\","
                    + RANGE + ",\"aggregation\":" + c.getKey() + "}")), "/ir");
            AggregationOutcome expected = memory.aggregate(query, CTX);
            assertEquals(c.getValue(), expected.rows().toString(), "기준 구현: " + c.getKey());
            assertEquals(expected.rows(), engine.aggregate(query, CTX).rows(), c.getKey());
        }
    }

    /** 롤업은 원래 값으로 묶여 있다(Allow·allow가 다른 행). 질의 때 비교 키로 다시 묶어 기준 구현과 같아야 한다. */
    @Test
    void rollupRegroupsByComparisonKey() throws Exception {
        for (String aggregation : List.of(
                "{\"kind\":\"group_by\",\"fields\":[\"action\",\"src_country\"],\"metrics\":[{\"op\":\"count\"}],"
                        + "\"limit\":50}",
                "{\"kind\":\"time_series\",\"interval\":\"1d\",\"metrics\":[{\"op\":\"count\"}],\"group_by\":[\"action\"]}",
                "{\"kind\":\"top_n\",\"field\":\"src_country\",\"limit\":10}")) {
            AggregationQuery query = IrReader.readAggregationQuery(Json.parse(TestRecords.shift("{\"version\":\"v0\","
                    + RANGE + ",\"aggregation\":" + aggregation + "}")), "/ir");
            AggregationOutcome actual = engine.aggregate(query, CTX);
            assertEquals(java.util.Optional.of(true), actual.fromRollup(), aggregation);
            assertEquals(memory.aggregate(query, CTX).rows(), actual.rows(), aggregation);
        }
    }

    /**
     * time_series의 group_by 계열은 대표값이 계열 단위로 하나다(S4 명확화): 계열 allow가 첫날 "allow", 다음 날 "ALLOW"로
     * 왔어도 두 버킷 모두 "ALLOW"(결과 전체에서 그 계열의 최소 철자)다. 롤업 경로(event_time)와 원본 경로(recv_time) 둘 다.
     */
    @Test
    void timeSeriesRepresentativeIsPerSeries() throws Exception {
        String range2 = "\"from\":\"2026-11-22T00:00:00Z\",\"to\":\"2026-11-24T00:00:00Z\"}";
        for (String field : List.of("event_time", "recv_time")) {
            AggregationQuery query = IrReader.readAggregationQuery(Json.parse(TestRecords.shift(
                    "{\"version\":\"v0\",\"time_range\":{\"field\":\"" + field + "\"," + range2
                            + ",\"aggregation\":{\"kind\":\"time_series\",\"interval\":\"1d\","
                            + "\"metrics\":[{\"op\":\"count\"}],\"group_by\":[\"action\"]}}")), "/ir");
            AggregationOutcome actual = engine.aggregate(query, CTX);
            assertEquals(java.util.Optional.of(field.equals("event_time")), actual.fromRollup(), field);
            List<Object> reps = new ArrayList<>();
            actual.rows().forEach(r -> reps.add(r.get(1)));
            assertEquals(List.of("ALLOW", "ALLOW"), reps, field + " " + actual.rows());
            assertEquals(memory.aggregate(query, CTX).rows(), actual.rows(), field);
        }
    }

    /** 레코드의 시각만 옮긴다(실행 시점 기준 날짜 이동 포함). */
    private static TestRecords.Rec on(String iso, TestRecords.Rec r) {
        long micros = TestRecords.at(iso).getEpochSecond() * 1_000_000L;
        return new TestRecords.Rec(r.offset(), micros, micros + 1000, r.tenant(), r.site(), r.device(), r.deviceType(),
                r.module(), r.values(), r.raw());
    }

    private static String cmp(String op, String field, String type, String value) {
        return "{\"op\":\"" + op + "\",\"field\":\"" + field + "\",\"value\":" + literal(type, value) + "}";
    }

    private static List<String> rows(QueryEngine engine, SearchQuery query) throws Exception {
        List<String> out = new ArrayList<>();
        engine.search(query, CTX, row -> {
            out.add(row.timeMicros() + " " + row.raw().map(b -> new String(b, StandardCharsets.UTF_8)).orElse("-"));
            return true;
        });
        return out;
    }

    private static TestRecords.Rec rec(int i, int module, String action, String session, String country, String user,
            TreeMap<Integer, Object> extra) {
        TreeMap<Integer, Object> values = new TreeMap<>(extra);
        String category = Modules.byId(module).orElseThrow().category();
        values.put(FieldIds.CATEGORY, category);
        values.put(FieldIds.ACTION, action);
        values.put(FieldIds.SESSION_ID, session);
        values.put(FieldIds.SRC_COUNTRY, country);
        values.put(FieldIds.USER, user);
        long micros = TestRecords.at("2026-11-20T01:00:00Z").getEpochSecond() * 1_000_000L + i * 1_000_000L;
        return new TestRecords.Rec(i, micros, micros + 1000, 0, 0, 1, 1, module, values,
                ("row-" + i).getBytes(StandardCharsets.UTF_8));
    }

    private static TreeMap<Integer, Object> fields(int id, Object value) {
        TreeMap<Integer, Object> out = new TreeMap<>();
        out.put(id, value);
        return out;
    }

    private static int deviceId(int module, String queryName) {
        return Parsers.columnsOf(module).stream().filter(c -> c.queryName().equals(queryName)).findFirst()
                .orElseThrow(() -> new IllegalStateException(module + " " + queryName)).fieldId();
    }

    private static String eq(String field, String type, String value) {
        return "{\"op\":\"eq\",\"field\":\"" + field + "\",\"value\":" + literal(type, value) + "}";
    }

    private static String ne(String field, String type, String value) {
        return "{\"op\":\"ne\",\"field\":\"" + field + "\",\"value\":" + literal(type, value) + "}";
    }

    private static String in(String field, String type, String... values) {
        List<String> literals = new ArrayList<>();
        for (String v : values) {
            literals.add(literal(type, v));
        }
        return "{\"op\":\"in\",\"field\":\"" + field + "\",\"values\":[" + String.join(",", literals) + "]}";
    }

    private static String literal(String type, String value) {
        return "{\"type\":\"" + type + "\",\"value\":\"" + value + "\"}";
    }
}
