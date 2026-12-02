package dev.clipsplatform.data.store.clickhouse.it;

import dev.clipsplatform.data.store.clickhouse.ddl.ClickHouseDdl;
import dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout;
import dev.clipsplatform.data.store.clickhouse.http.ClickHouseConnection;
import dev.clipsplatform.data.store.clickhouse.writer.ClickHouseStoreSettings;
import java.io.IOException;
import java.time.Duration;
import java.util.Map;

/**
 * 통합 테스트의 공유 ClickHouse 접속. 접속 정보는 환경 변수로만 받는다(README "테스트").
 * DB는 {@value #DATABASE}로 고정이다 — 다른 흐름의 DB를 건드리지 않는다(AGENTS.md §6).
 */
final class ClickHouseIt {

    static final String DATABASE = "clips_f";

    private ClickHouseIt() {
    }

    static Map<String, String> properties() {
        String user = System.getenv("CLICKHOUSE_USER");
        String password = System.getenv("CLICKHOUSE_PASSWORD");
        if (user == null || password == null) {
            throw new IllegalStateException("CLICKHOUSE_USER·CLICKHOUSE_PASSWORD 환경 변수가 없다 (README.md)");
        }
        return Map.of(
                ClickHouseStoreSettings.PREFIX + "url", System.getenv().getOrDefault("CLICKHOUSE_URL",
                        "http://127.0.0.1:18123"),
                ClickHouseStoreSettings.PREFIX + "database", DATABASE,
                ClickHouseStoreSettings.PREFIX + "user", user,
                ClickHouseStoreSettings.PREFIX + "password", password);
    }

    static ClickHouseConnection connection() {
        ClickHouseStoreSettings s = ClickHouseStoreSettings.from(properties());
        return new ClickHouseConnection(s.url(), s.database(), s.user(), s.password(), Duration.ofSeconds(5),
                Duration.ofSeconds(120));
    }

    /** 테이블을 지우고 새로 만든다(clips_f 안에서만). */
    static void recreate(ClickHouseConnection connection) throws IOException {
        ClickHouseDdl ddl = new ClickHouseDdl(StorageLayout.load());
        for (String statement : ddl.dropStatements()) {
            connection.execute(statement);
        }
        for (String statement : ddl.createStatements()) {
            connection.execute(statement);
        }
    }

    static void drop(ClickHouseConnection connection) throws IOException {
        for (String statement : new ClickHouseDdl(StorageLayout.load()).dropStatements()) {
            connection.execute(statement);
        }
    }
}
