package dev.clipsplatform.platform.iam;

// platform.session SQL (docs/spec/access.md §4.3.3). 식별자 원문은 받지 않는다 — 해시만 다룬다(AC-N2).

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** 세션 행 읽기·쓰기. 상태가 없다. 트랜잭션은 부르는 쪽이 연다. */
final class SessionStore {

    /**
     * 세션과 함께 읽는 계정 칸. {@link AccountStore#COLUMNS}와 같은 칸에 표 별칭 {@code a.}를 붙였다 — 상수로 두는 이유는
     * SQL을 실행 중에 조립하지 않으려는 것이다(정적 분석이 상수 SQL만 믿는다). {@code AccountStore.read}가 칸 이름으로 읽는다.
     */
    private static final String ACCOUNT_COLUMNS = "a.user_id, a.tenant_id, a.login_id, a.display_name, a.email,"
            + " a.kind, a.permissions, a.state, a.password_hash, a.password_changed_at, a.must_change_password,"
            + " a.failed_count, a.locked, a.locked_until, a.last_login_at, a.last_login_ip, a.created_at,"
            + " a.updated_at, a.disabled_at";

    private SessionStore() {
    }

    /**
     * 세션 행.
     *
     * @param hash 식별자 해시
     * @param displayId 표시용 ID
     * @param userId 계정
     * @param kiosk 벽걸이
     * @param createdAt 만든 시각
     * @param lastSeenAt 사람이 한 마지막 요청
     * @param expiresAt 만들 때 정한 끝 시각(벽걸이는 이것이 끝이다)
     * @param sourceIp 출발지
     * @param userAgent 브라우저 정보
     */
    record Row(String hash, String displayId, String userId, boolean kiosk, Instant createdAt, Instant lastSeenAt,
            Instant expiresAt, Optional<String> sourceIp, Optional<String> userAgent) {

        /** 해시도 찍지 않는다 — 해시로는 세션을 쓸 수 없지만 로그에 남길 이유가 없다. */
        @Override
        public String toString() {
            return "SessionStore.Row[displayId=" + displayId + ", userId=" + userId + ", kiosk=" + kiosk + "]";
        }
    }

    static void insert(Connection c, Row row) throws SQLException {
        try (PreparedStatement statement = c.prepareStatement("INSERT INTO platform.session (session_hash, display_id,"
                + " user_id, kiosk, created_at, last_seen_at, expires_at, source_ip, user_agent)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            statement.setString(1, row.hash());
            statement.setString(2, row.displayId());
            statement.setString(3, row.userId());
            statement.setBoolean(4, row.kiosk());
            statement.setObject(5, AccountStore.timestamp(row.createdAt()));
            statement.setObject(6, AccountStore.timestamp(row.lastSeenAt()));
            statement.setObject(7, AccountStore.timestamp(row.expiresAt()));
            AccountStore.setOptional(statement, 8, row.sourceIp());
            AccountStore.setOptional(statement, 9, row.userAgent());
            statement.executeUpdate();
        }
    }

    /**
     * 세션과 그 계정. 비활성 계정의 세션은 돌려주지 않는다.
     */
    static Optional<SessionAndAccount> load(Connection c, String hash) throws SQLException {
        String sql = "SELECT s.session_hash, s.display_id, s.kiosk, s.created_at AS s_created_at, s.last_seen_at,"
                + " s.expires_at, s.source_ip, s.user_agent, " + ACCOUNT_COLUMNS
                + " FROM platform.session s JOIN platform.user_account a ON a.user_id = s.user_id"
                + " WHERE s.session_hash = ? AND a.state = 'active'";
        try (PreparedStatement statement = c.prepareStatement(sql)) {
            statement.setString(1, hash);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                AccountStore.Row account = AccountStore.read(rs);
                Row session = new Row(rs.getString("session_hash"), rs.getString("display_id"), account.userId(),
                        rs.getBoolean("kiosk"), AccountStore.instant(rs, "s_created_at").orElseThrow(),
                        AccountStore.instant(rs, "last_seen_at").orElseThrow(),
                        AccountStore.instant(rs, "expires_at").orElseThrow(),
                        Optional.ofNullable(rs.getString("source_ip")), Optional.ofNullable(rs.getString("user_agent")));
                return Optional.of(new SessionAndAccount(session, account));
            }
        }
    }

    /** 세션과 계정 행. */
    record SessionAndAccount(Row session, AccountStore.Row account) {
    }

