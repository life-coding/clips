package dev.clipsplatform.platform.audit;

// 통합 테스트의 PostgreSQL 연결: deploy/compose의 공유 PostgreSQL, DB는 clips_p4만(AGENTS.md §6). P2 때는 clips_p2였는데 compose init에
// 없어 CI에 못 올렸다 — P4가 init에 clips_p4를 더하며 옮겼다. bootstrap AuditHttpIT와 같은 DB라 태스크를 한 줄로 세운다(build.gradle.kts).

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import javax.sql.DataSource;
import org.postgresql.ds.PGSimpleDataSource;

final class AuditFixture {

    /** 기본은 CI의 clips_p4. 같은 PC에서 다른 흐름과 겹치지 않게 AUDIT_IT_DATABASE로 바꿀 수 있다(POSTGRES_URL과 함께 준다). */
    static final String DATABASE = System.getenv().getOrDefault("AUDIT_IT_DATABASE", "clips_p4");

    private AuditFixture() {
    }

    static DataSource fresh() throws SQLException {
        DataSource dataSource = connect();
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            if (!DATABASE.equals(connection.getCatalog())) {
                throw new IllegalStateException("통합 테스트는 " + DATABASE + "에만 붙는다: " + connection.getCatalog());
            }
            statement.execute("DROP SCHEMA IF EXISTS platform CASCADE");
        }
        AuditSchema.migrate(dataSource);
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

    /** 성공한 쓰기 감사 하나. */
    static AuditEvent change(String eventId, String action, String before, String after, List<String> masked) {
        return new AuditEvent(eventId, Instant.now(), AuditActor.user("admin"), action,
                Optional.of("listener"), Optional.of("udp-514"), Optional.of("UDP 514"),
                0L, OptionalLong.of(0L), AuditOutcome.SUCCESS, Optional.empty(),
                Optional.of(new AuditEvent.AuditChange(Optional.ofNullable(before), Optional.ofNullable(after),
                        masked)),
                Optional.of("req-1"), Optional.empty());
    }

    /** 읽기 감사 하나(변경 없음). */
    static AuditEvent read(String eventId, String action) {
        return new AuditEvent(eventId, Instant.now(), AuditActor.user("analyst"), action,
                Optional.of("event"), Optional.empty(), Optional.empty(),
                0L, OptionalLong.empty(), AuditOutcome.SUCCESS, Optional.empty(), Optional.empty(),
                Optional.of("req-2"), Optional.empty());
    }
}
