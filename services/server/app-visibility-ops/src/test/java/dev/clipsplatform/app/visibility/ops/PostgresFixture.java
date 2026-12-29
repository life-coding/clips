package dev.clipsplatform.app.visibility.ops;

// 통합 테스트의 PostgreSQL 연결: deploy/compose의 공유 PostgreSQL, DB는 이 흐름 몫인 clips_h9만(AGENTS.md §6).

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import javax.sql.DataSource;
import org.postgresql.ds.PGSimpleDataSource;

/** 테스트용 데이터 소스. */
final class PostgresFixture {

    /**
     * 이 흐름의 DB. 다른 이름이면 테스트가 스키마를 지우지 않고 멈춘다(다른 흐름의 DB를 지우지 않는다). 작업마다 DB를 나눌 때(AGENTS.md §6)
     * {@code INGEST_CONFIG_TEST_DB}로 바꾼다 — 흐름 H의 DB({@code clips_h…})만 받는다.
     */
    static final String DATABASE = database();

    private static String database() {
        String name = System.getenv().getOrDefault("INGEST_CONFIG_TEST_DB", "clips_h9");
        if (!name.matches("^clips_h[0-9a-z_]{0,30}$")) {
            throw new IllegalStateException("INGEST_CONFIG_TEST_DB는 흐름 H의 DB(clips_h…)만 받는다: " + name);
        }
        return name;
    }

    private PostgresFixture() {
    }

    /**
     * 비운 DB. device·data 스키마를 통째로 지운다 — clips_h9는 이 흐름만 쓰는 DB다.
     *
     * <p>접속: {@code POSTGRES_URL}(기본 {@code jdbc:postgresql://127.0.0.1:15432/clips_h9}), {@code POSTGRES_USER},
     * {@code POSTGRES_PASSWORD}. 비밀번호를 코드에 적지 않는다.
     */
    static DataSource fresh() throws SQLException {
        DataSource dataSource = connect();
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            if (!DATABASE.equals(connection.getCatalog())) {
                throw new IllegalStateException("통합 테스트는 " + DATABASE + "에만 붙는다: " + connection.getCatalog());
            }
            statement.execute("DROP SCHEMA IF EXISTS device CASCADE");
            statement.execute("DROP SCHEMA IF EXISTS data CASCADE");
        }
        return dataSource;
    }

    static DataSource connect() {
        String url = System.getenv().getOrDefault("POSTGRES_URL", "jdbc:postgresql://127.0.0.1:15432/" + DATABASE);
        String user = System.getenv("POSTGRES_USER");
        String password = System.getenv("POSTGRES_PASSWORD");
        if (user == null || password == null) {
            throw new IllegalStateException("POSTGRES_USER·POSTGRES_PASSWORD 환경 변수가 없다 (deploy/compose/README.md)");
        }
        PGSimpleDataSource dataSource = new PGSimpleDataSource();
        dataSource.setUrl(url);
        dataSource.setUser(user);
        dataSource.setPassword(password);
        return dataSource;
    }
}
