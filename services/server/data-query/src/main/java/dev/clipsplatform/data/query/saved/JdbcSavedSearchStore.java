package dev.clipsplatform.data.query.saved;

// PostgreSQL 저장된 검색 저장소 (작업 J42). 표: data.saved_search (db/data-query/V1__saved_search.sql).
//
// data 스키마는 수신 설정·알람·전송 모듈도 쓴다. 이력 표를 query_schema_history로, 원본 위치를 db/data-query로 가른다 —
// 같은 위치를 쓰면 한쪽 Flyway가 남의 판을 "원본 없는 판"으로 보고 기동을 막는다(AlertingSchema와 같은 이유).

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.json.JsonString;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;

/**
 * 저장된 검색을 PostgreSQL에 둔다. 스레드 안전하다(상태는 데이터 소스뿐).
 *
 * <p>상한 검사와 쓰기는 한 트랜잭션이고, 테넌트 단위 권고 잠금으로 같은 테넌트의 동시 쓰기를 줄 세운다 — 세고 넣는 사이에 다른 요청이 넣어
 * 상한을 넘는 일을 막는다. 저장 검색은 드물게 쓰므로 잠금 경합은 문제가 되지 않는다.
 */
public final class JdbcSavedSearchStore implements SavedSearchStore {

    /** 이 모듈이 쓰는 스키마(ADR-0005 표). */
    public static final String SCHEMA = "data";

    static final String LOCATION = "classpath:db/data-query";

    static final String HISTORY_TABLE = "query_schema_history";

    /** 권고 잠금 키의 앞 칸(다른 모듈의 권고 잠금과 겹치지 않게 고정 값). 'J42' ASCII. */
    private static final int LOCK_CLASS = 0x4a3432;

    private static final String COLUMNS = "id, tenant_id, owner_user_id, owner_display_name, name, visibility, dsl,"
            + " relative_seconds, time_from, time_to, columns_json, view_state, created_at, updated_at";

    private final DataSource dataSource;

