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
 * DB는 {@link #DATABASE}(기본 clips_f)다 — 다른 흐름의 DB를 건드리지 않는다(AGENTS.md §6).
 */
final class ClickHouseIt {

    static final String DATABASE = database();

    private ClickHouseIt() {
    }

    /**
     * 기본은 F 흐름의 {@code clips_f}다. 다른 흐름이 이 테스트를 자기 DB에서 돌릴 때(H14: {@code clips_h})
     * 환경 변수 {@code CLICKHOUSE_IT_DATABASE}로 바꾼다. 테이블을 지우고 만드는 테스트라 {@code clips_<흐름>} 꼴만 받는다 —
     * 오타로 다른 DB를 지우지 않게. 흐름 이름은 글자 하나 + 작업 번호까지(FX11: {@code clips_fx11}).
     */
    private static String database() {
        String name = System.getenv().getOrDefault("CLICKHOUSE_IT_DATABASE", "clips_f");
        if (!name.matches("clips_[a-z]{1,2}[0-9]{0,3}")) {
            throw new IllegalStateException("CLICKHOUSE_IT_DATABASE는 clips_<흐름 글자> 꼴이다: " + name);
        }
        return name;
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

    /** 테이블을 지우고 새로 만든다({@link #DATABASE} 안에서만). */
    static void recreate(ClickHouseConnection connection) throws IOException {
        ClickHouseDdl ddl = new ClickHouseDdl(StorageLayout.load());
        for (String statement : ddl.dropStatements()) {
            connection.execute(statement);
        }
        for (String statement : ddl.createStatements()) {
            connection.execute(statement);
        }
    }

    /**
     * {@code INSERT … SELECT … FROM %NUMBERS%}를 {@code numbers(시작, 개수)} 묶음으로 나눠 돌린다. 한 문장으로 수십만 행을 넣으면 로그
     * 표에 붙은 MV(롤업·공격·개체 상태)가 블록을 모아 처리해 dev 프로필의 질의 하나 메모리 상한(1 GiB, deploy/compose)을 넘는다 —
     * 문장마다 상한이 따로라 묶음으로 나누면 넘지 않는다(B7).
     *
     * @param template {@code %NUMBERS%} 자리가 하나 있는 INSERT … SELECT
     */
    static void insertInBatches(ClickHouseConnection connection, String template, long total, long batch)
            throws IOException {
        for (long start = 0; start < total; start += batch) {
            connection.execute(template.replace("%NUMBERS%", "numbers(" + start + ", " + Math.min(batch, total - start)
                    + ")"));
        }
    }

    static void drop(ClickHouseConnection connection) throws IOException {
        for (String statement : new ClickHouseDdl(StorageLayout.load()).dropStatements()) {
            connection.execute(statement);
        }
    }
}
