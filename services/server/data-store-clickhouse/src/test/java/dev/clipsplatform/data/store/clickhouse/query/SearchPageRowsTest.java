package dev.clipsplatform.data.store.clickhouse.query;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout;
import dev.clipsplatform.data.store.clickhouse.http.ClickHouseConnection;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/** 검색 페이지 크기 검증. ClickHouse 없이 돈다(연결은 만들기만 한다). 여러 페이지 동작은 it.ExportMemoryTest. */
class SearchPageRowsTest {

    private static final ClickHouseConnection CONNECTION = new ClickHouseConnection("http://127.0.0.1:1", "clips_f",
            "u", "p", Duration.ofSeconds(1), Duration.ofSeconds(1));

    @Test
    void pageMustFitClickHouseLazyMaterializationLimit() {
        // LIMIT(페이지 + 1)이 query_plan_max_limit_for_lazy_materialization 기본값(10000)을 넘으면 넓은 행을 통째로
        // 정렬하게 되어 페이지로 나눈 의미가 없다.
        assertTrue(ClickHouseEngine.MAX_SEARCH_PAGE_ROWS + 1 <= 10_000);
        assertTrue(ClickHouseEngine.DEFAULT_SEARCH_PAGE_ROWS <= ClickHouseEngine.MAX_SEARCH_PAGE_ROWS);
        assertDoesNotThrow(() -> new ClickHouseEngine(CONNECTION, StorageLayout.load(), 1));
        assertDoesNotThrow(() -> new ClickHouseEngine(CONNECTION, StorageLayout.load(),
                ClickHouseEngine.MAX_SEARCH_PAGE_ROWS));
    }

    @Test
    void outOfRangePageIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> new ClickHouseEngine(CONNECTION, StorageLayout.load(), 0));
        assertThrows(IllegalArgumentException.class, () -> new ClickHouseEngine(CONNECTION, StorageLayout.load(),
                ClickHouseEngine.MAX_SEARCH_PAGE_ROWS + 1));
    }
}
