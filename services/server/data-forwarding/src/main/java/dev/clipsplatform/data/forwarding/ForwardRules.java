package dev.clipsplatform.data.forwarding;

// 전송 규칙 저장 (forwarding.md §4.2·§4.9, forwarding.yaml /api/v1/forwarding/rules*).
//
// 쓰기 하나 = 트랜잭션 하나 = 전송 리비전 +1(FW-D7) + 감사 한 줄. 첫 문장은 리비전 머리 행 잠금이라 쓰기가 한 줄로 선다 —
// 그래서 "켜진 규칙 8개(FW-D4)" 검사와 쓰기 사이에 다른 쓰기가 끼지 못한다. 켜진 규칙 수는 **모든 테넌트**를 센다: 상한은
// 어플라이언스 하나의 forwarder 자원(cgroup) 상한이다(FW-N3).

import dev.clipsplatform.data.alerting.SecretBox;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;
import javax.sql.DataSource;

/** 규칙 저장소. 스레드 안전하다(상태는 DB에만 있다). */
final class ForwardRules {

    /** forwarding.yaml ForwardRuleListResponse.rules.maxItems — 테넌트 하나의 규칙 수 상한(켜진 것 + 꺼 둔 것). */
    static final int MAX_RULES = 256;

    private final DataSource dataSource;
    private final ForwardRevisions revisions;
    private final SecretBox secrets;
    private final ForwardingAudit audit;
    private final Clock clock;
    private final int maxEnabled;
    private final Predicate<String> knownField;

    ForwardRules(DataSource dataSource, ForwardRevisions revisions, SecretBox secrets, ForwardingAudit audit,
            Clock clock, int maxEnabled, Predicate<String> knownField) {
        this.dataSource = dataSource;
        this.revisions = revisions;
        this.secrets = secrets;
        this.audit = audit;
        this.clock = clock;
        this.maxEnabled = maxEnabled;
        this.knownField = knownField;
    }

    int maxEnabled() {
        return maxEnabled;
    }

    /**
     * 저장된 규칙 한 행.
     *
     * @param keyCipher 클라이언트 개인 키 암호문(SecretBox). 없으면 빈 값
     */
    record Stored(long ruleId, long tenantId, String name, boolean enabled, JsonObject spec,
            Optional<String> keyCipher, Instant createdAt, String createdBy, Instant updatedAt, String updatedBy) {

        JsonObject response() {
            return RuleSpec.response(ruleId, tenantId, name, enabled, spec, keyCipher.isPresent(),
                    new RuleSpec.Stamp(createdAt.toString(), createdBy, updatedAt.toString(), updatedBy));
        }
    }

    List<Stored> list(long tenantId) {
        return Store.read(dataSource, "전송 규칙 목록", tx -> select(tx, "WHERE tenant_id = ? ORDER BY rule_id", tenantId));
    }

    Optional<Stored> get(long tenantId, long ruleId) {
        return Store.read(dataSource, "전송 규칙 조회", tx -> find(tx, tenantId, ruleId));
    }

    /** 스냅샷: 모든 테넌트의 규칙(꺼 둔 것 포함 — forwarder가 offset을 지키고 보류한다, FW-R13). */
    static List<Stored> all(Connection tx) throws SQLException {
        return select(tx, "ORDER BY rule_id");
    }

    /** 켜진 규칙 수(모든 테넌트). 상태 평가기의 "forwarder가 있어야 하나"에 쓴다. */
    int enabledCount() {
        return Store.read(dataSource, "켜진 전송 규칙 수", tx -> countEnabled(tx, 0));
    }

    /**
     * 저장된 개인 키(평문). 미리 보기·테스트·스냅샷이 쓴다. 암호 키가 바뀌어(임시 키로 재기동) 풀 수 없으면 빈 값 — forwarder가
     * mTLS 연결에 실패하고 그 규칙의 적용 오류로 보인다. 사용자는 키를 다시 올린다.
     */
    Optional<String> key(Stored rule) {
        return rule.keyCipher().flatMap(secrets::open);
    }

