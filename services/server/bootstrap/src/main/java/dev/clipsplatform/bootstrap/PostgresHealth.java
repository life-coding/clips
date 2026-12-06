package dev.clipsplatform.bootstrap;

// PostgreSQL 상태 (ops-metrics.yaml DatabaseStatus, IC-R11 "DB 상태"). server가 직접 검사한다: 가벼운 질의 한 번, 10초 주기.
// 결과는 PipelineSnapshot.databases[]의 한 행이 된다. 오류 문장에 접속 문자열·비밀번호를 넣지 않는다.

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** 주기 검사. 스레드 안전하다(최신 결과를 바꿔 끼운다). */
final class PostgresHealth implements AutoCloseable {

    /** spec 권고 주기. */
    static final Duration INTERVAL = Duration.ofSeconds(10);

    private final BoundedDataSource dataSource;
    private final Clock clock;
    private final AtomicReference<Json> latest;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("postgres-health").daemon(true).factory());

    PostgresHealth(BoundedDataSource dataSource, Clock clock) {
        this.dataSource = dataSource;
        this.clock = clock;
        this.latest = new AtomicReference<>(row("unreachable", null, null, "아직 검사하지 않았다"));
    }

    void start() {
        scheduler.scheduleWithFixedDelay(this::check, 0, INTERVAL.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** PipelineSnapshot.databases[]에 넣을 행. */
    List<Json> rows() {
        return List.of(latest.get());
    }

    private void check() {
        long started = System.nanoTime();
        Instant checkedAt = clock.instant();
        try (Connection connection = dataSource.getConnection()) {
            try (Statement statement = connection.createStatement()) {
                statement.setQueryTimeout((int) INTERVAL.toSeconds());
                statement.execute("SELECT 1");
                latest.set(row("ok", checkedAt, (System.nanoTime() - started) / 1_000_000.0, null));
            } catch (SQLException e) {
                latest.set(row("error", checkedAt, null, "검사 질의가 실패했다: " + e.getSQLState()));
            }
        } catch (SQLTransientConnectionException e) {
            latest.set(row("unreachable", checkedAt, null, "연결 상한에서 빈 연결을 얻지 못했다"));
        } catch (SQLException | RuntimeException e) {
            // 원인 메시지에 접속 문자열이 섞일 수 있다. 종류만 적는다(docs/coding-rules.md §3.4).
            latest.set(row("unreachable", checkedAt, null, "연결하지 못했다: " + e.getClass().getSimpleName()));
        }
    }

    private Json row(String status, Instant checkedAt, Double latencyMs, String error) {
        return JsonObject.builder()
                .put("kind", "postgresql")
                .put("status", status)
                .put("checked_at", checkedAt == null ? Json.ofNull() : Json.of(checkedAt.toString()))
                .put("latency_ms", latencyMs == null ? Json.ofNull() : Json.of(latencyMs))
                .put("connections_in_use", dataSource.inUse())
                .put("connections_max", dataSource.max())
                .put("error", error == null ? Json.ofNull() : Json.of(error))
                .build();
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
    }
}
