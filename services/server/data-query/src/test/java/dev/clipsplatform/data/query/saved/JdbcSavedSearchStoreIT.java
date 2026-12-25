package dev.clipsplatform.data.query.saved;

// 저장된 검색 저장소 통합 테스트 (J42): 공유 PostgreSQL(deploy/compose), DB는 이 작업 몫인 clips_j42만(AGENTS.md §6).
// DB가 없으면 만든다 — deploy/compose의 init 목록은 이 작업의 담당 밖이라 고치지 않는다(PR 남은 문제에 적었다).

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

@Tag("postgres")
class JdbcSavedSearchStoreIT {

    /** 이 작업의 DB. 다른 이름이면 스키마를 지우지 않고 멈춘다(다른 흐름의 DB를 지우지 않는다). */
    private static final String DATABASE = "clips_j42";

    private static final Instant T0 = Instant.parse("2026-12-25T00:00:00Z");

    private JdbcSavedSearchStore store;

    @BeforeEach
    void fresh() throws SQLException {
        ensureDatabase();
        DataSource dataSource = connect(DATABASE);
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            if (!DATABASE.equals(connection.getCatalog())) {
                throw new IllegalStateException("통합 테스트는 " + DATABASE + "에만 붙는다: " + connection.getCatalog());
            }
            statement.execute("DROP SCHEMA IF EXISTS data CASCADE");
        }
        store = JdbcSavedSearchStore.open(dataSource);
    }

    private static SavedSearch search(long tenant, String owner, SavedSearch.Visibility visibility, Instant at) {
        return new SavedSearch(UUID.randomUUID(), tenant, owner, "이름 " + owner, "검색 " + at, visibility, "alice",
                SavedSearch.Time.relative(3600), Optional.of(List.of("src_ip", "action")), Optional.of("v=1"), at, at);
    }

    @Test
    @DisplayName("넣고 읽기: 모든 칸이 그대로 돌아온다(상대·절대 기간, 열, 화면 상태)")
    void roundTrip() throws Exception {
        SavedSearch relative = search(0, "u1", SavedSearch.Visibility.PRIVATE, T0);
        SavedSearch absolute = new SavedSearch(UUID.randomUUID(), 0, "u1", "이름", "절대", SavedSearch.Visibility.SHARED,
                "", SavedSearch.Time.absolute(T0.minus(1, ChronoUnit.DAYS), T0), Optional.empty(), Optional.empty(),
                T0, T0);
        store.insert(relative);
        store.insert(absolute);
        assertEquals(Optional.of(relative), store.find(0, relative.id()));
        assertEquals(Optional.of(absolute), store.find(0, absolute.id()));
        assertTrue(store.find(1, relative.id()).isEmpty(), "다른 테넌트에서는 없다");
    }

    @Test
    @DisplayName("목록 = 내 것 + 같은 테넌트의 공유, 고친 시각 내림차순")
    void visibleTo() throws Exception {
        SavedSearch mineOld = search(0, "u1", SavedSearch.Visibility.PRIVATE, T0);
        SavedSearch sharedByOther = search(0, "u2", SavedSearch.Visibility.SHARED, T0.plusSeconds(10));
        SavedSearch privateOfOther = search(0, "u2", SavedSearch.Visibility.PRIVATE, T0.plusSeconds(20));
        SavedSearch otherTenant = search(1, "u9", SavedSearch.Visibility.SHARED, T0.plusSeconds(30));
        for (SavedSearch s : List.of(mineOld, sharedByOther, privateOfOther, otherTenant)) {
            store.insert(s);
        }
        assertEquals(List.of(sharedByOther.id(), mineOld.id()),
                store.visibleTo(0, "u1").stream().map(SavedSearch::id).toList());
    }

    @Test
    @DisplayName("바꾸기·지우기는 같은 테넌트의 행만")
    void updateAndDelete() throws Exception {
        SavedSearch row = search(0, "u1", SavedSearch.Visibility.PRIVATE, T0);
        store.insert(row);
        SavedSearch renamed = new SavedSearch(row.id(), 0, "u1", row.ownerDisplayName(), "새 이름", row.visibility(),
                "bob", SavedSearch.Time.relative(60), Optional.empty(), Optional.empty(), row.createdAt(),
                T0.plusSeconds(5));
        assertTrue(store.update(renamed));
        assertEquals(Optional.of(renamed), store.find(0, row.id()));
        assertFalse(store.delete(1, row.id()), "다른 테넌트로는 지울 수 없다");
        assertTrue(store.delete(0, row.id()));
        assertFalse(store.update(renamed), "없는 행");
    }

    @Test
    @DisplayName("사람마다 100개 — 동시에 넣어도 넘지 않는다")
    void perOwnerLimitUnderConcurrency() throws Exception {
        for (int i = 0; i < SavedSearchStore.MAX_PER_OWNER - 5; i++) {
            store.insert(search(0, "u1", SavedSearch.Visibility.PRIVATE, T0.plusSeconds(i)));
        }
        AtomicInteger rejected = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Future<?>> futures = new java.util.ArrayList<>();
            for (int i = 0; i < 20; i++) {
                int n = i;
                futures.add(pool.submit(() -> {
                    try {
                        store.insert(search(0, "u1", SavedSearch.Visibility.PRIVATE, T0.plusSeconds(1000 + n)));
                    } catch (SavedSearchStore.LimitExceededException e) {
                        rejected.incrementAndGet();
                    }
                    return null;
                }));
            }
            for (Future<?> future : futures) {
                future.get();
            }
        } finally {
            pool.shutdown();
        }
        assertEquals(15, rejected.get());
        assertEquals(SavedSearchStore.MAX_PER_OWNER, store.visibleTo(0, "u1").size());
    }

    @Test
    @DisplayName("공유 상한은 개인 → 공유로 바꿀 때도 본다")
    void sharedLimitOnUpdate() throws Exception {
        try (Connection connection = connect(DATABASE).getConnection();
                PreparedStatement insert = connection.prepareStatement("INSERT INTO data.saved_search (id, tenant_id,"
                        + " owner_user_id, owner_display_name, name, visibility, dsl, relative_seconds, created_at,"
                        + " updated_at) VALUES (?, 0, ?, 'x', 'x', 'shared', '', 3600, now(), now())")) {
            // 사람마다 상한을 피하려고 주인을 다르게 해 공유 500개를 바로 채운다.
            for (int i = 0; i < SavedSearchStore.MAX_SHARED_PER_TENANT; i++) {
                insert.setObject(1, UUID.randomUUID());
                insert.setString(2, "bulk-" + i);
                insert.addBatch();
            }
            insert.executeBatch();
        }
        SavedSearch mine = search(0, "u1", SavedSearch.Visibility.PRIVATE, T0);
        store.insert(mine);
        SavedSearch promoted = new SavedSearch(mine.id(), 0, "u1", mine.ownerDisplayName(), mine.name(),
                SavedSearch.Visibility.SHARED, mine.dsl(), mine.time(), mine.columns(), mine.viewState(),
                mine.createdAt(), T0.plusSeconds(1));
        assertThrows(SavedSearchStore.LimitExceededException.class, () -> store.update(promoted));
        assertThrows(SavedSearchStore.LimitExceededException.class,
                () -> store.insert(search(0, "u3", SavedSearch.Visibility.SHARED, T0)));
        assertEquals(SavedSearch.Visibility.PRIVATE, store.find(0, mine.id()).orElseThrow().visibility());
    }

    /** clips_j42가 없으면 만든다. 이름은 상수라 SQL에 이어 붙여도 입력이 섞이지 않는다. */
    private static void ensureDatabase() throws SQLException {
        try (Connection connection = connect("postgres").getConnection();
                PreparedStatement exists = connection.prepareStatement("SELECT 1 FROM pg_database WHERE datname = ?")) {
            exists.setString(1, DATABASE);
            try (ResultSet rows = exists.executeQuery()) {
                if (rows.next()) {
                    return;
                }
            }
            try (Statement create = connection.createStatement()) {
                create.execute("CREATE DATABASE " + DATABASE);
            }
        }
    }

    /** 접속: POSTGRES_USER·POSTGRES_PASSWORD(deploy/compose/README.md). 비밀번호를 코드에 적지 않는다. */
    private static DataSource connect(String database) {
        String user = System.getenv("POSTGRES_USER");
        String password = System.getenv("POSTGRES_PASSWORD");
        if (user == null || password == null) {
            throw new IllegalStateException("POSTGRES_USER·POSTGRES_PASSWORD 환경 변수가 없다 (deploy/compose/README.md)");
        }
        PGSimpleDataSource dataSource = new PGSimpleDataSource();
        dataSource.setUrl("jdbc:postgresql://127.0.0.1:15432/" + database);
        dataSource.setUser(user);
        dataSource.setPassword(password);
        return dataSource;
    }
}
