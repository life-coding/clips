package dev.clipsplatform.data.store.clickhouse.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.AggregationOutcome;
import dev.clipsplatform.data.query.ExecutionContext;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.json.Json;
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
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/**
 * 원문 테이블 {@code log_raw}(작업 F10, lead 결정 2026-12-07): 카테고리 없는 레코드(module_id 0 — 미등록 장비,
 * 로그 유형 없는 장비, 파싱 실패)가 거절되지 않고 저장되며, 장비·기간 검색, 원문 반환, 건수, 시계열(롤업)에 함께 나오는지
 * 공유 ClickHouse(clips_f)에서 본다.
 */
@Tag("clickhouse")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RawTableTest {

    private static final int RAW = 3;
    private static final int PARSED = 200;

    private ClickHouseConnection connection;
    private ClickHouseEngine engine;
    private long day;

    @BeforeAll
    void load() throws Exception {
        connection = ClickHouseIt.connection();
        ClickHouseIt.recreate(connection);
        List<TestRecords.Rec> parsed = TestRecords.generate(PARSED, 20261207L).stream()
                .filter(r -> r.tenant() == 0).toList();
        TestRecords.Rec base = parsed.get(0);
        day = base.eventMicros();
        List<TestRecords.Rec> all = new ArrayList<>();
        long offset = 0;
        for (TestRecords.Rec r : parsed) {
            all.add(new TestRecords.Rec(offset++, r.eventMicros(), r.recvMicros(), r.tenant(), r.site(), r.device(),
                    r.deviceType(), r.module(), r.values(), r.raw()));
        }
        for (int i = 0; i < RAW; i++) {
            byte[] raw = ("<13>Dec  6 10:00:0" + i + " strayhost app: unregistered line " + i)
                    .getBytes(StandardCharsets.UTF_8);
            // 원문 레코드: 헤더 + raw만. 장비 0, 장비 유형 0, 모듈 0, 필드 없음.
            all.add(new TestRecords.Rec(offset++, base.eventMicros() + i, base.recvMicros() + i, 0, 0, 0, 0, 0,
                    new TreeMap<>(), raw));
        }
        WriteResult result = new ClickHouseStoreWriter(connection, ClickHouseStoreSettings.from(ClickHouseIt.properties()),
                StorageLayout.load(), Clock.systemUTC()).write(TestRecords.batch(all));
        assertEquals(WriteStatus.OK, result.status(), () -> "module_id 0을 거절했다: " + result.rejected());
        engine = new ClickHouseEngine(connection, StorageLayout.load());
        long from = fromMicros();
        long to = toMicros();
        this.parsedCount = (int) parsed.stream().filter(r -> r.eventMicros() >= from && r.eventMicros() < to).count();
    }

    private int parsedCount;

    @AfterAll
    void cleanUp() throws Exception {
        ClickHouseIt.drop(connection);
    }

    private static ExecutionContext ctx() {
        return new ExecutionContext(0, Set.of(), 200_000, 0, 0, Duration.ofSeconds(60), "it-raw");
    }

    private String range() {
        // 날짜 경계에 맞춘다 — 일 롤업으로 답할 수 있게(롤업 선택 규칙).
        return "\"time_range\":{\"from\":\"" + Instant.ofEpochSecond(0, fromMicros() * 1000) + "\",\"to\":\""
                + Instant.ofEpochSecond(0, toMicros() * 1000) + "\"}";
    }

    private long fromMicros() {
        long dayMicros = Duration.ofDays(1).toNanos() / 1000;
        return Math.floorDiv(day, dayMicros) * dayMicros - 2 * dayMicros;
    }

    private long toMicros() {
        return fromMicros() + Duration.ofDays(5).toNanos() / 1000;
    }

    @Test
    void rawRecordsAreStoredInLogRaw() throws Exception {
        assertEquals(String.valueOf(RAW), connection.execute("SELECT count() FROM `log_raw`").strip());
        assertEquals("1", connection.execute("SELECT uniqExact(flags) FROM `log_raw`").strip());
    }

    @Test
    void deviceAndTimeSearchReturnsRawLines() throws Exception {
        SearchQuery query = IrReader.readSearchQuery(Json.parse("{\"version\":\"v0\"," + range() + ",\"filter\":"
                + "{\"op\":\"eq\",\"field\":\"device_id\",\"value\":{\"type\":\"int64\",\"value\":0}},\"limit\":100}"),
                "/ir");
        List<String> raws = new ArrayList<>();
        List<String> categories = new ArrayList<>();
        engine.search(query, ctx(), row -> {
            raws.add(new String(row.raw().orElseThrow(), StandardCharsets.UTF_8));
            var cursor = row.fields();
            while (cursor.next()) {
                if (cursor.name().equals("category")) {
                    categories.add(cursor.stringValue().toString());
                }
            }
            return true;
        });
        assertEquals(RAW, raws.size(), "미등록 장비(device_id 0) 검색");
        assertTrue(raws.stream().allMatch(r -> r.contains("unregistered line")), raws.toString());
        assertEquals(List.of(StorageLayout.RAW_CATEGORY), categories.stream().distinct().toList());
    }

    @Test
    void categoryFilterAndFieldFilters() throws Exception {
        assertEquals(RAW, count("{\"op\":\"eq\",\"field\":\"category\",\"value\":{\"type\":\"string\",\"value\":\"raw\"}}"));
        // 원문 행의 공통 필드는 비어 있다 — 값 비교에 걸리지 않는다(spec/ir §3.1: 없는 값의 비교는 거짓).
        assertEquals(0, count("{\"op\":\"and\",\"nodes\":[{\"op\":\"eq\",\"field\":\"category\",\"value\":{\"type\":"
                + "\"string\",\"value\":\"raw\"}},{\"op\":\"exists\",\"field\":\"src_ip\"}]}"));
    }

    @Test
    void countAndTimeSeriesIncludeRawRecords() throws Exception {
        assertEquals(parsedCount + RAW, count(null));
        AggregationQuery series = IrReader.readAggregationQuery(Json.parse("{\"version\":\"v0\"," + range()
                + ",\"aggregation\":{\"kind\":\"time_series\",\"interval\":\"1d\",\"metrics\":[{\"op\":\"count\","
                + "\"alias\":\"n\"}]}}"), "/ir");
        AggregationOutcome outcome = engine.aggregate(series, ctx());
        long total = outcome.rows().stream().mapToLong(r -> ((Number) r.get(r.size() - 1)).longValue()).sum();
        assertEquals(parsedCount + RAW, total, "히스토그램(롤업)에 원문 레코드가 빠졌다");
        assertEquals(java.util.Optional.of(true), outcome.fromRollup());
        AggregationQuery byCategory = IrReader.readAggregationQuery(Json.parse("{\"version\":\"v0\"," + range()
                + ",\"aggregation\":{\"kind\":\"group_by\",\"fields\":[\"category\"],\"metrics\":[{\"op\":\"count\","
                + "\"alias\":\"n\"}],\"limit\":10}}"), "/ir");
        List<List<Object>> categoryRows = engine.aggregate(byCategory, ctx()).rows();
        boolean sawRaw = categoryRows.stream()
                .anyMatch(r -> "raw".equals(r.get(0)) && ((Number) r.get(1)).longValue() == RAW);
        assertTrue(sawRaw, () -> "카테고리별 건수에 raw가 없다: " + categoryRows);
        // 장비 유형 일 요약(IC-D8): 원문 레코드도 장비 0·유형 0 행으로 들어간다.
        assertEquals(String.valueOf(RAW), connection.execute(
                "SELECT sum(event_count) FROM `rollup_device_types_1d` WHERE device_id = 0").strip());
    }

    private long count(String filter) throws Exception {
        String f = filter == null ? "" : ",\"filter\":" + filter;
        SearchQuery q = IrReader.readSearchQuery(Json.parse("{\"version\":\"v0\"," + range() + f + "}"), "/ir");
        return engine.count(q.toCountQuery(), ctx()).count();
    }
}
