package dev.clipsplatform.data.store.clickhouse.it;

// H20: IR in 필터에 값이 수백~1,000개(콘텐츠 then의 상한, spec/content §4.21)일 때도 ClickHouse가 기준 구현과 같은 답을 낸다.
// 전에는 값마다 매개변수(URL 칸 param_pN)·OR 항이 생겨 ClickHouse HTTP가 질의 시작 전에 "Too many form fields"로
// 거절했고(query_log에 남지 않음) 서버는 500(internal-error)을 냈다(J25). 이제 목록 하나 = Array 매개변수 하나다.
// 레코드 원천(src_ip — IPv4·IPv6 섞음)과 개체 원천(entity_ip)을 본다. 레코드는 수십 건 — dev 1 GiB 상한과 무관하다.

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.clipsplatform.data.query.AggregationOutcome;
import dev.clipsplatform.data.query.ExecutionContext;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import dev.clipsplatform.data.query.memory.MemoryRecord;
import dev.clipsplatform.data.schema.FieldIds;
import dev.clipsplatform.data.schema.Modules;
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
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

@Tag("clickhouse")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LargeInListTest {

    /** 콘텐츠 then이 넘길 수 있는 값의 상한(spec/content §4.21). */
    private static final int VALUES = 1000;

    private ClickHouseConnection connection;
    private ClickHouseEngine engine;
    private InMemoryQueryEngine memory;
    private Instant t0;
    private long offset;

    @BeforeAll
    void load() throws Exception {
        connection = ClickHouseIt.connection();
        ClickHouseIt.recreate(connection);
        Clock clock = Clock.fixed(Instant.now(), ZoneOffset.UTC);
        t0 = clock.instant().truncatedTo(ChronoUnit.HOURS).minus(Duration.ofHours(3));
        List<TestRecords.Rec> records = new ArrayList<>();
        // 목록 안의 IP 몇 개(앞·가운데·끝, IPv4·IPv6)와 목록 밖의 IP.
        for (String ip : List.of(ipv4(0), ipv4(499), ipv4(998), ipv6(1), ipv6(999), "198.51.100.7", "2001:db8:ffff::1")) {
            for (int k = 0; k < 3; k++) {
                records.add(threat(ip, k));
            }
        }
        StorageLayout layout = StorageLayout.load();
        WriteResult result = new ClickHouseStoreWriter(connection, ClickHouseStoreSettings.from(ClickHouseIt.properties()),
                layout, Clock.systemUTC()).write(TestRecords.batch(records));
        assertEquals(WriteStatus.OK, result.status(), () -> "거절: " + result.rejected());
        engine = new ClickHouseEngine(connection, layout, ClickHouseEngine.DEFAULT_SEARCH_PAGE_ROWS, clock);
        List<MemoryRecord> memoryRecords = new ArrayList<>();
        records.forEach(r -> memoryRecords.add(TestRecords.memory(r)));
        StorageLayout.EntitySeenTable table = layout.entitySeen().orElseThrow();
        List<dev.clipsplatform.data.query.source.EntitySource.Kind> kinds = new ArrayList<>();
        for (StorageLayout.EntityKindView kind : table.kinds()) {
            kinds.add(new dev.clipsplatform.data.query.source.EntitySource.Kind(kind.category(), kind.field(),
                    dev.clipsplatform.data.query.source.EntitySource.Shape.valueOf(kind.shape().name()), kind.actions()));
        }
        memory = new InMemoryQueryEngine("memory", memoryRecords,
                dev.clipsplatform.data.query.fields.SchemaFieldRegistry.load(),
                new InMemoryQueryEngine.EntityOptions(kinds, table.retentionDays(), clock));
    }

    @AfterAll
    void cleanUp() throws Exception {
        ClickHouseIt.drop(connection);
    }

    /** 목록 값: 앞 절반 IPv4(10.0.x.y), 뒤 절반 IPv6(2001:db8::x). 목록에 든 IP는 ipv4(i)·ipv6(i) 둘 다 i가 고른 쪽만. */
    private static String value(int i) {
        return i % 2 == 0 ? ipv4(i) : ipv6(i);
    }

    private static String ipv4(int i) {
        return "10.0." + (i / 256) + "." + (i % 256);
    }

    private static String ipv6(int i) {
        return "2001:db8::" + Integer.toHexString(i + 1);
    }

    private String values() {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < VALUES; i++) {
            out.add("{\"type\":\"ip\",\"value\":\"" + value(i) + "\"}");
        }
        return "[" + String.join(",", out) + "]";
    }

    private String range() {
        return "\"time_range\":{\"from\":\"" + t0 + "\",\"to\":\"" + t0.plus(Duration.ofHours(2)) + "\"}";
    }

    @Test
    void recordsCountAndGroupWithThousandIps() throws Exception {
        AggregationQuery query = IrReader.readAggregationQuery(Json.parse("{\"version\":\"v0\"," + range()
                + ",\"filter\":{\"op\":\"in\",\"field\":\"src_ip\",\"values\":" + values() + "},"
                + "\"aggregation\":{\"kind\":\"group_by\",\"fields\":[\"src_ip\"],\"metrics\":[{\"op\":\"count\"}],"
                + "\"sort\":[{\"key\":\"src_ip\",\"order\":\"asc\"}],\"limit\":100}}"), "/ir");
        AggregationOutcome expected = memory.aggregate(query, ctx());
        AggregationOutcome actual = engine.aggregate(query, ctx());
        // 목록에 든 것: ipv4(0)·ipv4(998)(짝수), ipv6(1)·ipv6(999)(홀수). ipv4(499)는 홀수 자리라 목록에는 ipv6(499)가 있다.
        assertEquals(4, expected.rows().size(), expected.rows().toString());
        assertEquals(expected.rows(), actual.rows());
    }

    @Test
    void searchWithThousandIpsAndNotIn() throws Exception {
        SearchQuery query = IrReader.readSearchQuery(Json.parse("{\"version\":\"v0\"," + range()
                + ",\"filter\":{\"op\":\"not\",\"node\":{\"op\":\"in\",\"field\":\"src_ip\",\"values\":" + values()
                + "}},\"fields\":[\"src_ip\"],\"limit\":100}"), "/ir");
        assertEquals(count(memory, query), count(engine, query), "not in 1,000: 목록 밖 IP만");
        assertEquals(9, count(engine, query));
    }

    @Test
    void entitiesWithThousandIps() throws Exception {
        AggregationQuery query = IrReader.readAggregationQuery(Json.parse("{\"version\":\"v0\",\"source\":\"entities\","
                + range() + ",\"filter\":{\"op\":\"and\",\"nodes\":[{\"op\":\"eq\",\"field\":\"entity_kind\","
                + "\"value\":{\"type\":\"string\",\"value\":\"src_ip\"}},{\"op\":\"in\",\"field\":\"entity_ip\","
                + "\"values\":" + values() + "}]},\"aggregation\":{\"kind\":\"group_by\",\"fields\":[\"entity_ip\"],"
                + "\"metrics\":[{\"op\":\"sum\",\"field\":\"entity_events\"}],\"sort\":[{\"key\":\"entity_ip\","
                + "\"order\":\"asc\"}],\"limit\":100}}"), "/ir");
        AggregationOutcome expected = memory.aggregate(query, ctx());
        assertEquals(4, expected.rows().size(), expected.rows().toString());
        assertEquals(expected.rows(), engine.aggregate(query, ctx()).rows());
    }

    @Test
    void irMaximumOfValuesStillRuns() throws Exception {
        // IR 스키마의 in 상한(4,096) — 콘텐츠 밖의 API 호출도 500 없이 답한다.
        List<String> out = new ArrayList<>();
        // 뒤 3,096개는 줄이지 않은 긴 IPv6 — 인코딩하면 값마다 50자 남짓이라 배열이 여러 매개변수로 나뉜다. 질의는 카테고리 테이블을
        // 모두 훑으므로 같은 배열이 테이블마다 다시 들어온다(한 번만 실어야 URL 상한 1 MiB 안이다 — 실제 스택에서 503이었다).
        for (int i = 0; i < 4096; i++) {
            String ip = i < 1000 ? value(i)
                    : "2001:db8:ffff:ffff:ffff:ffff:" + Integer.toHexString(i / 65536) + ":" + Integer.toHexString(i % 65536);
            out.add("{\"type\":\"ip\",\"value\":\"" + ip + "\"}");
        }
        SearchQuery query = IrReader.readSearchQuery(Json.parse("{\"version\":\"v0\"," + range()
                + ",\"filter\":{\"op\":\"in\",\"field\":\"src_ip\",\"values\":[" + String.join(",", out)
                + "]},\"fields\":[\"src_ip\"],\"limit\":100}"), "/ir");
        assertEquals(count(memory, query), count(engine, query));
        assertEquals(12, count(engine, query));
    }

    @Test
    void hostileStringsInTheListAreValuesNotSql() throws Exception {
        // 배열 매개변수의 원소는 서버가 따옴표로 감싼다 — 따옴표·괄호·역슬래시·탭·NUL이 배열이나 SQL을 깨지 못한다.
        StringBuilder values = new StringBuilder("[{\"type\":\"string\",\"value\":\"DENY\"}");
        for (String hostile : List.of("x' OR 1=1 --", "a'],['b", "c\\\\'", "\\t\\n\\r", "\\u0000", "') OR ('1'='1",
                "ü한")) {
            values.append(",{\"type\":\"string\",\"value\":\"").append(hostile).append("\"}");
        }
        values.append(']');
        for (String op : List.of("", "not")) {
            String in = "{\"op\":\"in\",\"field\":\"action\",\"values\":" + values + "}";
            String filter = op.isEmpty() ? in : "{\"op\":\"not\",\"node\":" + in + "}";
            SearchQuery query = IrReader.readSearchQuery(Json.parse("{\"version\":\"v0\"," + range()
                    + ",\"filter\":" + filter + ",\"fields\":[\"action\"],\"limit\":100}"), "/ir");
            assertEquals(count(memory, query), count(engine, query), op + " in");
            assertEquals(op.isEmpty() ? 21 : 0, count(engine, query), op + " in");
        }
        SearchQuery onlyHostile = IrReader.readSearchQuery(Json.parse("{\"version\":\"v0\"," + range()
                + ",\"filter\":{\"op\":\"in\",\"field\":\"action\",\"values\":[{\"type\":\"string\",\"value\":"
                + "\"x' OR 1=1 --\"},{\"type\":\"string\",\"value\":\"a'],['b\"}]},\"fields\":[\"action\"],"
                + "\"limit\":100}"), "/ir");
        assertEquals(0, count(engine, onlyHostile), "주입 시도 값만 — 아무것도 맞지 않는다");
    }

    private static long count(dev.clipsplatform.data.query.QueryEngine e, SearchQuery query) throws Exception {
        long[] n = {0};
        e.search(query, ctx(), row -> {
            n[0]++;
            return true;
        });
        return n[0];
    }

    private static ExecutionContext ctx() {
        return new ExecutionContext(0, Set.of(), 100_000, 0, 0, Duration.ofSeconds(60), "it");
    }

    private TestRecords.Rec threat(String src, int k) {
        TreeMap<Integer, Object> fields = new TreeMap<>();
        fields.put(FieldIds.CATEGORY, "threat");
        fields.put(FieldIds.ACTION, "deny");
        fields.put(FieldIds.SRC_IP, TestRecords.ip(src));
        long micros = (t0.getEpochSecond() + 60 + k * 60L) * 1_000_000L + offset;
        TestRecords.Rec rec = new TestRecords.Rec(offset, micros, micros + 1000, 0, 0, 41, 3, Modules.MODULE_DPXIPS,
                fields, ("raw-" + offset).getBytes(StandardCharsets.UTF_8));
        offset++;
        return rec;
    }
}
