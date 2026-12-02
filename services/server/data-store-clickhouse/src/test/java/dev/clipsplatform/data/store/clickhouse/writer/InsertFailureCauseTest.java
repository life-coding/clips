package dev.clipsplatform.data.store.clickhouse.writer;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.clipsplatform.data.store.clickhouse.http.ClickHouseException;
import java.io.IOException;
import java.net.ConnectException;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** insert 실패 원인 이름과 지표. ClickHouse 없이 돈다. */
class InsertFailureCauseTest {

    @Test
    void causeNamesComeFromTheServerErrorNameNotTheMessage() {
        String body = "Code: 252. DB::Exception: Too many parts (300) in table 'clips_f.log_traffic'. "
                + "(TOO_MANY_PARTS) (version 26.10.2.103 (official build))";
        assertEquals("ch_TOO_MANY_PARTS", ClickHouseStoreWriter.cause(new ClickHouseException(252, 500, body)));
        assertEquals("ch_27", ClickHouseStoreWriter.cause(new ClickHouseException(27, 500, "Code: 27. bad")));
        assertEquals("http_503", ClickHouseStoreWriter.cause(
                new ClickHouseException(ClickHouseException.UNKNOWN, 503, "Service Unavailable")));
        assertEquals("timeout", ClickHouseStoreWriter.cause(
                new ClickHouseException(ClickHouseException.TIMEOUT_EXCEEDED, 0, "요청 시간 상한을 넘었다")));
        assertEquals("connect", ClickHouseStoreWriter.cause(
                new ClickHouseException("ClickHouse에 연결할 수 없다", new ConnectException("refused"))));
        assertEquals("connect", ClickHouseStoreWriter.cause(new IOException("x")));
    }

    @Test
    void metricsCountCausesAndInsertLatencyQuantiles() {
        StoreMetrics metrics = new StoreMetrics();
        StoreMetrics.Snapshot empty = metrics.snapshot();
        assertEquals(-1, empty.insertLatencyP50Millis());
        assertEquals(-1, empty.insertLatencyP99Millis());
        for (int i = 1; i <= 100; i++) {
            metrics.insertSucceeded(1, 10, i);
        }
        metrics.insertFailed("ch_TOO_MANY_PARTS");
        metrics.insertFailed("ch_TOO_MANY_PARTS");
        metrics.insertFailed("connect");
        StoreMetrics.Snapshot s = metrics.snapshot();
        assertEquals(51, s.insertLatencyP50Millis());
        assertEquals(95, s.insertLatencyP95Millis());
        assertEquals(99, s.insertLatencyP99Millis());
        assertEquals(Map.of("ch_TOO_MANY_PARTS", 2L, "connect", 1L), s.insertErrorsByCause());
        assertEquals(3, s.insertErrors());
        assertEquals(103, s.insertsTotal());
    }

    @Test
    void causeKindsAreBounded() {
        StoreMetrics metrics = new StoreMetrics();
        for (int i = 0; i < StoreMetrics.MAX_CAUSES + 10; i++) {
            metrics.insertFailed("ch_E" + i);
        }
        Map<String, Long> causes = metrics.snapshot().insertErrorsByCause();
        assertEquals(StoreMetrics.MAX_CAUSES + 1, causes.size());
        assertEquals(10L, causes.get(StoreMetrics.OTHER_CAUSE));
    }
}
