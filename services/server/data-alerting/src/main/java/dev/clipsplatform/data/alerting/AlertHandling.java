package dev.clipsplatform.data.alerting;

// 알람 처리: 확인 → 담당 → 해결·다시 열기, 메모 (alerting.yaml "상태 모델" 표, alerting.md §4.5).
//
// 처리자는 "읽기 관리자가 아닌 사용자"다(사용자 결정 2026-12-21). 신원은 지금 개발용 사용자로 받는다(Operator).
// 처리는 감사하지 않는다 — 감사는 주요 설정 변경만(같은 결정). 대신 모든 전이·메모·담당 변경을 alert_activity에 남긴다.

import dev.clipsplatform.data.query.json.JsonObject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;

/** 처리 상태 전이. 스레드 안전하다(같은 알람의 동시 전이는 행 잠금으로 한 줄로 선다). */
final class AlertHandling {

    /** 메모 상한(alerting.yaml AlertMemoRequest). */
    static final int MAX_MEMO_CHARS = 4096;

    private final DataSource dataSource;
    private final OperatorDirectory operators;
    private final Clock clock;

    AlertHandling(DataSource dataSource, OperatorDirectory operators, Clock clock) {
        this.dataSource = dataSource;
        this.operators = operators;
        this.clock = clock;
    }

    /** {@code POST .../ack}: new → acknowledged. 이미 확인·담당이면 그대로 200. */
    JsonObject ack(Operator operator, String alertId, String body) throws Rejection {
        Optional<String> memo = memo(parse(body, Set.of("memo"), false), "memo");
        return transition(operator, alertId, (tx, state, assignee, now) -> {
            switch (state) {
                case NEW -> {
                    setState(tx, alertId, Wire.HandlingState.ACKNOWLEDGED, now);
                    stateActivity(tx, alertId, operator, state, Wire.HandlingState.ACKNOWLEDGED, now);
                    memoActivity(tx, alertId, operator, memo, now);
                }
                case ACKNOWLEDGED, ASSIGNED -> {
                    // 이미 그 결과다 — 바뀌지 않음, 활동 없음(alerting.yaml 표 "이미 그 결과면").
                }
                case RESOLVED -> throw invalidTransition();
            }
        });
    }

    /** {@code POST .../assign}: new·acknowledged·assigned → assigned. 같은 담당자면 그대로 200. */
    JsonObject assign(Operator operator, String alertId, String body) throws Rejection {
        // 읽기 관리자는 담당자 검사(422)보다 먼저 403이다.
        requireChange(operator);
        JsonObject request = parse(body, Set.of("assignee", "memo"), true);
        String requested = Fields.text(request, "assignee").filter(text -> !text.isEmpty() && text.length() <= 128)
                .orElseThrow(() -> Rejection.badRequest("/assignee", "담당자 사용자 ID가 없다"));
        String assigneeId = "me".equals(requested) ? operator.id() : requested;
        Optional<String> memo = memo(request, "memo");
        Operator target = operators.find(operator.tenantId(), assigneeId).filter(Operator::canChange)
                .orElseThrow(() -> new Rejection(422, "data.alerting.invalid-assignee",
                        "담당자로 지정할 수 없다", "없는 사용자이거나 알람을 처리할 권한이 없다", java.util.List.of()));
        return transition(operator, alertId, (tx, state, current, now) -> {
            if (state == Wire.HandlingState.RESOLVED) {
                throw invalidTransition();
            }
            if (state == Wire.HandlingState.ASSIGNED && current.filter(target.id()::equals).isPresent()) {
                return;
            }
            try (PreparedStatement statement = tx.prepareStatement("UPDATE data.alert SET handling_state = 'assigned', "
                    + "assignee = ?, updated_at = ? WHERE id = ?")) {
                statement.setString(1, target.id());
                statement.setTimestamp(2, Timestamp.from(now));
                statement.setString(3, alertId);
                statement.executeUpdate();
            }
            if (state != Wire.HandlingState.ASSIGNED) {
                stateActivity(tx, alertId, operator, state, Wire.HandlingState.ASSIGNED, now);
            }
            FiringIntake.activity(tx, alertId, now, Optional.of(operator.id()), "assign", current,
                    Optional.of(target.id()), Optional.empty());
            memoActivity(tx, alertId, operator, memo, now);
        });
    }

