package dev.clipsplatform.platform.audit;

// 아웃박스에 쓰고 읽는 SQL (ADR-0006 §결정 3). 값은 모두 바인딩한다(docs/coding-rules.md §3.2).
//
// 트랜잭션 경계는 부르는 쪽이 정한다 — 그것이 이 설계의 요점이다. 쓰기 감사는 **변경과 같은 트랜잭션**이어야
// 커밋된 변경에 감사가 반드시 따라붙는다.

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
import java.util.OptionalLong;

/** SQL 모음. 상태가 없고 스레드 안전하다(연결은 호출자가 준다). */
final class AuditOutbox {

    private static final String COLUMNS = "seq, event_id, occurred_at, tenant_id, site_id, actor_type, actor_id,"
            + " on_behalf_of, source_ip, auth_method, action, resource_type, resource_id, resource_name, outcome,"
            + " reason, change_before, change_after, masked_fields, request_id, job_id";

    private AuditOutbox() {
    }

    /**
     * 아웃박스에 넣는다.
     *
     * <p>같은 {@code event_id}를 두 번 넣으면 유니크 제약이 막는다 — 재시도로 같은 이벤트가 두 번 남지 않는다.
     *
     * @return 아웃박스 순번(읽는 순서). 체인 순번은 전달기가 따로 매긴다(V5) — 커밋 순서가 이 순번과 다를 수 있어서다
     */
    static long append(Connection tx, AuditEvent event) throws SQLException {
        String sql = "INSERT INTO platform.audit_outbox (event_id, occurred_at, tenant_id, site_id, actor_type,"
                + " actor_id, on_behalf_of, source_ip, auth_method, action, resource_type, resource_id,"
                + " resource_name, outcome, reason, change_before, change_after, masked_fields, request_id, job_id)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?, ?, ?)"
                + " RETURNING seq";
        try (PreparedStatement statement = tx.prepareStatement(sql)) {
            int i = 1;
            statement.setString(i++, event.eventId());
            statement.setObject(i++, OffsetDateTime.ofInstant(event.occurredAt(), ZoneOffset.UTC));
            statement.setLong(i++, event.tenantId());
            setNullableLong(statement, i++, event.siteId());
            statement.setString(i++, event.actor().type().wire());
            statement.setString(i++, event.actor().id());
            setNullable(statement, i++, event.actor().onBehalfOf());
            setNullable(statement, i++, event.actor().sourceIp());
            setNullable(statement, i++, event.actor().authMethod());
            statement.setString(i++, event.action());
            setNullable(statement, i++, event.resourceType());
            setNullable(statement, i++, event.resourceId());
            setNullable(statement, i++, event.resourceName());
            statement.setString(i++, event.outcome().wire());
            setNullable(statement, i++, event.reason());
            setNullable(statement, i++, event.change().flatMap(AuditEvent.AuditChange::beforeJson));
            setNullable(statement, i++, event.change().flatMap(AuditEvent.AuditChange::afterJson));
            List<String> masked = event.change().map(AuditEvent.AuditChange::maskedFields).orElse(List.of());
            statement.setArray(i++, tx.createArrayOf("text", masked.toArray(new String[0])));
            setNullable(statement, i++, event.requestId());
            setNullable(statement, i, event.jobId());
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    throw new AuditStorageException("아웃박스 순번을 받지 못했다");
                }
                return rows.getLong(1);
            }
        }
    }

    /**
     * 아직 체인 순번을 받지 않은 것을 읽는 순서(아웃박스 seq)대로 읽는다.
     *
     * <p>진행 위치로 거르지 않는다 — 전달한 행은 지우므로 남은 것이 곧 안 보낸 것이다. seq로 거르면 늦게 커밋한 작은 seq를
     * 영영 놓친다(커밋 순서는 seq 순서와 다를 수 있다).
     */
    static List<Pending> unassigned(Connection tx, int limit) throws SQLException {
        String sql = "SELECT " + COLUMNS + " FROM platform.audit_outbox WHERE chain_seq IS NULL ORDER BY seq LIMIT ?";
        try (PreparedStatement statement = tx.prepareStatement(sql)) {
            statement.setInt(1, limit);
            List<Pending> pending = new ArrayList<>();
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    pending.add(read(rows));
                }
            }
            return pending;
        }
    }

    /**
     * 체인 순번을 받았지만 본체에 넣었다고 적지 못한 것(체인 순번 순). 다시 보낼 때 같은 순번·같은 해시가 나가야 한다.
     */
    static List<AuditDeliverer.Chained> assigned(Connection tx) throws SQLException {
        String sql = "SELECT " + COLUMNS + ", chain_seq, prev_hash, hash FROM platform.audit_outbox"
                + " WHERE chain_seq IS NOT NULL ORDER BY chain_seq";
        try (PreparedStatement statement = tx.prepareStatement(sql)) {
            List<AuditDeliverer.Chained> chained = new ArrayList<>();
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    Pending pending = read(rows);
                    chained.add(new AuditDeliverer.Chained(rows.getLong("chain_seq"), pending.event(),
                            rows.getString("hash"), rows.getString("prev_hash")));
                }
            }
            return chained;
        }
    }

    /** 아웃박스 행 하나에 체인 순번과 해시를 적는다. 이미 받은 행이면 바꾸지 않는다(0을 돌려준다). */
    static int assign(Connection tx, long outboxSeq, AuditDeliverer.Chained chained) throws SQLException {
        String sql = "UPDATE platform.audit_outbox SET chain_seq = ?, prev_hash = ?, hash = ?"
                + " WHERE seq = ? AND chain_seq IS NULL";
        try (PreparedStatement statement = tx.prepareStatement(sql)) {
            statement.setLong(1, chained.seq());
            statement.setString(2, chained.previousHash());
            statement.setString(3, chained.hash());
            statement.setLong(4, outboxSeq);
            return statement.executeUpdate();
        }
    }

    /** 전달기의 진행 위치와 해시체인의 끝. */
    record Progress(long deliveredSeq, String lastHash) {
    }

    /**
     * 진행 위치를 읽고 <b>잠근다</b>.
     *
     * <p>왜 잠그나: 전달기가 둘이면 같은 이벤트를 둘 다 보내고 해시체인이 갈라진다. 이 행을 잠가
     * <b>한 번에 하나만</b> 전달하게 만든다(ADR-0006 §결정 4의 해시체인이 성립하는 조건이다).
     */
    static Progress lockProgress(Connection tx) throws SQLException {
        String sql = "SELECT delivered_seq, last_hash FROM platform.audit_delivery WHERE id = true FOR UPDATE";
        try (PreparedStatement statement = tx.prepareStatement(sql);
                ResultSet rows = statement.executeQuery()) {
            if (!rows.next()) {
                throw new AuditStorageException("전달 진행 행이 없다 — 마이그레이션을 확인한다");
            }
            return new Progress(rows.getLong(1), rows.getString(2));
        }
    }

    static void saveProgress(Connection tx, long deliveredSeq, String lastHash) throws SQLException {
        String sql = "UPDATE platform.audit_delivery SET delivered_seq = ?, last_hash = ?, updated_at = now()"
                + " WHERE id = true";
        try (PreparedStatement statement = tx.prepareStatement(sql)) {
            statement.setLong(1, deliveredSeq);
            statement.setString(2, lastHash);
            statement.executeUpdate();
        }
    }

    /**
     * 전달이 끝난 것을 지운다 (ADR-0010 §2 — 전달 후 삭제).
     *
     * <p>본체는 ClickHouse에 있다. 여기 남겨 두면 PostgreSQL이 커져 §2의 "작게 유지"를 깬다.
     *
     * @param throughChainSeq 이 체인 순번까지 본체에 넣었다
     * @return 지운 개수
     */
    static int deleteDelivered(Connection tx, long throughChainSeq) throws SQLException {
        try (PreparedStatement statement =
                tx.prepareStatement("DELETE FROM platform.audit_outbox WHERE chain_seq <= ?")) {
            statement.setLong(1, throughChainSeq);
            return statement.executeUpdate();
        }
    }

    /** 아직 안 보낸 개수. 적체 감시용이다 — 전달이 멈추면 이 값이 는다. 전달한 행은 지우므로 남은 행 수다. */
    static long backlog(Connection tx) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("SELECT count(*) FROM platform.audit_outbox")) {
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? rows.getLong(1) : 0L;
            }
        }
    }

    /**
     * 적체 수와 가장 오래된 시각. 전달한 행은 지우므로(deleteDelivered) 아웃박스에 남은 것이 곧 적체다.
     */
    static AuditLog.Backlog backlogStatus(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT count(*), min(occurred_at) FROM platform.audit_outbox");
                ResultSet rows = statement.executeQuery()) {
            if (!rows.next()) {
                return new AuditLog.Backlog(0, Optional.empty());
            }
            OffsetDateTime oldest = rows.getObject(2, OffsetDateTime.class);
            return new AuditLog.Backlog(rows.getLong(1), Optional.ofNullable(oldest).map(OffsetDateTime::toInstant));
        }
    }

    /** 아웃박스 행 하나. {@code seq}는 아웃박스 순번(읽는 순서)이다. */
    record Pending(long seq, AuditEvent event) {
    }

    private static Pending read(ResultSet rows) throws SQLException {
        AuditActor actor = new AuditActor(
                AuditActor.Type.of(rows.getString("actor_type")),
                rows.getString("actor_id"),
                Optional.ofNullable(rows.getString("on_behalf_of")),
                Optional.ofNullable(rows.getString("source_ip")),
                Optional.ofNullable(rows.getString("auth_method")));

        Optional<String> before = Optional.ofNullable(rows.getString("change_before"));
        Optional<String> after = Optional.ofNullable(rows.getString("change_after"));
        Optional<AuditEvent.AuditChange> change = before.isEmpty() && after.isEmpty()
                ? Optional.empty()
                : Optional.of(new AuditEvent.AuditChange(before, after, maskedFields(rows)));

        long siteId = rows.getLong("site_id");
        OptionalLong site = rows.wasNull() ? OptionalLong.empty() : OptionalLong.of(siteId);

        AuditEvent event = new AuditEvent(
                rows.getString("event_id"),
                rows.getObject("occurred_at", OffsetDateTime.class).toInstant(),
                actor,
                rows.getString("action"),
                Optional.ofNullable(rows.getString("resource_type")),
                Optional.ofNullable(rows.getString("resource_id")),
                Optional.ofNullable(rows.getString("resource_name")),
                rows.getLong("tenant_id"),
                site,
                AuditOutcome.of(rows.getString("outcome")),
                Optional.ofNullable(rows.getString("reason")),
                change,
                Optional.ofNullable(rows.getString("request_id")),
                Optional.ofNullable(rows.getString("job_id")));
        return new Pending(rows.getLong("seq"), event);
    }

    private static List<String> maskedFields(ResultSet rows) throws SQLException {
        java.sql.Array array = rows.getArray("masked_fields");
        if (array == null) {
            return List.of();
        }
        Object value = array.getArray();
        if (!(value instanceof Object[] items)) {
            return List.of();
        }
        List<String> fields = new ArrayList<>(items.length);
        for (Object item : items) {
            if (item != null) {
                fields.add(item.toString());
            }
        }
        return fields;
    }

    private static void setNullable(PreparedStatement statement, int index, Optional<String> value)
            throws SQLException {
        if (value.isEmpty()) {
            statement.setNull(index, Types.VARCHAR);
        } else {
            statement.setString(index, value.get());
        }
    }

    private static void setNullableLong(PreparedStatement statement, int index, OptionalLong value)
            throws SQLException {
        if (value.isEmpty()) {
            statement.setNull(index, Types.BIGINT);
        } else {
            statement.setLong(index, value.getAsLong());
        }
    }

    /** 아웃박스를 거치지 않는 읽기 감사의 시각 기준. 테스트가 시간을 고정할 수 있게 뺐다. */
    static Instant now() {
        return Instant.now();
    }
}
