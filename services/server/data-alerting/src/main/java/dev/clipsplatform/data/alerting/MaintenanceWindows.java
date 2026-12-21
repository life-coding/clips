package dev.clipsplatform.data.alerting;

// 유지보수 창 (alerting.md §4.8 maintenance_window, AL-D3: 알람은 만들고 통지만 막는다).
//
// HTTP 경로(alerting.md §4.9 "GET·POST /api/v1/maintenance-windows")는 spec/openapi/alerting.yaml에 아직 없다 — 계약이 서기
// 전에는 Java 경로만 둔다(AGENTS.md §5.4). 반복(§4.8 "반복")도 계약과 함께 붙인다.

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import javax.sql.DataSource;

/** 유지보수 창 저장소. 스레드 안전하다. */
public final class MaintenanceWindows {

    /**
     * 창 하나.
     *
     * @param scopeType 대상 종류. 빈 값이면 테넌트 전체
     * @param scopeId 대상 값({@code scopeType}과 함께)
     * @param reason 사유(화면 표시)
     */
    public record Window(long id, long tenantId, Optional<String> scopeType, Optional<String> scopeId, Instant startsAt,
            Instant endsAt, Optional<String> reason, String createdBy) {
    }

    private final DataSource dataSource;
    private final AuditTrail audit;
    private final Clock clock;

    MaintenanceWindows(DataSource dataSource, AuditTrail audit, Clock clock) {
        this.dataSource = dataSource;
        this.audit = audit;
        this.clock = clock;
    }

    /**
     * 창을 만든다. 설정 변경이라 감사한다.
     *
     * @throws IllegalArgumentException 끝이 시작보다 앞서거나 대상 칸이 짝이 맞지 않다, 읽기 관리자다
     */
    public Window create(Operator operator, Optional<String> scopeType, Optional<String> scopeId, Instant startsAt,
            Instant endsAt, Optional<String> reason) {
        if (!operator.canChange()) {
            throw new IllegalArgumentException("읽기 관리자는 유지보수 창을 만들 수 없다");
        }
        if (!endsAt.isAfter(startsAt) || scopeType.isPresent() != scopeId.isPresent()
                || scopeType.filter(type -> !Wire.SCOPE_TYPES.contains(type)).isPresent()
                || reason.filter(text -> text.length() > 512).isPresent()) {
            throw new IllegalArgumentException("유지보수 창 칸이 틀렸다");
        }
        return Tx.plain(dataSource, "유지보수 창 만들기", tx -> {
            long id;
            try (PreparedStatement statement = tx.prepareStatement("INSERT INTO data.maintenance_window (tenant_id, "
                    + "scope_type, scope_id, starts_at, ends_at, reason, created_at, created_by) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?, ?) RETURNING id")) {
                statement.setLong(1, operator.tenantId());
                FiringIntake.setText(statement, 2, scopeType);
                FiringIntake.setText(statement, 3, scopeId);
                statement.setTimestamp(4, Timestamp.from(startsAt));
                statement.setTimestamp(5, Timestamp.from(endsAt));
                FiringIntake.setText(statement, 6, reason);
                statement.setTimestamp(7, Timestamp.from(clock.instant()));
                statement.setString(8, operator.id());
                try (ResultSet rows = statement.executeQuery()) {
                    rows.next();
                    id = rows.getLong(1);
                }
            }
            Window window = new Window(id, operator.tenantId(), scopeType, scopeId, startsAt, endsAt, reason,
                    operator.id());
            audit.inTransaction(tx, operator, Optional.empty(), new AuditTrail.Change(AuditTrail.MAINTENANCE_WRITE,
                    "maintenance_window", Long.toString(id), reason.orElse("유지보수 창"), Optional.empty(),
                    Optional.of("{\"starts_at\":\"" + startsAt + "\",\"ends_at\":\"" + endsAt + "\"}"), List.of()));
            return window;
        });
    }

    /** 아직 끝나지 않은 창, 시작 순. */
    public List<Window> upcoming(long tenantId) {
        return Tx.plain(dataSource, "유지보수 창 목록", tx -> {
            List<Window> windows = new ArrayList<>();
            try (PreparedStatement statement = tx.prepareStatement("SELECT id, tenant_id, scope_type, scope_id, "
                    + "starts_at, ends_at, reason, created_by FROM data.maintenance_window WHERE tenant_id = ? "
                    + "AND ends_at > ? ORDER BY starts_at, id")) {
                statement.setLong(1, tenantId);
                statement.setTimestamp(2, Timestamp.from(clock.instant()));
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) {
                        windows.add(new Window(rows.getLong(1), rows.getLong(2), Optional.ofNullable(rows.getString(3)),
                                Optional.ofNullable(rows.getString(4)), rows.getTimestamp(5).toInstant(),
                                rows.getTimestamp(6).toInstant(), Optional.ofNullable(rows.getString(7)),
                                rows.getString(8)));
                    }
                }
            }
            return windows;
        });
    }

    /** 지금 이 대상에 걸린 창이 있나. 테넌트 전체 창(대상 없음)도 건다. 발동 처리가 같은 트랜잭션에서 부른다. */
    static boolean active(Connection tx, long tenantId, String scopeType, String scopeId, Instant now)
            throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("SELECT 1 FROM data.maintenance_window "
                + "WHERE tenant_id = ? AND starts_at <= ? AND ends_at > ? "
                + "AND (scope_type IS NULL OR (scope_type = ? AND scope_id = ?)) LIMIT 1")) {
            statement.setLong(1, tenantId);
            statement.setTimestamp(2, Timestamp.from(now));
            statement.setTimestamp(3, Timestamp.from(now));
            statement.setString(4, scopeType);
            statement.setString(5, scopeId);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next();
            }
        }
    }
}