    /** {@code POST .../resolve}: new·acknowledged·assigned → resolved(사유 필수, {@code auto}는 못 보낸다). */
    JsonObject resolve(Operator operator, String alertId, String body) throws Rejection {
        JsonObject request = parse(body, Set.of("reason", "memo"), true);
        String reason = Fields.text(request, "reason").filter(Wire.HUMAN_RESOLUTIONS::contains)
                .orElseThrow(() -> Rejection.badRequest("/reason", "fixed·false_positive·planned·other 중 하나다"));
        Optional<String> memo = memo(request, "memo");
        return transition(operator, alertId, (tx, state, assignee, now) -> {
            if (state == Wire.HandlingState.RESOLVED) {
                throw invalidTransition();
            }
            try (PreparedStatement statement = tx.prepareStatement("UPDATE data.alert SET handling_state = 'resolved', "
                    + "resolution_reason = ?, resolved_at = ?, resolved_by = ?, resolved_by_kind = 'user', "
                    + "updated_at = ? WHERE id = ?")) {
                statement.setString(1, reason);
                statement.setTimestamp(2, Timestamp.from(now));
                statement.setString(3, operator.id());
                statement.setTimestamp(4, Timestamp.from(now));
                statement.setString(5, alertId);
                statement.executeUpdate();
            }
            stateActivity(tx, alertId, operator, state, Wire.HandlingState.RESOLVED, now);
            memoActivity(tx, alertId, operator, memo, now);
        });
    }

    /**
     * {@code POST .../reopen}: resolved → new(담당자 유지, reopen_count +1). 같은 묶음 키에 이미 열린 알람이 있으면 409다 — 열린 알람은 키마다
     * 하나다(§4.8, 부분 유일 색인). 발동 받기와 같은 키 잠금을 먼저 잡아, 확인과 다시 열기 사이에 새 알람이 끼어들지 못하게 한다.
     */
    JsonObject reopen(Operator operator, String alertId, String body) throws Rejection {
        Optional<String> memo = memo(parse(body, Set.of("memo"), false), "memo");
        return transition(operator, alertId, AlertHandling::lockGroupKey, (tx, state, assignee, now) -> {
            if (state != Wire.HandlingState.RESOLVED) {
                throw invalidTransition();
            }
            if (otherOpen(tx, alertId)) {
                throw Rejection.conflict("data.alerting.invalid-transition", "할 수 없는 전이다",
                        "같은 룰·대상·묶음 키에 이미 열린 알람이 있다 — 그 알람을 처리한다");
            }
            try (PreparedStatement statement = tx.prepareStatement("UPDATE data.alert SET handling_state = 'new', "
                    + "resolution_reason = NULL, resolved_at = NULL, resolved_by = NULL, resolved_by_kind = NULL, "
                    + "reopen_count = reopen_count + 1, updated_at = ? WHERE id = ?")) {
                statement.setTimestamp(1, Timestamp.from(now));
                statement.setString(2, alertId);
                statement.executeUpdate();
            }
            stateActivity(tx, alertId, operator, state, Wire.HandlingState.NEW, now);
            memoActivity(tx, alertId, operator, memo, now);
        });
    }

    /** {@code POST .../memos}: 모든 상태에서 덧붙인다. 만든 활동(AlertActivity)을 돌려준다. */
    JsonObject addMemo(Operator operator, String alertId, String body) throws Rejection {
        requireChange(operator);
        JsonObject request = parse(body, Set.of("text"), true);
        String text = memo(request, "text").orElseThrow(() -> Rejection.badRequest("/text", "메모가 없다"));
        return Tx.run(dataSource, "알람 메모", tx -> {
            lock(tx, operator.tenantId(), alertId);
            Instant now = now();
            FiringIntake.activity(tx, alertId, now, Optional.of(operator.id()), "memo", Optional.empty(),
                    Optional.empty(), Optional.of(text));
            try (PreparedStatement statement = tx.prepareStatement("SELECT * FROM data.alert_activity "
                    + "WHERE alert_id = ? ORDER BY id DESC LIMIT 1")) {
                statement.setString(1, alertId);
                try (ResultSet rows = statement.executeQuery()) {
                    rows.next();
                    return AlertQueries.activity(rows, operator.tenantId(), operators);
                }
            }
        });
    }

    // ---------------------------------------------------------------- 내부

    @FunctionalInterface
    private interface Step {
        void apply(Connection tx, Wire.HandlingState state, Optional<String> assignee, Instant now)
                throws SQLException, Rejection;
    }

    /** 행을 잠그기 전에 할 일(키 잠금). */
    @FunctionalInterface
    private interface BeforeLock {
        void apply(Connection tx, long tenantId, String alertId) throws SQLException, Rejection;
    }

    private JsonObject transition(Operator operator, String alertId, Step step) throws Rejection {
        return transition(operator, alertId, (tx, tenantId, id) -> { }, step);
    }

    private JsonObject transition(Operator operator, String alertId, BeforeLock before, Step step) throws Rejection {
        requireChange(operator);
        return Tx.run(dataSource, "알람 처리", tx -> {
            before.apply(tx, operator.tenantId(), alertId);
            Locked locked = lock(tx, operator.tenantId(), alertId);
            step.apply(tx, locked.state(), locked.assignee(), now());
            try (PreparedStatement statement = tx.prepareStatement(
                    "SELECT " + AlertRows.COLUMNS + " FROM data.alert WHERE id = ?")) {
                statement.setString(1, alertId);
                try (ResultSet rows = statement.executeQuery()) {
                    rows.next();
                    return AlertRows.alert(rows, operators);
                }
            }
        });
    }

