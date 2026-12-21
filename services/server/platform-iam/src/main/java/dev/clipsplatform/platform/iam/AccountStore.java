package dev.clipsplatform.platform.iam;

// platform.user_account·password_history SQL (docs/spec/access.md §4.3.1). 문자열 결합으로 값을 넣지 않는다 — 값은 전부 바인딩이다
// (docs/coding-rules.md §3.2). 트랜잭션은 부르는 쪽(IamService)이 연다.

import dev.clipsplatform.platform.authz.AccountKind;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** 계정 행 읽기·쓰기. 상태가 없다. */
final class AccountStore {

    static final String COLUMNS = "user_id, tenant_id, login_id, display_name, email, kind, permissions, state,"
            + " password_hash, password_changed_at, must_change_password, failed_count, locked, locked_until,"
            + " last_login_at, last_login_ip, created_at, updated_at, disabled_at";

    private AccountStore() {
    }

    /**
     * 계정 행 전체. 비밀번호 해시를 담으므로 <b>이 모듈 밖으로 내보내지 않는다</b> — 밖에는 {@link Account}를 준다.
     */
    record Row(String userId, long tenantId, String loginId, String displayName, Optional<String> email,
            AccountKind kind, List<String> permissions, boolean active, String passwordHash,
            Instant passwordChangedAt, boolean mustChangePassword, int failedCount, boolean lockedFlag,
            Optional<Instant> lockedUntil, Optional<Instant> lastLoginAt, Optional<String> lastLoginIp,
            Instant createdAt, Optional<Instant> updatedAt, Optional<Instant> disabledAt) {

        Row {
            permissions = List.copyOf(permissions);
        }

        /** 지금 잠겼나. 자동 해제 시각이 지났으면 아니다. */
        boolean lockedAt(Instant now) {
            return lockedFlag && (lockedUntil.isEmpty() || lockedUntil.get().isAfter(now));
        }

        Account toAccount(Instant now) {
            boolean locked = lockedAt(now);
            return new Account(userId, tenantId, loginId, displayName, email, kind, permissions, active,
                    mustChangePassword, failedCount, locked, locked ? lockedUntil : Optional.empty(), lastLoginAt,
                    lastLoginIp, Optional.of(passwordChangedAt), createdAt, updatedAt, disabledAt);
        }

        /** 해시를 담지 않는다. */
        @Override
        public String toString() {
            return "AccountStore.Row[userId=" + userId + ", loginId=" + loginId + ", kind=" + kind.wire() + "]";
        }
    }

    static Optional<Row> byLoginId(Connection c, long tenantId, String loginId, boolean forUpdate)
            throws SQLException {
        return one(c, "SELECT " + COLUMNS + " FROM platform.user_account WHERE tenant_id = ? AND login_id = ?"
                + (forUpdate ? " FOR UPDATE" : ""), tenantId, loginId);
    }

    static Optional<Row> byId(Connection c, String userId, boolean forUpdate) throws SQLException {
        return one(c, "SELECT " + COLUMNS + " FROM platform.user_account WHERE user_id = ?"
                + (forUpdate ? " FOR UPDATE" : ""), userId);
    }

    static Optional<Row> superadmin(Connection c, long tenantId, boolean forUpdate) throws SQLException {
        return one(c, "SELECT " + COLUMNS + " FROM platform.user_account WHERE tenant_id = ? AND kind = 'superadmin'"
                + (forUpdate ? " FOR UPDATE" : ""), tenantId);
    }

    /**
     * 로그인 ID 순 한 쪽.
     *
     * @param after 이 로그인 ID 다음부터
     * @param limit 1 이상. 하나 더 읽어 다음 쪽이 있는지 본다
     */
    static List<Row> list(Connection c, long tenantId, boolean includeDisabled, Optional<String> after, int limit)
            throws SQLException {
        String sql = "SELECT " + COLUMNS + " FROM platform.user_account WHERE tenant_id = ?"
                + (includeDisabled ? "" : " AND state = 'active'") + " AND login_id > ? ORDER BY login_id LIMIT ?";
        try (PreparedStatement statement = c.prepareStatement(sql)) {
            statement.setLong(1, tenantId);
            statement.setString(2, after.orElse(""));
            statement.setInt(3, limit);
            try (ResultSet rs = statement.executeQuery()) {
                List<Row> rows = new ArrayList<>();
                while (rs.next()) {
                    rows.add(read(rs));
                }
                return rows;
            }
        }
    }

    static void insert(Connection c, Row row, String createdBy) throws SQLException {
        String sql = "INSERT INTO platform.user_account (user_id, tenant_id, login_id, display_name, email, kind,"
                + " permissions, state, password_hash, password_changed_at, must_change_password, created_at, created_by)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, 'active', ?, ?, ?, ?, ?)";
        try (PreparedStatement statement = c.prepareStatement(sql)) {
            statement.setString(1, row.userId());
            statement.setLong(2, row.tenantId());
            statement.setString(3, row.loginId());
            statement.setString(4, row.displayName());
            setOptional(statement, 5, row.email());
            statement.setString(6, row.kind().wire());
            statement.setArray(7, textArray(c, row.permissions()));
            statement.setString(8, row.passwordHash());
            statement.setObject(9, timestamp(row.passwordChangedAt()));
            statement.setBoolean(10, row.mustChangePassword());
            statement.setObject(11, timestamp(row.createdAt()));
            statement.setString(12, createdBy);
            statement.executeUpdate();
        }
    }

