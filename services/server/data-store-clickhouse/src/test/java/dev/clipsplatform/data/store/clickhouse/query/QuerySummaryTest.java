package dev.clipsplatform.data.store.clickhouse.query;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/** X-ClickHouse-Summary 해석. store_took_ms(S2)는 elapsed_ns에서 오고, 모르면 empty다(0이 아니다). */
class QuerySummaryTest {

    private static final String SUMMARY = "{\"read_rows\":\"1234\",\"read_bytes\":\"56789\",\"written_rows\":\"0\","
            + "\"total_rows_to_read\":\"1234\",\"result_rows\":\"10\",\"elapsed_ns\":\"7654321\"}";

    @Test
    void readsRowsAndElapsedMillis() {
        assertEquals(OptionalLong.of(1234), QuerySummary.readRows(SUMMARY));
        assertEquals(OptionalLong.of(7), QuerySummary.elapsedMillis(SUMMARY));
    }

    @Test
    void subMillisecondIsZeroNotUnknown() {
        assertEquals(OptionalLong.of(0), QuerySummary.elapsedMillis("{\"elapsed_ns\":\"999999\"}"));
    }

    @Test
    void missingOrMalformedIsEmpty() {
        assertEquals(OptionalLong.empty(), QuerySummary.elapsedMillis(""));
        assertEquals(OptionalLong.empty(), QuerySummary.elapsedMillis(null));
        assertEquals(OptionalLong.empty(), QuerySummary.elapsedMillis("{\"read_rows\":\"1\"}"));
        assertEquals(OptionalLong.empty(), QuerySummary.elapsedMillis("{\"elapsed_ns\":\"-5\"}"));
        // long을 넘는 값에 예외를 던지지 않는다(헤더도 신뢰하지 않는다).
        assertEquals(OptionalLong.empty(), QuerySummary.elapsedMillis("{\"elapsed_ns\":\"99999999999999999999999\"}"));
        assertEquals(OptionalLong.empty(), QuerySummary.readRows("{\"read_rows\":\"99999999999999999999999\"}"));
    }
}