    private record Locked(Wire.HandlingState state, Optional<String> assignee) {
    }

    private static Locked lock(Connection tx, long tenantId, String alertId) throws SQLException, Rejection {
        try (PreparedStatement statement = tx.prepareStatement("SELECT handling_state, assignee FROM data.alert "
                + "WHERE tenant_id = ? AND id = ? FOR UPDATE")) {
            statement.setLong(1, tenantId);
            statement.setString(2, alertId);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    throw Rejection.notFound("그런 알람이 없다");
                }
                return new Locked(Wire.HandlingState.of(rows.getString(1)).orElseThrow(),
                        Optional.ofNullable(rows.getString(2)));
            }
        }
    }

    /** 알람의 묶음 키로 키 잠금을 잡는다(행은 아직 잠그지 않는다 — 발동 받기와 잠금 순서를 맞춘다). 없는 알람이면 404. */
    private static void lockGroupKey(Connection tx, long tenantId, String alertId) throws SQLException, Rejection {
        try (PreparedStatement statement = tx.prepareStatement("SELECT rule_id, scope_type, scope_id, group_key "
                + "FROM data.alert WHERE tenant_id = ? AND id = ?")) {
            statement.setLong(1, tenantId);
            statement.setString(2, alertId);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    throw Rejection.notFound("그런 알람이 없다");
                }
                FiringIntake.lockKey(tx, tenantId, rows.getString(1), rows.getString(2), rows.getString(3),
                        rows.getString(4));
            }
        }
    }

    /** 이 알람과 같은 묶음 키에 열린(해결 전) 다른 알람이 있나. */
    private static boolean otherOpen(Connection tx, String alertId) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("SELECT 1 FROM data.alert other JOIN data.alert me "
                + "ON other.tenant_id = me.tenant_id AND other.rule_id = me.rule_id AND other.scope_type = me.scope_type "
                + "AND other.scope_id = me.scope_id AND other.group_key = me.group_key "
                + "WHERE me.id = ? AND other.id <> me.id AND other.handling_state <> 'resolved' LIMIT 1")) {
            statement.setString(1, alertId);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next();
            }
        }
    }

    private static void setState(Connection tx, String alertId, Wire.HandlingState state, Instant now)
            throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement(
                "UPDATE data.alert SET handling_state = ?, updated_at = ? WHERE id = ?")) {
            statement.setString(1, state.wire());
            statement.setTimestamp(2, Timestamp.from(now));
            statement.setString(3, alertId);
            statement.executeUpdate();
        }
    }

    private static void stateActivity(Connection tx, String alertId, Operator operator, Wire.HandlingState from,
            Wire.HandlingState to, Instant now) throws SQLException {
        FiringIntake.activity(tx, alertId, now, Optional.of(operator.id()), "state", Optional.of(from.wire()),
                Optional.of(to.wire()), Optional.empty());
    }

    private static void memoActivity(Connection tx, String alertId, Operator operator, Optional<String> memo,
            Instant now) throws SQLException {
        if (memo.isPresent()) {
            FiringIntake.activity(tx, alertId, now, Optional.of(operator.id()), "memo", Optional.empty(),
                    Optional.empty(), memo);
        }
    }

    private static void requireChange(Operator operator) throws Rejection {
        if (!operator.canChange()) {
            throw Rejection.forbidden();
        }
    }

    private static Rejection invalidTransition() {
        return Rejection.conflict("data.alerting.invalid-transition", "할 수 없는 전이다",
                "알람의 지금 처리 상태에서 할 수 없는 요청이다");
    }

    /**
     * 요청 본문을 읽는다.
     *
     * @param required 본문이 꼭 있어야 하나(ack·reopen은 없어도 된다)
     */
    private static JsonObject parse(String body, Set<String> allowed, boolean required) throws Rejection {
        if (body.isBlank()) {
            if (required) {
                throw Rejection.badRequest("본문이 없다");
            }
            return JsonObject.builder().build();
        }
        JsonObject object = Fields.requestObject(body);
        for (String name : object.names()) {
            if (!allowed.contains(name)) {
                throw Rejection.badRequest("/" + name, "모르는 칸이다");
            }
        }
        return object;
    }

    private static Optional<String> memo(JsonObject request, String name) throws Rejection {
        if (Fields.member(request, name).isEmpty()) {
            return Optional.empty();
        }
        String text = Fields.text(request, name).orElseThrow(() -> Rejection.badRequest("/" + name, "문자열이다"));
        if (text.isEmpty() || text.length() > MAX_MEMO_CHARS) {
            throw new Rejection(text.isEmpty() ? 400 : 413, text.isEmpty() ? "common.bad-request"
                    : "common.payload-too-large", text.isEmpty() ? "요청 모양이 명세와 다르다" : "요청 본문이 너무 크다",
                    "메모는 1~" + MAX_MEMO_CHARS + "자다", java.util.List.of());
        }
        return Optional.of(text);
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
