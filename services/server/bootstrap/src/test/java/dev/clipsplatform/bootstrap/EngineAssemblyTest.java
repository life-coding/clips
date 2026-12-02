package dev.clipsplatform.bootstrap;

// 엔진 등록 결과가 엔진마다 남는지(H4 완료 기준 4). 네트워크는 쓰지 않는다 — 닿지 않는 루프백 포트만 쓴다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class EngineAssemblyTest {

    private static final String FAKE_PASSWORD = "dev-not-a-real-password";

    @Test
    @DisplayName("memory는 설정으로 켜면 등록된다")
    void memoryRegistered() {
        EngineAssembly.Assembled assembled = EngineAssembly.assemble(
                Fixture.config(Map.of(ServerConfig.ENGINES, "memory")), Fixture.records(3));
        assertEquals(1, assembled.engines().size());
        EngineAssembly.EngineReport report = assembled.reports().get(0);
        assertTrue(report.registered());
        assertTrue(report.availableAtStart());
        assertTrue(report.describe().contains("등록함"));
    }

    @Test
    @DisplayName("붙일 수 없는 엔진은 등록하지 않고 이유를 남긴다: 모르는 이름, ClickHouse 설정 누락")
    void unusableEnginesReportedNotSilentlyDropped() {
        EngineAssembly.Assembled assembled = EngineAssembly.assemble(Fixture.config(Map.of(
                ServerConfig.ENGINES, "no-such-engine,clickhouse,memory")), List.of());

        assertEquals(List.of("memory"), assembled.engines().stream().map(e -> e.name()).toList());
        assertEquals(3, assembled.reports().size());
        EngineAssembly.EngineReport unknown = assembled.reports().get(0);
        EngineAssembly.EngineReport clickhouse = assembled.reports().get(1);
        assertFalse(unknown.registered());
        assertTrue(unknown.describe().contains("모르는 엔진"));
        assertFalse(clickhouse.registered());
        // ClickHouse는 DB 이름이 필수다(data-store-clickhouse README 설정 키 표).
        assertTrue(clickhouse.reason().orElseThrow().contains("data.store.clickhouse.database"),
                clickhouse.describe());
    }

    @Test
    @DisplayName("실패 이유에 비밀값이 섞이지 않는다")
    void reasonNeverCarriesSecret() {
        ServerConfig config = ServerConfig.from(Map.of(ServerConfig.HTTP_PORT, "0",
                ServerConfig.ENGINES, "clickhouse",
                "data.store.clickhouse.database", "clips_h",
                "data.store.clickhouse.request-timeout", "nonsense"),
                Map.of("DATA_STORE_CLICKHOUSE_PASSWORD", FAKE_PASSWORD));
        EngineAssembly.Assembled assembled = EngineAssembly.assemble(config, List.of());
        EngineAssembly.EngineReport report = assembled.reports().get(0);
        assertFalse(report.registered());
        assertFalse(report.describe().contains(FAKE_PASSWORD));
    }

    @Test
    @DisplayName("원격 Lucene: 주소가 틀리면 등록하지 않고, 응답이 없으면 등록하되 응답 없음으로 남긴다")
    void remoteLucene() throws Exception {
        EngineAssembly.Assembled badUrl = EngineAssembly.assemble(Fixture.config(Map.of(
                ServerConfig.ENGINES, "lucene", ServerConfig.LUCENE_URL, "ftp://127.0.0.1:1")), List.of());
        assertFalse(badUrl.reports().get(0).registered());

        EngineAssembly.Assembled down = EngineAssembly.assemble(Fixture.config(Map.of(
                ServerConfig.ENGINES, "lucene", ServerConfig.LUCENE_URL, "http://127.0.0.1:" + closedPort())),
                List.of());
        try {
            EngineAssembly.EngineReport report = down.reports().get(0);
            assertTrue(report.registered());
            assertFalse(report.availableAtStart());
            assertTrue(report.describe().contains("응답하지 않음"));
            assertEquals(1, down.closeables().size(), "원격 어댑터는 종료 때 닫아야 한다");
        } finally {
            for (AutoCloseable closeable : down.closeables()) {
                closeable.close();
            }
        }
    }

    @Test
    @DisplayName("등록할 엔진이 하나도 없으면 기동하지 않는다")
    void noEngineNoStart() {
        assertThrows(IllegalStateException.class, () -> ServerApplication.start(
                Fixture.config(Map.of(ServerConfig.ENGINES, "no-such-engine")), List.of(), System.nanoTime()));
    }

    /** 지금 아무도 듣지 않는 루프백 포트. */
    private static int closedPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