    Stored create(Actor actor, Json body, Optional<String> requestId) throws ForwardRejection {
        requireChange(actor);
        RuleSpec spec = RuleSpec.parse(body, Optional.empty(), knownField);
        Committed committed = Store.change(dataSource, "전송 규칙 만들기", tx -> {
            revisions.lock(tx);
            if (count(tx, actor.tenantId()) >= MAX_RULES) {
                throw ForwardRejection.conflict("전송 규칙은 " + MAX_RULES + "개까지 만들 수 있다");
            }
            checkName(tx, actor.tenantId(), spec.name(), 0);
            if (spec.enabled() && countEnabled(tx, 0) >= maxEnabled) {
                throw ForwardRejection.ruleLimit(maxEnabled);
            }
            long ruleId = nextId(tx);
            Instant now = now();
            Stored stored = new Stored(ruleId, actor.tenantId(), spec.name(), spec.enabled(), spec.stored(),
                    spec.clientKeyPem().map(secrets::seal), now, actor.id(), now, actor.id());
            insert(tx, stored);
            audit.inTransaction(tx, actor, requestId, new ForwardingAudit.Entry(ForwardingAudit.RULE_WRITE,
                    Long.toString(ruleId), stored.name(), Optional.empty(), Optional.of(stored.response().toJson()),
                    stored.keyCipher().isPresent()));
            return new Committed(stored, revisions.bump(tx, Optional.empty()));
        });
        revisions.committed(committed.revision());
        return committed.rule();
    }

    /** 전체 바꾸기(FW-R14). {@code client_key_pem}을 생략하면 저장된 키를 그대로 둔다. */
    Stored update(Actor actor, long ruleId, Json body, Optional<String> requestId) throws ForwardRejection {
        requireChange(actor);
        Stored before = get(actor.tenantId(), ruleId).orElseThrow(ForwardRejection::notFound);
        RuleSpec spec = RuleSpec.parse(body, key(before), knownField);
        Committed committed = Store.change(dataSource, "전송 규칙 고치기", tx -> {
            revisions.lock(tx);
            Stored current = find(tx, actor.tenantId(), ruleId).orElseThrow(ForwardRejection::notFound);
            checkName(tx, actor.tenantId(), spec.name(), ruleId);
            if (spec.enabled() && !current.enabled() && countEnabled(tx, ruleId) >= maxEnabled) {
                throw ForwardRejection.ruleLimit(maxEnabled);
            }
            Optional<String> cipher = spec.clientKeyPem().map(secrets::seal).or(current::keyCipher);
            if (!"tls".equals(protocol(spec.stored()))) {
                // TLS가 아니면 키를 쓰지 않는다 — 남겨 두면 다시 TLS로 바꿀 때 사용자가 모르는 키가 살아난다.
                cipher = Optional.empty();
            }
            Stored after = new Stored(ruleId, actor.tenantId(), spec.name(), spec.enabled(), spec.stored(), cipher,
                    current.createdAt(), current.createdBy(), now(), actor.id());
            update(tx, after);
            audit.inTransaction(tx, actor, requestId, new ForwardingAudit.Entry(ForwardingAudit.RULE_WRITE,
                    Long.toString(ruleId), after.name(), Optional.of(current.response().toJson()),
                    Optional.of(after.response().toJson()),
                    current.keyCipher().isPresent() || after.keyCipher().isPresent()));
            return new Committed(after, revisions.bump(tx, Optional.empty()));
        });
        revisions.committed(committed.revision());
        return committed.rule();
    }

