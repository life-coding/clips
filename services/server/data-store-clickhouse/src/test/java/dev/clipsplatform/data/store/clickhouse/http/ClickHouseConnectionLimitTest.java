package dev.clipsplatform.data.store.clickhouse.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * URL 상한을 넘는 요청은 보내기 전에 막는다(H20). 보내지 않으므로 네트워크가 필요 없다 — 접속 주소는 닫힌 포트다.
 */
class ClickHouseConnectionLimitTest {

    private final ClickHouseConnection connection = new ClickHouseConnection("http://127.0.0.1:9", "test", "u",
            "fake-password", Duration.ofMillis(100), Duration.ofMillis(100));

    @Test
    void urlOverTheLimitIsRefusedBeforeSending() {
        String huge = "x".repeat(ClickHouseConnection.MAX_URI_CHARS);
        ClickHouseException e = assertThrows(ClickHouseException.class,
                () -> connection.execute("SELECT {p0:String}", Map.of("p0", huge), Map.of(), Duration.ofSeconds(1)));
        assertEquals(ClickHouseException.REQUEST_TOO_LARGE, e.code());
    }

    @Test
    void urlUnderTheLimitIsSent() {
        // 닫힌 포트라 보내기는 실패한다. 실패 모양은 환경마다 다르다 — 거절(UNKNOWN)이거나, 방화벽이 버리면 연결 시간 상한
        // (TIMEOUT_EXCEEDED, CI 러너에서 그랬다). 여기서 보는 것은 "상한 검사에 걸리지 않고 보내러 갔다"뿐이다.
        ClickHouseException e = assertThrows(ClickHouseException.class,
                () -> connection.execute("SELECT {p0:String}", Map.of("p0", "x".repeat(1000)), Map.of(),
                        Duration.ofSeconds(1)));
        assertNotEquals(ClickHouseException.REQUEST_TOO_LARGE, e.code());
    }
}
