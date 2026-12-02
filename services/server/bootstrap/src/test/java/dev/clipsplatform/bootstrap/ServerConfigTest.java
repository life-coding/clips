package dev.clipsplatform.bootstrap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.QueryLimits;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ServerConfigTest {

    /** 명백한 가짜 값이다(docs/coding-rules.md §3.4). */
    private static final String FAKE_PASSWORD = "dev-not-a-real-password";

    @Test
    @DisplayName("기본값: 루프백 8080, clickhouse·lucene 순서, 기본 상한")
    void defaults() {
        ServerConfig config = ServerConfig.from(Map.of(), Map.of());
        assertEquals("127.0.0.1", config.http().host());
        assertEquals(8080, config.http().port());
        assertEquals(List.of("clickhouse", "lucene"), config.engines());
        assertEquals(QueryLimits.defaults(), config.limits());
    }

    @Test
    @DisplayName("환경 변수가 파일보다 우선한다")
    void environmentOverridesFile() {
        ServerConfig config = ServerConfig.from(
                Map.of(ServerConfig.HTTP_PORT, "9000", ServerConfig.ENGINES, "lucene"),
                Map.of("PLATFORM_HTTP_PORT", "9100", "DATA_QUERY_LIMITS_TIMEOUT", "30s"));
        assertEquals(9100, config.http().port());
        assertEquals(List.of("lucene"), config.engines());
        assertEquals(Duration.ofSeconds(30), config.limits().timeout());
    }

    @Test
    @DisplayName("비밀번호는 파일에 있으면 시작을 거절하고, 환경 변수로만 받는다")
    void passwordOnlyFromEnvironment() {
        IllegalArgumentException rejected = assertThrows(IllegalArgumentException.class, () -> ServerConfig.from(
                Map.of(ServerConfig.CLICKHOUSE_PASSWORD_KEY, FAKE_PASSWORD), Map.of()));
        assertFalse(rejected.getMessage().contains(FAKE_PASSWORD));
        assertTrue(rejected.getMessage().contains("DATA_STORE_CLICKHOUSE_PASSWORD"));

        ServerConfig config = ServerConfig.from(Map.of(), Map.of("DATA_STORE_CLICKHOUSE_PASSWORD", FAKE_PASSWORD));
        assertEquals(FAKE_PASSWORD, config.storeProperties().get(ServerConfig.CLICKHOUSE_PASSWORD_KEY));
        assertFalse(config.toString().contains(FAKE_PASSWORD), "설정 요약에 비밀값이 나온다");
    }

    @Test
    @DisplayName("파일의 저장소 키도 환경 변수로 덮어쓴다")
    void storeKeysFromFileCanBeOverridden() {
        ServerConfig config = ServerConfig.from(Map.of("data.store.clickhouse.database", "clips_h"),
                Map.of("DATA_STORE_CLICKHOUSE_DATABASE", "clips_x"));
        assertEquals("clips_x", config.storeProperties().get("data.store.clickhouse.database"));
    }

    @Test
    @DisplayName("bootstrap이 아는 접두어 밑의 모르는 키와 모르는 접두어는 거절한다(오타가 기본값이 되지 않게)")
    void unknownKeysRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> ServerConfig.from(Map.of("platform.http.prot", "1"), Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> ServerConfig.from(Map.of("data.query.limit.max-rows", "1"), Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> ServerConfig.from(Map.of("clips.port", "1"), Map.of()));
    }

    @Test
    @DisplayName("값 검사: 엔진 이름, 중복, 포트 범위, 본문 상한 범위, 기간 꼴, 상한을 끄는 값")
    void valuesValidated() {
        assertThrows(IllegalArgumentException.class,
                () -> ServerConfig.from(Map.of(ServerConfig.ENGINES, "ClickHouse"), Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> ServerConfig.from(Map.of(ServerConfig.ENGINES, "memory,memory"), Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> ServerConfig.from(Map.of(ServerConfig.ENGINES, ""), Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> ServerConfig.from(Map.of(ServerConfig.HTTP_PORT, "70000"), Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> ServerConfig.from(Map.of(ServerConfig.HTTP_MAX_REQUEST_BYTES, "999999999"), Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> ServerConfig.from(Map.of(ServerConfig.LIMIT_TIMEOUT, "10 seconds"), Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> ServerConfig.from(Map.of(ServerConfig.LIMIT_MAX_ROWS, "0"), Map.of()));
    }

    @Test
    @DisplayName("설정 파일을 UTF-8 Properties로 읽는다")
    void loadsFile(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("server.properties");
        Files.writeString(file, "# 주석\nplatform.http.port = 8181\ndata.query.engines=memory\n",
                StandardCharsets.UTF_8);
        ServerConfig config = ServerConfig.load(Optional.of(file), Map.of());
        assertEquals(8181, config.http().port());
        assertEquals(List.of("memory"), config.engines());
    }

    @Test
    @DisplayName("저장소의 개발용 설정 파일은 그대로 읽히고 비밀값이 없다")
    void devConfigIsValid() throws IOException {
        ServerConfig config = ServerConfig.load(Optional.of(Path.of("config/server.properties")), Map.of());
        assertEquals("127.0.0.1", config.http().host());
        assertFalse(config.storeProperties().containsKey(ServerConfig.CLICKHOUSE_PASSWORD_KEY));
    }
}
