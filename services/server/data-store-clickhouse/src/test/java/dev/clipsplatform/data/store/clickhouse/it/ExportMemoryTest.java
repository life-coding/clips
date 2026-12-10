package dev.clipsplatform.data.store.clickhouse.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.ExecutionContext;
import dev.clipsplatform.data.query.ResultFieldCursor;
import dev.clipsplatform.data.query.ResultRow;
import dev.clipsplatform.data.query.SearchOutcome;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout;
import dev.clipsplatform.data.store.clickhouse.http.ClickHouseConnection;
import dev.clipsplatform.data.store.clickhouse.query.ClickHouseEngine;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/**
 * I1 Q6 회귀: 넓은 행(원문 600바이트 + Map)을 질의 메모리 상한을 낮춘 채 10만 행 넘게 내보낸다.
 *
 * <p>한 질의({@code ORDER BY … LIMIT 120001})로 물으면 같은 데이터·상한에서 MEMORY_LIMIT_EXCEEDED가 난다(PR에 재현
 * 기록). 검색 페이지로 나눠 물으면 성공해야 하고, 페이지 경계에서 행이 빠지거나 겹치지 않아야 한다.
 */
@Tag("clickhouse")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ExportMemoryTest {

    private static final int ROWS = 120_000;
    /** 질의 하나의 메모리 상한. 기본(256 MiB)보다 낮게 잡아 여유가 아니라 페이지 덕에 통과함을 보인다. */
    private static final long MAX_BYTES = 128L * 1024 * 1024;

    private ClickHouseConnection connection;

    @BeforeAll
    void load() throws Exception {
        connection = ClickHouseIt.connection();
        ClickHouseIt.recreate(connection);
        // 테스트 데이터는 ClickHouse 안에서 만든다(12만 건을 writer로 보내면 느리다). 행 id = journal_offset = bytes.
        // 장비 50대, 하루에 고르게. 원문은 무작위 글자라 압축이 안 되어 실제보다 넓다.
        // 2만 행씩 나눠 넣는다 — 한 문장이면 MV들이 dev 상한 1 GiB를 넘는다(ClickHouseIt.insertInBatches).
        ClickHouseIt.insertInBatches(connection, "INSERT INTO log_traffic (journal_stream, journal_offset, event_time, recv_time,"
                + " tenant_id, site_id, device_id, action, src_ip, src_port, dst_ip, dst_port, proto, bytes, pkts,"
                + " dev_str, raw)"
                + " SELECT 'export-it', number,"
                + " toDateTime64('2026-11-30 00:00:00', 6, 'UTC') + toIntervalMicrosecond(intDiv(number * 86400000000, "
                + ROWS + ")), now64(6), 0, 1, number % 50, 'allow', toIPv6('10.0.0.1'), number % 65535,"
                + " toIPv6('10.0.0.2'), 443, 6, number, 3, map('k', randomPrintableASCII(100)),"
                + " randomPrintableASCII(600)"
                + " FROM %NUMBERS%"
                + " SETTINGS max_block_size = 20000, max_insert_block_size = 20000, min_insert_block_size_rows = 20000",
                ROWS, 20_000);
    }

    @AfterAll
    void cleanUp() throws Exception {
        ClickHouseIt.drop(connection);
    }

    @Test
    void exportsMoreThan100kWideRowsUnderALowMemoryLimit() throws Exception {
        ClickHouseEngine engine = new ClickHouseEngine(connection, StorageLayout.load());
        SearchQuery query = query("{\"op\":\"eq\",\"field\":\"category\",\"value\":{\"type\":\"string\","
                + "\"value\":\"traffic\"}}", "event_time", "asc", ROWS);
        List<Long> ids = new ArrayList<>(ROWS);
        long started = System.nanoTime();
        SearchOutcome outcome = engine.search(query, ctx(), row -> ids.add(id(row)));
        long millis = (System.nanoTime() - started) / 1_000_000;

        assertEquals(ROWS, outcome.returnedRows());
        assertFalse(outcome.truncated());
        assertTrue(outcome.nextCursor().isEmpty());
        // event_time 오름차순 = 행 id 순서.
        for (int i = 0; i < ROWS; i++) {
            assertEquals(i, ids.get(i), "행 " + i);
        }
        System.out.println("export " + ROWS + " rows: " + millis + " ms, scanned " + outcome.scannedRows());
    }

    @Test
    void pagesAcrossTablesWithTiesNeitherSkipNorRepeat() throws Exception {
        // 카테고리 조건이 없어 모든 테이블의 UNION, 정렬 키(device_id)는 동률이 많아 (카테고리, offset)이 순서를 정한다.
        // 작은 페이지(997)로 여러 경계를 지나게 하고, 한 질의 결과(ClickHouse에 직접)와 같은지 본다.
        int limit = 12_000;
        ClickHouseEngine engine = new ClickHouseEngine(connection, StorageLayout.load(), 997);
        SearchQuery query = query(null, "device_id", "desc", limit);
        List<Long> ids = new ArrayList<>(limit);
        SearchOutcome outcome = engine.search(query, ctx(), row -> ids.add(id(row)));

        assertEquals(limit, outcome.returnedRows());
        assertTrue(outcome.nextCursor().isPresent(), "남은 행이 있으므로 커서가 있다");
        Set<Long> unique = new HashSet<>(ids);
        assertEquals(limit, unique.size(), "겹친 행이 없다");
        String expected = connection.execute("SELECT journal_offset FROM log_traffic"
                + " ORDER BY device_id DESC, journal_offset ASC LIMIT " + limit + " FORMAT TSV");
        List<Long> want = new ArrayList<>(limit);
        for (String line : expected.strip().split("\n")) {
            want.add(Long.parseLong(line));
        }
        assertEquals(want, ids);
    }

    private static ExecutionContext ctx() {
        return new ExecutionContext(0, Set.of(), 200_000, 0, MAX_BYTES, Duration.ofSeconds(120), "export-it");
    }

    private static SearchQuery query(String filter, String sortField, String order, int limit) throws Exception {
        String json = "{\"version\":\"v0\","
                + "\"time_range\":{\"from\":\"2026-11-30T00:00:00Z\",\"to\":\"2026-12-01T00:00:00Z\"},"
                + (filter == null ? "" : "\"filter\":" + filter + ",")
                + "\"sort\":[{\"field\":\"" + sortField + "\",\"order\":\"" + order + "\"}],"
                + "\"fields\":[\"event_time\",\"device_id\",\"action\",\"src_ip\",\"src_port\",\"dst_ip\","
                + "\"dst_port\",\"proto\",\"bytes\",\"pkts\"],"
                + "\"limit\":" + limit + "}";
        return IrReader.readSearchQuery(Json.parse(json), "/ir");
    }

    /** 행 id: 넣을 때 bytes = journal_offset으로 두었다. */
    private static long id(ResultRow row) {
        ResultFieldCursor cursor = row.fields();
        while (cursor.next()) {
            if (cursor.name().equals("bytes")) {
                return cursor.longValue();
            }
        }
        throw new AssertionError("bytes가 없다");
    }
}