    /** 이름·메일·종류·권한 집합·상태를 한 번에 적는다(바뀌지 않은 칸은 지금 값 그대로 넘긴다). */
    static void updateProfile(Connection c, Row row, Instant now, String actor) throws SQLException {
        String sql = "UPDATE platform.user_account SET display_name = ?, email = ?, kind = ?, permissions = ?,"
                + " state = ?, disabled_at = ?, disabled_by = ?, updated_at = ?, updated_by = ? WHERE user_id = ?";
        try (PreparedStatement statement = c.prepareStatement(sql)) {
            statement.setString(1, row.displayName());
            setOptional(statement, 2, row.email());
            statement.setString(3, row.kind().wire());
            statement.setArray(4, textArray(c, row.permissions()));
            statement.setString(5, row.active() ? "active" : "disabled");
            statement.setObject(6, row.disabledAt().map(AccountStore::timestamp).orElse(null), Types.TIMESTAMP_WITH_TIMEZONE);
            if (row.active()) {
                statement.setNull(7, Types.VARCHAR);
            } else {
                statement.setString(7, actor);
            }
            statement.setObject(8, timestamp(now));
            statement.setString(9, actor);
            statement.setString(10, row.userId());
            statement.executeUpdate();
        }
    }

    /**
     * 비밀번호를 바꾼다. 앞 해시는 이력으로 옮기고 이력은 {@code keep}개만 남긴다. 잠금·실패 수도 함께 푼다.
     *
     * @param mustChange 임시·1회용이면 {@code true}
     */
    static void setPassword(Connection c, Row row, String newHash, boolean mustChange, Instant now, String actor,
            int keep) throws SQLException {
        try (PreparedStatement history = c.prepareStatement(
                "INSERT INTO platform.password_history (user_id, password_hash, changed_at) VALUES (?, ?, ?)")) {
            history.setString(1, row.userId());
            history.setString(2, row.passwordHash());
            history.setObject(3, timestamp(now));
            history.executeUpdate();
        }
        // 가장 최근 keep개만 남긴다. 정책 상한(10)을 keep으로 받는다 — 정책을 나중에 올려도 지운 것은 되살릴 수 없으므로 늘 상한만큼 둔다.
        try (PreparedStatement trim = c.prepareStatement("DELETE FROM platform.password_history WHERE user_id = ?"
                + " AND ctid NOT IN (SELECT ctid FROM platform.password_history WHERE user_id = ?"
                + " ORDER BY changed_at DESC LIMIT ?)")) {
            trim.setString(1, row.userId());
            trim.setString(2, row.userId());
            trim.setInt(3, keep);
            trim.executeUpdate();
        }
        try (PreparedStatement update = c.prepareStatement("UPDATE platform.user_account SET password_hash = ?,"
                + " password_changed_at = ?, must_change_password = ?, failed_count = 0, locked = false,"
                + " locked_until = NULL, updated_at = ?, updated_by = ? WHERE user_id = ?")) {
            update.setString(1, newHash);
            update.setObject(2, timestamp(now));
            update.setBoolean(3, mustChange);
            update.setObject(4, timestamp(now));
            update.setString(5, actor);
            update.setString(6, row.userId());
            update.executeUpdate();
        }
    }

    /** 해시만 바꾼다(로그인하면서 반복 수를 올릴 때). 비밀번호를 바꾼 것이 아니므로 시각·이력을 건드리지 않는다. */
    static void rehash(Connection c, String userId, String newHash) throws SQLException {
        try (PreparedStatement update = c.prepareStatement(
                "UPDATE platform.user_account SET password_hash = ? WHERE user_id = ?")) {
            update.setString(1, newHash);
            update.setString(2, userId);
            update.executeUpdate();
        }
    }

    /** 직전 비밀번호 해시. 최근 순. */
    static List<String> history(Connection c, String userId, int limit) throws SQLException {
        try (PreparedStatement statement = c.prepareStatement("SELECT password_hash FROM platform.password_history"
                + " WHERE user_id = ? ORDER BY changed_at DESC LIMIT ?")) {
            statement.setString(1, userId);
            statement.setInt(2, limit);
            try (ResultSet rs = statement.executeQuery()) {
                List<String> hashes = new ArrayList<>();
                while (rs.next()) {
                    hashes.add(rs.getString(1));
                }
                return hashes;
            }
        }
    }

