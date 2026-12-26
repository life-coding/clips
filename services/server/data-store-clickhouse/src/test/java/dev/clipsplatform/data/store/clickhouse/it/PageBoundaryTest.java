package dev.clipsplatform.data.store.clickhouse.it;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/**
 * 검색 페이지 경계: offset은 (stream, generation)마다 따로 세므로 한 표 안에 정렬 값·offset이 같은 행이 여럿 있을 수 있다. 끝 키가
 * (카테고리, offset)뿐이면 경계에 걸린 둘 중 하나가 빠진다 — 행 신원에 stream·generation이 들어가야 한다. 시각 범위의 아주 먼 끝
 * (연도 300000)은 넘치지 않고 저장된 행을 그대로 찾는다.
 */
@Tag("clickhouse")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PageBoundaryTest {

    private ClickHouseConnection connection;

    @BeforeAll
    void load() throws Exception {
        connection = ClickHouseIt.connection();
        ClickHouseIt.recreate(connection);
        // 세 행 모두 같은 시각·같은 offset(7), 스트림·세대만 다르다(새 Journal이 offset 0부터 다시 센 경우). bytes = 행 번호.
        connection.execute("INSERT INTO log_traffic (journal_stream, journal_generation, journal_offset, event_time,"
                + " recv_time, tenant_id, site_id, device_id, action, bytes, raw) VALUES"
                + " ('received', 'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa', 7, '2026-11-30 01:00:00', now64(6), 0, 1, 1, 'allow', 1, 'r1'),"
                + " ('received', 'bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb', 7, '2026-11-30 01:00:00', now64(6), 0, 1, 1, 'allow', 2, 'r2'),"
                + " ('received', 'cccccccccccccccccccccccccccccccc', 7, '2026-11-30 01:00:00', now64(6), 0, 1, 1, 'allow', 3, 'r3')");
    }

    @AfterAll
    void cleanUp() throws Exception {
        ClickHouseIt.drop(connection);
    }

    @Test
    void rowsSharingOffsetAcrossGenerationsAreNotLostAtPageBoundary() throws Exception {
        // 한 페이지 1행: 엔진 안에서 페이지를 넘기며 세 행을 모두 돌려줘야 한다.
        ClickHouseEngine engine = new ClickHouseEngine(connection, StorageLayout.load(), 1);
        List<Long> ids = new ArrayList<>();
        engine.search(query("2026-12-01T00:00:00Z", 10, Optional.empty()), ctx(), row -> ids.add(id(row)));
        assertEquals(Set.of(1L, 2L, 3L), Set.copyOf(ids), "같은 offset의 행이 빠지지 않는다: " + ids);
        assertEquals(3, ids.size(), "겹치지 않는다: " + ids);

        // 커서로 한 건씩 이어 읽어도 같다.
        List<Long> paged = new ArrayList<>();
        Optional<String> cursor = Optional.empty();
        for (int i = 0; i < 5; i++) {
            SearchOutcome outcome = engine.search(query("2026-12-01T00:00:00Z", 1, cursor), ctx(),
                    row -> paged.add(id(row)));
            cursor = outcome.nextCursor();
            if (cursor.isEmpty()) {
                break;
            }
        }
        assertEquals(Set.of(1L, 2L, 3L), Set.copyOf(paged), "커서 이어 읽기: " + paged);
        assertEquals(3, paged.size(), "커서 이어 읽기에서 겹치지 않는다: " + paged);
    }

    @Test
    void farFutureEndDoesNotOverflow() throws Exception {
        ClickHouseEngine engine = new ClickHouseEngine(connection, StorageLayout.load());
        List<Long> ids = new ArrayList<>();
        engine.search(query("+300000-01-01T00:00:00Z", 10, Optional.empty()), ctx(), row -> ids.add(id(row)));
        assertEquals(3, ids.size(), "연도 300000까지 = 저장된 행 전부: " + ids);
    }

    private static ExecutionContext ctx() {
        return new ExecutionContext(0, Set.of(), 1000, 0, 256L << 20, Duration.ofSeconds(30), "page-boundary-it");
    }

    private static SearchQuery query(String to, int limit, Optional<String> cursor) throws Exception {
        String json = "{\"version\":\"v0\","
                + "\"time_range\":{\"from\":\"2026-11-30T00:00:00Z\",\"to\":\"" + to + "\"},"
                + "\"sort\":[{\"field\":\"event_time\",\"order\":\"desc\"}],"
                + "\"fields\":[\"event_time\",\"bytes\"],"
                + cursor.map(value -> "\"page\":{\"cursor\":\"" + value + "\"},").orElse("")
                + "\"limit\":" + limit + "}";
        return IrReader.readSearchQuery(Json.parse(json), "/ir");
    }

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