    static boolean delete(Connection c, String hash) throws SQLException {
        try (PreparedStatement statement = c.prepareStatement("DELETE FROM platform.session WHERE session_hash = ?")) {
            statement.setString(1, hash);
            return statement.executeUpdate() > 0;
        }
    }

    /** 그 계정의 세션 전부를 지운다(AC-R6). @return 지운 세션의 해시 — 메모리 캐시에서도 지운다 */
    static List<String> deleteForUser(Connection c, String userId) throws SQLException {
        return hashes(c, "DELETE FROM platform.session WHERE user_id = ? RETURNING session_hash", userId);
    }

    /**
     * 새 일반 세션 자리를 만든다: 상한({@code max})을 넘지 않게 가장 오래된 일반 세션부터 지운다. 벽걸이는 세지 않는다(AC-D9).
     *
     * @return 지운 세션의 해시
     */
    static List<String> makeRoom(Connection c, String userId, int max) throws SQLException {
        // 새 세션 하나가 들어갈 자리를 남긴다: 살아남는 기존 일반 세션은 max - 1개.
        try (PreparedStatement statement = c.prepareStatement("DELETE FROM platform.session WHERE session_hash IN ("
                + " SELECT session_hash FROM platform.session WHERE user_id = ? AND NOT kiosk"
                + " ORDER BY created_at DESC OFFSET ?) RETURNING session_hash")) {
            statement.setString(1, userId);
            statement.setInt(2, max - 1);
            return collect(statement);
        }
    }

    /**
     * 끝난 세션을 지운다 — 최대 시간·유휴(일반), 끝 시각(벽걸이). 판정은 지금 정책으로 한다.
     *
     * @return 지운 세션의 해시
     */
    static List<String> deleteExpired(Connection c, Instant now, Duration idle, Duration max) throws SQLException {
        try (PreparedStatement statement = c.prepareStatement("DELETE FROM platform.session WHERE"
                + " (kiosk AND expires_at <= ?)"
                + " OR (NOT kiosk AND (created_at <= ? OR last_seen_at <= ?)) RETURNING session_hash")) {
            statement.setObject(1, AccountStore.timestamp(now));
            statement.setObject(2, AccountStore.timestamp(now.minus(max)));
            statement.setObject(3, AccountStore.timestamp(now.minus(idle)));
            return collect(statement);
        }
    }

    /** 사람이 한 마지막 요청 시각을 적는다. 되돌아가지 않게 더 늦을 때만 바꾼다. */
    static void touch(Connection c, String hash, Instant lastSeen) throws SQLException {
        try (PreparedStatement statement = c.prepareStatement("UPDATE platform.session SET last_seen_at = ?"
                + " WHERE session_hash = ? AND last_seen_at < ?")) {
            statement.setObject(1, AccountStore.timestamp(lastSeen));
            statement.setString(2, hash);
            statement.setObject(3, AccountStore.timestamp(lastSeen));
            statement.executeUpdate();
        }
    }

    /** 그 계정의 세션. 최근 순. */
    static List<Row> forUser(Connection c, String userId) throws SQLException {
        try (PreparedStatement statement = c.prepareStatement("SELECT session_hash, display_id, kiosk, created_at,"
                + " last_seen_at, expires_at, source_ip, user_agent FROM platform.session WHERE user_id = ?"
                + " ORDER BY created_at DESC LIMIT 64")) {
            statement.setString(1, userId);
            try (ResultSet rs = statement.executeQuery()) {
                List<Row> rows = new ArrayList<>();
                while (rs.next()) {
                    rows.add(new Row(rs.getString(1), rs.getString(2), userId, rs.getBoolean(3),
                            AccountStore.instant(rs, "created_at").orElseThrow(),
                            AccountStore.instant(rs, "last_seen_at").orElseThrow(),
                            AccountStore.instant(rs, "expires_at").orElseThrow(),
                            Optional.ofNullable(rs.getString(7)), Optional.ofNullable(rs.getString(8))));
                }
                return rows;
            }
        }
    }

    private static List<String> hashes(Connection c, String sql, String value) throws SQLException {
        try (PreparedStatement statement = c.prepareStatement(sql)) {
            statement.setString(1, value);
            return collect(statement);
        }
    }

    private static List<String> collect(PreparedStatement statement) throws SQLException {
        try (ResultSet rs = statement.executeQuery()) {
            List<String> hashes = new ArrayList<>();
            while (rs.next()) {
                hashes.add(rs.getString(1));
            }
            return hashes;
        }
    }
}