    /**
     * 실패 하나를 더한다. 문턱에 닿으면 잠근다. 자동 해제 시각이 지난 잠금은 먼저 풀고 1부터 다시 센다 — 안 그러면
     * 풀린 뒤 한 번만 틀려도 곧바로 다시 잠긴다.
     *
     * @return 이 실패 뒤 계정이 잠긴 상태면 {@code true}(호출자가 세션을 끊는다, AC-R6)
     */
    static boolean recordFailure(Connection c, String userId, int threshold, Instant now,
            Optional<Instant> lockUntil) throws SQLException {
        // 증가는 SQL 안에서 한다 — 동시에 틀린 두 요청이 같은 값을 읽고 하나만 세는 일을 막는다(행 잠금 없이).
        // SET의 식은 모두 바뀌기 전 값을 보므로 "새 실패 수"를 식마다 같은 모양으로 쓴다.
        String next = "(CASE WHEN locked AND locked_until IS NOT NULL AND locked_until <= ? THEN 1"
                + " ELSE failed_count + 1 END)";
        try (PreparedStatement statement = c.prepareStatement("UPDATE platform.user_account SET"
                + " locked = CASE WHEN " + next + " >= ? THEN true"
                + "   WHEN locked AND locked_until IS NOT NULL AND locked_until <= ? THEN false ELSE locked END,"
                + " locked_until = CASE WHEN " + next + " >= ? THEN ?"
                + "   WHEN locked AND locked_until IS NOT NULL AND locked_until <= ? THEN NULL ELSE locked_until END,"
                + " failed_count = " + next
                + " WHERE user_id = ? RETURNING locked")) {
            int i = 1;
            statement.setObject(i++, timestamp(now));
            statement.setInt(i++, threshold);
            statement.setObject(i++, timestamp(now));
            statement.setObject(i++, timestamp(now));
            statement.setInt(i++, threshold);
            statement.setObject(i++, lockUntil.map(AccountStore::timestamp).orElse(null),
                    Types.TIMESTAMP_WITH_TIMEZONE);
            statement.setObject(i++, timestamp(now));
            statement.setObject(i++, timestamp(now));
            statement.setString(i, userId);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        }
    }

    /** 로그인 성공: 실패 수·잠금을 풀고 마지막 로그인을 적는다. */
    static void recordLogin(Connection c, String userId, Instant now, Optional<String> sourceIp) throws SQLException {
        try (PreparedStatement statement = c.prepareStatement("UPDATE platform.user_account SET failed_count = 0,"
                + " locked = false, locked_until = NULL, last_login_at = ?, last_login_ip = ? WHERE user_id = ?")) {
            statement.setObject(1, timestamp(now));
            setOptional(statement, 2, sourceIp);
            statement.setString(3, userId);
            statement.executeUpdate();
        }
    }

    /** 잠금 해제(최상위 관리자, 복구 명령). */
    static void unlock(Connection c, String userId, Instant now, String actor) throws SQLException {
        try (PreparedStatement statement = c.prepareStatement("UPDATE platform.user_account SET failed_count = 0,"
                + " locked = false, locked_until = NULL, updated_at = ?, updated_by = ? WHERE user_id = ?")) {
            statement.setObject(1, timestamp(now));
            statement.setString(2, actor);
            statement.setString(3, userId);
            statement.executeUpdate();
        }
    }

    private static Optional<Row> one(Connection c, String sql, Object... values) throws SQLException {
        try (PreparedStatement statement = c.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) {
                statement.setObject(i + 1, values[i]);
            }
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? Optional.of(read(rs)) : Optional.empty();
            }
        }
    }

    static Row read(ResultSet rs) throws SQLException {
        String kindText = rs.getString("kind");
        AccountKind kind = AccountKind.of(kindText)
                .orElseThrow(() -> new SQLException("모르는 계정 종류: " + kindText));
        Array permissions = rs.getArray("permissions");
        List<String> permissionList = new ArrayList<>();
        if (permissions != null) {
            for (Object value : (Object[]) permissions.getArray()) {
                permissionList.add(String.valueOf(value));
            }
        }
        return new Row(rs.getString("user_id"), rs.getLong("tenant_id"), rs.getString("login_id"),
                rs.getString("display_name"), Optional.ofNullable(rs.getString("email")), kind, permissionList,
                "active".equals(rs.getString("state")), rs.getString("password_hash"),
                instant(rs, "password_changed_at").orElseThrow(), rs.getBoolean("must_change_password"),
                rs.getInt("failed_count"), rs.getBoolean("locked"), instant(rs, "locked_until"),
                instant(rs, "last_login_at"), Optional.ofNullable(rs.getString("last_login_ip")),
                instant(rs, "created_at").orElseThrow(), instant(rs, "updated_at"), instant(rs, "disabled_at"));
    }

    static Optional<Instant> instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? Optional.empty() : Optional.of(value.toInstant());
    }

    static OffsetDateTime timestamp(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    static void setOptional(PreparedStatement statement, int index, Optional<String> value) throws SQLException {
        if (value.isPresent()) {
            statement.setString(index, value.get());
        } else {
            statement.setNull(index, Types.VARCHAR);
        }
    }

    private static Array textArray(Connection c, List<String> values) throws SQLException {
        return c.createArrayOf("text", values.toArray(new String[0]));
    }
}