    /** 지운다. 번호는 다시 쓰지 않는다(시퀀스). forwarder가 다음 스냅샷에서 offset 파일을 지운다(forwarding.md §4.5). */
    void delete(Actor actor, long ruleId, Optional<String> requestId) throws ForwardRejection {
        requireChange(actor);
        long revision = Store.change(dataSource, "전송 규칙 지우기", tx -> {
            revisions.lock(tx);
            Stored current = find(tx, actor.tenantId(), ruleId).orElseThrow(ForwardRejection::notFound);
            try (PreparedStatement statement = tx.prepareStatement(
                    "DELETE FROM data.forward_rule WHERE rule_id = ? AND tenant_id = ?")) {
                statement.setLong(1, ruleId);
                statement.setLong(2, actor.tenantId());
                statement.executeUpdate();
            }
            audit.inTransaction(tx, actor, requestId, new ForwardingAudit.Entry(ForwardingAudit.RULE_WRITE,
                    Long.toString(ruleId), current.name(), Optional.of(current.response().toJson()), Optional.empty(),
                    current.keyCipher().isPresent()));
            return revisions.bump(tx, Optional.empty());
        });
        revisions.committed(revision);
    }

    /** 켜기·끄기(FW-R13). 이미 그 상태면 아무것도 바꾸지 않는다(리비전·감사 없음). */
    Stored setEnabled(Actor actor, long ruleId, boolean enabled, Optional<String> requestId)
            throws ForwardRejection {
        requireChange(actor);
        Committed committed = Store.change(dataSource, enabled ? "전송 규칙 켜기" : "전송 규칙 끄기", tx -> {
            revisions.lock(tx);
            Stored current = find(tx, actor.tenantId(), ruleId).orElseThrow(ForwardRejection::notFound);
            if (current.enabled() == enabled) {
                return new Committed(current, 0);
            }
            if (enabled && countEnabled(tx, ruleId) >= maxEnabled) {
                throw ForwardRejection.ruleLimit(maxEnabled);
            }
            Stored after = new Stored(ruleId, current.tenantId(), current.name(), enabled, current.spec(),
                    current.keyCipher(), current.createdAt(), current.createdBy(), now(), actor.id());
            update(tx, after);
            audit.inTransaction(tx, actor, requestId, new ForwardingAudit.Entry(ForwardingAudit.RULE_WRITE,
                    Long.toString(ruleId), after.name(), Optional.of(current.response().toJson()),
                    Optional.of(after.response().toJson()), after.keyCipher().isPresent()));
            return new Committed(after, revisions.bump(tx, Optional.empty()));
        });
        if (committed.revision() > 0) {
            revisions.committed(committed.revision());
        }
        return committed.rule();
    }

    /** 미리 보기·테스트의 초안을 검증한다(만들기와 같은 거절). 저장하지 않는다. */
    RuleSpec draft(Json body, Optional<String> storedKey) throws ForwardRejection {
        return RuleSpec.parse(body, storedKey, knownField);
    }

    private record Committed(Stored rule, long revision) {
    }

    private static void requireChange(Actor actor) throws ForwardRejection {
        if (!actor.canChange()) {
            throw ForwardRejection.forbidden();
        }
    }

    /** 저장 칸의 대상 프로토콜({@code udp}·{@code tcp}·{@code tls}). */
    static String protocol(JsonObject stored) {
        return stored.find("dest").filter(JsonObject.class::isInstance).map(JsonObject.class::cast)
                .flatMap(dest -> dest.find("protocol")).map(value -> value instanceof
                        dev.clipsplatform.data.query.json.JsonString text ? text.value() : "").orElse("");
    }

    private static void checkName(Connection tx, long tenantId, String name, long exceptRuleId)
            throws SQLException, ForwardRejection {
        try (PreparedStatement statement = tx.prepareStatement(
                "SELECT 1 FROM data.forward_rule WHERE tenant_id = ? AND name = ? AND rule_id <> ?")) {
            statement.setLong(1, tenantId);
            statement.setString(2, name);
            statement.setLong(3, exceptRuleId);
            try (ResultSet rows = statement.executeQuery()) {
                if (rows.next()) {
                    throw ForwardRejection.conflict("같은 이름의 전송 규칙이 있다");
                }
            }
        }
    }

