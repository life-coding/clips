package dev.clipsplatform.platform.job;

// 통합 테스트의 PostgreSQL 연결: deploy/compose의 공유 PostgreSQL, DB는 이 작업 몫인 clips_p1만(AGENTS.md §6).

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import javax.sql.DataSource;
import org.postgresql.ds.PGSimpleDataSource;

/** 테스트용 데이터 소스. */
final class JobFixture {

    /**
     * 이 작업의 DB. 다른 이름이면 테스트가 스키마를 지우지 않고 멈춘다(다른 흐름의 DB를 지우지 않는다). 수정 작업마다 자기 DB를
     * {@code JOB_IT_DATABASE}로 줄 수 있다(AGENTS.md §6).
     */
    static final String DATABASE = System.getenv().getOrDefault("JOB_IT_DATABASE", "clips_p1");

    private JobFixture() {
    }

    /**
     * 비운 DB. platform 스키마를 통째로 지운다 — clips_p1은 이 작업만 쓰는 DB다.
     *
     * <p>접속: {@code POSTGRES_URL}(기본 {@code jdbc:postgresql://127.0.0.1:15432/clips_p1}),
     * {@code POSTGRES_USER}, {@code POSTGRES_PASSWORD}. 비밀번호를 코드에 적지 않는다.
     */
    static DataSource fresh() throws SQLException {
        DataSource dataSource = connect();
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            if (!DATABASE.equals(connection.getCatalog())) {
                throw new IllegalStateException("통합 테스트는 " + DATABASE + "에만 붙는다: " + connection.getCatalog());
            }
            statement.execute("DROP SCHEMA IF EXISTS platform CASCADE");
        }
        JobSchema.migrate(dataSource);
        return dataSource;
    }

    static DataSource connect() {
        String url = System.getenv().getOrDefault("POSTGRES_URL",
                "jdbc:postgresql://127.0.0.1:15432/" + DATABASE);
        String user = System.getenv("POSTGRES_USER");
        String password = System.getenv("POSTGRES_PASSWORD");
        PGSimpleDataSource source = new PGSimpleDataSource();
        source.setUrl(url);
        if (user != null) {
            source.setUser(user);
        }
        if (password != null) {
            source.setPassword(password);
        }
        return source;
    }
}