    private JdbcSavedSearchStore(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /**
     * 표를 최신 판으로 올리고 저장소를 연다. 여러 server가 동시에 불러도 Flyway가 이력 표를 잠근다.
     *
     * @throws SavedSearchStorageException 마이그레이션 실패
     */
    public static JdbcSavedSearchStore open(DataSource dataSource) {
        try {
            Flyway.configure(JdbcSavedSearchStore.class.getClassLoader())
                    .dataSource(dataSource)
                    .schemas(SCHEMA)
                    .createSchemas(true)
                    .table(HISTORY_TABLE)
                    .locations(LOCATION)
                    // data 스키마는 다른 모듈이 먼저 채운다. 판 0으로 기준선을 찍고 V1부터 적용한다(AlertingSchema와 같다).
                    .baselineOnMigrate(true)
                    .baselineVersion("0")
                    .cleanDisabled(true)
                    .load()
                    .migrate();
        } catch (FlywayException e) {
            throw new SavedSearchStorageException("data 스키마(저장된 검색) 마이그레이션", e);
        }
        return new JdbcSavedSearchStore(dataSource);
    }

    @Override
    public List<SavedSearch> visibleTo(long tenantId, String userId) {
        String sql = "SELECT " + COLUMNS + " FROM data.saved_search WHERE tenant_id = ?"
                + " AND (owner_user_id = ? OR visibility = 'shared') ORDER BY updated_at DESC, id LIMIT ?";
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, tenantId);
            statement.setString(2, userId);
            statement.setInt(3, MAX_PER_OWNER + MAX_SHARED_PER_TENANT);
            List<SavedSearch> out = new ArrayList<>();
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    out.add(read(rows));
                }
            }
            return out;
        } catch (SQLException e) {
            throw new SavedSearchStorageException("목록", e);
        }
    }

    @Override
    public Optional<SavedSearch> find(long tenantId, UUID id) {
        String sql = "SELECT " + COLUMNS + " FROM data.saved_search WHERE tenant_id = ? AND id = ?";
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, tenantId);
            statement.setObject(2, id);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(read(rows)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new SavedSearchStorageException("한 건 읽기", e);
        }
    }

    @Override
    public void insert(SavedSearch search) throws LimitExceededException {
        inTransaction("넣기", search.tenantId(), connection -> {
            if (count(connection, "SELECT count(*) FROM data.saved_search WHERE tenant_id = ? AND owner_user_id = ?",
                    search.tenantId(), Optional.of(search.ownerUserId())) >= MAX_PER_OWNER) {
                throw new LimitExceededException("저장된 검색은 사람마다 " + MAX_PER_OWNER + "개까지다");
            }
            requireSharedRoom(connection, search, Optional.empty());
            String sql = "INSERT INTO data.saved_search (" + COLUMNS + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                bind(statement, search);
                statement.executeUpdate();
            }
            return true;
        });
    }

    @Override
    public boolean update(SavedSearch search) throws LimitExceededException {
        return inTransaction("바꾸기", search.tenantId(), connection -> {
            Optional<SavedSearch> before = lockRow(connection, search.tenantId(), search.id());
            if (before.isEmpty()) {
                return false;
            }
            requireSharedRoom(connection, search, before);
            String sql = "UPDATE data.saved_search SET name = ?, visibility = ?, dsl = ?, relative_seconds = ?,"
                    + " time_from = ?, time_to = ?, columns_json = ?, view_state = ?, updated_at = ?"
                    + " WHERE tenant_id = ? AND id = ?";
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, search.name());
                statement.setString(2, search.visibility().wire());
                statement.setString(3, search.dsl());
                bindTime(statement, 4, search.time());
                bindOptional(statement, 7, search.columns().map(JdbcSavedSearchStore::columnsJson));
                bindOptional(statement, 8, search.viewState());
                statement.setTimestamp(9, Timestamp.from(search.updatedAt()));
                statement.setLong(10, search.tenantId());
                statement.setObject(11, search.id());
                return statement.executeUpdate() == 1;
            }
        });
    }

    @Override
    public boolean delete(long tenantId, UUID id) {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "DELETE FROM data.saved_search WHERE tenant_id = ? AND id = ?")) {
            statement.setLong(1, tenantId);
            statement.setObject(2, id);
            return statement.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new SavedSearchStorageException("지우기", e);
        }
    }

    /** 공유가 되는 쓰기면(새로 공유, 개인 → 공유) 테넌트 공유 상한을 본다. */
    private static void requireSharedRoom(Connection connection, SavedSearch search, Optional<SavedSearch> before)
            throws SQLException, LimitExceededException {
        boolean becomesShared = search.visibility() == SavedSearch.Visibility.SHARED
                && before.map(b -> b.visibility() != SavedSearch.Visibility.SHARED).orElse(true);
        if (becomesShared && count(connection,
                "SELECT count(*) FROM data.saved_search WHERE tenant_id = ? AND visibility = 'shared'",
                search.tenantId(), Optional.empty()) >= MAX_SHARED_PER_TENANT) {
            throw new LimitExceededException("공유 검색은 테넌트마다 " + MAX_SHARED_PER_TENANT + "개까지다");
        }
    }

    private static Optional<SavedSearch> lockRow(Connection connection, long tenantId, UUID id) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT " + COLUMNS + " FROM data.saved_search WHERE tenant_id = ? AND id = ? FOR UPDATE")) {
            statement.setLong(1, tenantId);
            statement.setObject(2, id);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(read(rows)) : Optional.empty();
            }
        }
    }

    private static long count(Connection connection, String sql, long tenantId, Optional<String> owner)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, tenantId);
            if (owner.isPresent()) {
                statement.setString(2, owner.get());
            }
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                return rows.getLong(1);
            }
        }
    }

    @FunctionalInterface
    private interface Work<T> {
        T run(Connection connection) throws SQLException, LimitExceededException;
    }

    private <T> T inTransaction(String what, long tenantId, Work<T> work) throws LimitExceededException {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                try (PreparedStatement lock = connection.prepareStatement("SELECT pg_advisory_xact_lock(?, ?)")) {
                    lock.setInt(1, LOCK_CLASS);
                    // 테넌트 ID는 MVP에서 0이고 int 범위를 넘지 않는다. 넘으면 해시로 접는다 — 잠금이 넓어질 뿐 틀리지 않는다.
                    lock.setInt(2, Long.hashCode(tenantId));
                    lock.execute();
                }
                T value = work.run(connection);
                connection.commit();
                return value;
            } catch (SQLException | LimitExceededException | RuntimeException e) {
                connection.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new SavedSearchStorageException(what, e);
        }
    }

    private static void bind(PreparedStatement statement, SavedSearch search) throws SQLException {
        statement.setObject(1, search.id());
        statement.setLong(2, search.tenantId());
        statement.setString(3, search.ownerUserId());
        statement.setString(4, search.ownerDisplayName());
        statement.setString(5, search.name());
        statement.setString(6, search.visibility().wire());
        statement.setString(7, search.dsl());
        bindTime(statement, 8, search.time());
        bindOptional(statement, 11, search.columns().map(JdbcSavedSearchStore::columnsJson));
        bindOptional(statement, 12, search.viewState());
        statement.setTimestamp(13, Timestamp.from(search.createdAt()));
        statement.setTimestamp(14, Timestamp.from(search.updatedAt()));
    }

    /** {@code relative_seconds, time_from, time_to} 세 칸을 {@code first}부터 채운다. */
    private static void bindTime(PreparedStatement statement, int first, SavedSearch.Time time) throws SQLException {
        if (time.relativeSeconds().isPresent()) {
            statement.setInt(first, time.relativeSeconds().getAsInt());
            statement.setNull(first + 1, Types.TIMESTAMP_WITH_TIMEZONE);
            statement.setNull(first + 2, Types.TIMESTAMP_WITH_TIMEZONE);
            return;
        }
        statement.setNull(first, Types.INTEGER);
        statement.setTimestamp(first + 1, Timestamp.from(time.from().orElseThrow()));
        statement.setTimestamp(first + 2, Timestamp.from(time.to().orElseThrow()));
    }

    private static void bindOptional(PreparedStatement statement, int index, Optional<String> value)
            throws SQLException {
        if (value.isPresent()) {
            statement.setString(index, value.get());
        } else {
            statement.setNull(index, Types.VARCHAR);
        }
    }

    private static SavedSearch read(ResultSet rows) throws SQLException {
        int relative = rows.getInt("relative_seconds");
        SavedSearch.Time time = rows.wasNull()
                ? SavedSearch.Time.absolute(rows.getTimestamp("time_from").toInstant(),
                        rows.getTimestamp("time_to").toInstant())
                : new SavedSearch.Time(OptionalInt.of(relative), Optional.empty(), Optional.empty());
        return new SavedSearch(rows.getObject("id", UUID.class), rows.getLong("tenant_id"),
                rows.getString("owner_user_id"), rows.getString("owner_display_name"), rows.getString("name"),
                SavedSearch.Visibility.of(rows.getString("visibility")).orElseThrow(
                        () -> new SQLException("visibility 칸에 모르는 값이 있다")),
                rows.getString("dsl"), time, Optional.ofNullable(rows.getString("columns_json")).map(
                        JdbcSavedSearchStore::columnsOf),
                Optional.ofNullable(rows.getString("view_state")), instant(rows, "created_at"),
                instant(rows, "updated_at"));
    }

    private static Instant instant(ResultSet rows, String column) throws SQLException {
        return rows.getTimestamp(column).toInstant();
    }

    static String columnsJson(List<String> columns) {
        return JsonArray.of(columns.stream().map(Json::of).toList()).toJson();
    }

    /** 이 모듈이 쓴 글만 읽는다. 모양이 틀렸으면 저장소가 깨진 것이다 — 조용히 기본 열로 바꾸지 않는다. */
    static List<String> columnsOf(String json) {
        try {
            List<String> out = new ArrayList<>();
            for (Json item : ((JsonArray) Json.parse(json)).items()) {
                out.add(((JsonString) item).value());
            }
            return out;
        } catch (JsonParseException | ClassCastException e) {
            throw new SavedSearchStorageException("열 목록 읽기", e);
        }
    }
}