    private static int count(Connection tx, long tenantId) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement(
                "SELECT count(*) FROM data.forward_rule WHERE tenant_id = ?")) {
            statement.setLong(1, tenantId);
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        }
    }

    /** 켜진 규칙 수(모든 테넌트), 그 규칙 자신은 뺀다(0이면 빼지 않는다). */
    private static int countEnabled(Connection tx, long exceptRuleId) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement(
                "SELECT count(*) FROM data.forward_rule WHERE enabled AND rule_id <> ?")) {
            statement.setLong(1, exceptRuleId);
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        }
    }

    private static long nextId(Connection tx) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("SELECT nextval('data.forward_rule_id_seq')");
                ResultSet rows = statement.executeQuery()) {
            rows.next();
            return rows.getLong(1);
        }
    }

    private static void insert(Connection tx, Stored rule) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("INSERT INTO data.forward_rule (rule_id, tenant_id, "
                + "name, enabled, spec, client_key, created_at, created_by, updated_at, updated_by) "
                + "VALUES (?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?)")) {
            statement.setLong(1, rule.ruleId());
            statement.setLong(2, rule.tenantId());
            statement.setString(3, rule.name());
            statement.setBoolean(4, rule.enabled());
            statement.setString(5, rule.spec().toJson());
            setText(statement, 6, rule.keyCipher());
            statement.setTimestamp(7, Timestamp.from(rule.createdAt()));
            statement.setString(8, rule.createdBy());
            statement.setTimestamp(9, Timestamp.from(rule.updatedAt()));
            statement.setString(10, rule.updatedBy());
            statement.executeUpdate();
        }
    }

    private static void update(Connection tx, Stored rule) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("UPDATE data.forward_rule SET name = ?, enabled = ?, "
                + "spec = ?::jsonb, client_key = ?, updated_at = ?, updated_by = ? WHERE rule_id = ? AND tenant_id = ?")) {
            statement.setString(1, rule.name());
            statement.setBoolean(2, rule.enabled());
            statement.setString(3, rule.spec().toJson());
            setText(statement, 4, rule.keyCipher());
            statement.setTimestamp(5, Timestamp.from(rule.updatedAt()));
            statement.setString(6, rule.updatedBy());
            statement.setLong(7, rule.ruleId());
            statement.setLong(8, rule.tenantId());
            statement.executeUpdate();
        }
    }

    private static Optional<Stored> find(Connection tx, long tenantId, long ruleId) throws SQLException {
        List<Stored> rows = select(tx, "WHERE tenant_id = ? AND rule_id = ?", tenantId, ruleId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    /** {@code where}는 이 클래스의 상수 조각만 받는다(값은 바인딩한다 — docs/coding-rules.md §3.2). */
    private static List<Stored> select(Connection tx, String where, long... values) throws SQLException {
        List<Stored> out = new ArrayList<>();
        try (PreparedStatement statement = tx.prepareStatement("SELECT rule_id, tenant_id, name, enabled, spec::text, "
                + "client_key, created_at, created_by, updated_at, updated_by FROM data.forward_rule " + where)) {
            for (int i = 0; i < values.length; i++) {
                statement.setLong(i + 1, values[i]);
            }
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    out.add(new Stored(rows.getLong(1), rows.getLong(2), rows.getString(3), rows.getBoolean(4),
                            spec(rows.getString(5)), Optional.ofNullable(rows.getString(6)),
                            rows.getTimestamp(7).toInstant(), rows.getString(8), rows.getTimestamp(9).toInstant(),
                            rows.getString(10)));
                }
            }
        }
        return out;
    }

    private static JsonObject spec(String text) throws SQLException {
        try {
            if (Json.parse(text) instanceof JsonObject object) {
                return object;
            }
        } catch (JsonParseException e) {
            throw new SQLException("저장된 전송 규칙 본문이 JSON이 아니다", e);
        }
        throw new SQLException("저장된 전송 규칙 본문이 객체가 아니다");
    }

    private static void setText(PreparedStatement statement, int index, Optional<String> value) throws SQLException {
        if (value.isPresent()) {
            statement.setString(index, value.get());
        } else {
            statement.setNull(index, Types.VARCHAR);
        }
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
