package dev.clipsplatform.data.store.clickhouse.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/**
 * H24 회귀(I4 엔진 비교): 넓은 행 100만 건에서 검색 목록(최신순 1,000건·최신 1건·IP 이력)이 질의 메모리 상한(기본 256 MiB)을
 * 넘지 않는다. 고치기 전에는 모든 컬럼을 읽은 채 정렬해 {@code MEMORY_LIMIT_EXCEEDED}(→ 422 limit-exceeded)였다.
 *
 * <p>상한을 기본보다 낮게(64 MiB) 잡아 "여유가 있어서"가 아니라 "정렬 키만 정렬해서" 통과함을 보인다. 행 순서는 ClickHouse에 직접
 * 물은 답과 같아야 한다(정렬 키, 카테고리, offset 전순서).
 *
 * <p>IP 이력만 기본 상한(256 MiB)으로 본다: 고른 1,000행이 그래뉼마다 하나씩 흩어져 있으면 2단계가 모든 그래뉼의 원문을 그래뉼째
 * 풀어 읽는다(읽기 흐름마다 8 MiB 덩어리). 이 메모리는 데이터 크기가 아니라 읽기 흐름 수에 비례하고, 고치기 전의 한 질의도
 * 같은 데이터(병합된 파트)에서 64 MiB를 넘었다 — H24.md 측정.
 */
@Tag("clickhouse")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SearchMemoryTest {

    private static final int ROWS = 1_000_000;
    private static final int DEVICES = 200;
    private static final long MAX_BYTES = 64L * 1024 * 1024;
    /** QueryLimits 기본값(서버가 실제로 쓰는 상한). */
    private static final long DEFAULT_MAX_BYTES = 256L * 1024 * 1024;
    private static final String RANGE = "\"time_range\":{\"from\":\"2026-11-30T00:00:00Z\",\"to\":\"2026-12-01T00:00:00Z\"}";

    private ClickHouseConnection connection;

    @BeforeAll
    void load() throws Exception {
        connection = ClickHouseIt.connection();
        ClickHouseIt.recreate(connection);
        // 행 id = journal_offset = bytes. 하루에 고르게(시각 = id 순서), 장비 200대, 출발지 IP 1,000개.
        // 원문은 무작위 글자 400자 + 장비 칸 Map — 넓은 행이 모든 컬럼을 읽는 정렬의 메모리를 키운다.
        ClickHouseIt.insertInBatches(connection, "INSERT INTO log_traffic (journal_stream, journal_offset, event_time,"
                + " recv_time, tenant_id, site_id, device_id, action, src_ip, src_port, dst_ip, dst_port, proto, bytes,"
                + " pkts, dev_str, raw)"
                + " SELECT 'search-mem-it', number,"
                + " toDateTime64('2026-11-30 00:00:00', 6, 'UTC') + toIntervalMicrosecond(intDiv(number * 86400000000, "
                + ROWS + ")), now64(6), 0, 1, number % " + DEVICES + ", 'allow',"
                + " toIPv6(IPv4NumToString(toUInt32(167772160 + number % 1000))), number % 65535,"
                + " toIPv6('10.9.0.2'), 443, 6, number, 3, map('k', randomPrintableASCII(100)),"
                + " randomPrintableASCII(400)"
                + " FROM %NUMBERS%"
                + " SETTINGS max_block_size = 50000, max_insert_block_size = 50000, min_insert_block_size_rows = 50000",
                ROWS, 50_000);
    }

    @AfterAll
    void cleanUp() throws Exception {
        ClickHouseIt.drop(connection);
    }

    @Test
    void latestThousandAcrossAllTables() throws Exception {
        // 카테고리 조건 없음 = 모든 테이블의 UNION, 기본 정렬(event_time 내림차순).
        List<Long> ids = search(null, 1000);
        List<Long> want = new ArrayList<>();
        for (long id = ROWS - 1; id >= ROWS - 1000; id--) {
            want.add(id);
        }
        assertEquals(want, ids);
    }

    @Test
    void latestOne() throws Exception {
        assertEquals(List.of((long) ROWS - 1), search(null, 1));
    }

    @Test
    void ipHistoryPage() throws Exception {
        // Q3 꼴: 출발지 IP 하나의 이력, 최신순 1,000건. IP 10.0.0.7 = id % 1000 == 7.
        String filter = "{\"op\":\"eq\",\"field\":\"src_ip\",\"value\":{\"type\":\"ip\",\"value\":\"10.0.0.7\"}}";
        List<Long> ids = search(filter, 1000, DEFAULT_MAX_BYTES);
        assertEquals(1000, ids.size());
        for (int i = 0; i < ids.size(); i++) {
            assertEquals(ROWS - 1000 + 7 - 1000L * i, ids.get(i), "행 " + i);
        }
    }

    @Test
    void sortByNonTimeKeyStillMatchesDirectSql() throws Exception {
        // 정렬 키가 표의 정렬 순서와 다르면 읽기 순서 최적화를 못 쓴다 — 그래도 정렬 키만 정렬하므로 상한 안이어야 한다.
        ClickHouseEngine engine = new ClickHouseEngine(connection, StorageLayout.load());
        SearchQuery query = IrReader.readSearchQuery(Json.parse("{\"version\":\"v0\"," + RANGE
                + ",\"sort\":[{\"field\":\"device_id\",\"order\":\"desc\"}],\"limit\":1000}"), "/ir");
        List<Long> ids = new ArrayList<>();
        SearchOutcome outcome = engine.search(query, ctx(), row -> ids.add(id(row)));
        assertTrue(outcome.nextCursor().isPresent());
        String expected = connection.execute("SELECT journal_offset FROM log_traffic"
                + " ORDER BY device_id DESC, journal_offset ASC LIMIT 1000 FORMAT TSV");
        List<Long> want = new ArrayList<>();
        for (String line : expected.strip().split("\n")) {
            want.add(Long.parseLong(line));
        }
        assertEquals(want, ids);
    }

    private List<Long> search(String filter, int limit) throws Exception {
        return search(filter, limit, MAX_BYTES);
    }

    private List<Long> search(String filter, int limit, long maxBytes) throws Exception {
        ClickHouseEngine engine = new ClickHouseEngine(connection, StorageLayout.load());
        SearchQuery query = IrReader.readSearchQuery(Json.parse("{\"version\":\"v0\"," + RANGE
                + (filter == null ? "" : ",\"filter\":" + filter) + ",\"limit\":" + limit + "}"), "/ir");
        List<Long> ids = new ArrayList<>(limit);
        long started = System.nanoTime();
        SearchOutcome outcome = engine.search(query, ctx(maxBytes), row -> ids.add(id(row)));
        System.out.println("search limit " + limit + (filter == null ? "" : " filtered") + ": "
                + (System.nanoTime() - started) / 1_000_000 + " ms, scanned " + outcome.scannedRows());
        assertEquals(limit, outcome.returnedRows());
        return ids;
    }

    private static ExecutionContext ctx() {
        return ctx(MAX_BYTES);
    }

    private static ExecutionContext ctx(long maxBytes) {
        return new ExecutionContext(0, Set.of(), 10_000, 0, maxBytes, Duration.ofSeconds(120), "search-mem-it");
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
